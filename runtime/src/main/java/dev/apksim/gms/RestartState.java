package dev.apksim.gms;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Parcel;
import dev.apksim.GmsGate;
import dev.apksim.gms.fcm.RealFcm;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowPendingIntent;

/**
 * What the simulation holds in memory only and a device's Play services, another process, would still have: the next
 * answers, the verdict, the activity, what overrides a launch option, and the app's registrations. Its two readers are
 * the next instance of an app that restarts its process (dev.apksim.Restarts) and `apksim replay` from a flight
 * recording's checkpoint. One file holds it, {@link #FILE} in the slot's gms folder: written by the instance that exits
 * (into the slot) or by the recorder (into the checkpoint's copy of the slot), and run before the app's first provider.
 * Secrets (passwords, passkey keys, FCM credentials) never go in it: it is part of recordings.
 */
public final class RestartState {
  /**
   * A module's {@link Gms#state} that holds some of it. These are all there is: a new in-memory setting or registration
   * is added to its holder's lines and nothing else.
   */
  public interface Holder {
    /**
     * The lines that set it again, in the order to run them: `gms` commands, and {@link #registration} for what no
     * command says. Reads only: a checkpoint of a flight recording calls this, and must change nothing the app sees.
     */
    List<String> restartCommands();

    /**
     * Lines a checkpoint has and a restart does not: what a device ends with the app's process, though the recorded run
     * a replay repeats still had it.
     */
    default List<String> checkpointCommands() {
      return List.of();
    }
  }

  /** What reads a registration's line back: a public class of the simulation with a no-argument constructor. */
  public interface Restorer {
    void restore(Gms gms, Parcel in);
  }

  /** In the slot's gms folder. */
  public static final String FILE = "restart-state";

  private RestartState() {}

  /**
   * Adds to {@code lines} the line that hands what {@code writer} wrote to {@code by}: {@code @CLASS BASE64}. One that
   * cannot be written (a Binder in a PendingIntent's extras) is logged and left out.
   */
  public static void registration(List<String> lines, Gms gms, Class<? extends Restorer> by, Consumer<Parcel> writer) {
    Parcel parcel = Parcel.obtain();
    try {
      writer.accept(parcel);
      lines.add("@" + by.getName() + " " + Base64.getEncoder().encodeToString(parcel.marshall()));
    } catch (RuntimeException e) {
      gms.log("state", "a registration is not kept: " + e);
    } finally {
      parcel.recycle();
    }
  }

  /** What makes the same PendingIntent again: its kind, request code, flags and intents. */
  public static void writePendingIntent(Parcel out, PendingIntent intent) {
    ShadowPendingIntent shadow = Shadows.shadowOf(intent);
    out.writeInt(shadow.isBroadcast() ? 0 : shadow.isService() ? 1 : shadow.isForegroundService() ? 2 : 3);
    out.writeInt(shadow.getRequestCode());
    out.writeInt(shadow.getFlags());
    Intent[] intents = shadow.getSavedIntents();
    out.writeInt(intents.length);
    for (Intent each : intents) each.writeToParcel(out, 0);
  }

  /** One equal to what the app gets for the same request code and intent, so its own removal finds it. */
  public static PendingIntent readPendingIntent(Parcel in, Context context) {
    int kind = in.readInt();
    int requestCode = in.readInt();
    // Not NO_CREATE, CANCEL_CURRENT or UPDATE_CURRENT: two registrations may share one.
    int flags = in.readInt() & (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_ONE_SHOT);
    Intent[] intents = new Intent[in.readInt()];
    for (int i = 0; i < intents.length; i++) {
      intents[i] = Intent.CREATOR.createFromParcel(in);
      intents[i].setExtrasClassLoader(context.getClassLoader());
    }
    return switch (kind) {
      case 0 -> PendingIntent.getBroadcast(context, requestCode, intents[0], flags);
      case 1 -> PendingIntent.getService(context, requestCode, intents[0], flags);
      case 2 -> PendingIntent.getForegroundService(context, requestCode, intents[0], flags);
      default -> intents.length == 1 ? PendingIntent.getActivity(context, requestCode, intents[0], flags)
          : PendingIntent.getActivities(context, requestCode, intents, flags);
    };
  }

  /**
   * As the app's process ends to be launched again. One save at a time: two threads may end the process.
   */
  public static synchronized void save() {
    Gms gms = Gms.current();
    Path dir = gms == null ? null : gms.dir();
    if (dir != null) write(gms, dir, false);
  }

  /**
   * A flight recording's checkpoint: into {@code device}, its copy of the slot's .device folder, never the live slot.
   * Creates nothing in the simulation.
   */
  public static synchronized void checkpoint(Path device) {
    Gms gms = Gms.current();
    if (gms != null) write(gms, device.resolve("gms"), true);
  }

  /**
   * The file is renamed into place, so that a half-written line is never run; with nothing to say, a file left by an
   * earlier exit goes.
   */
  private static void write(Gms gms, Path dir, boolean checkpoint) {
    List<String> lines = new ArrayList<>();
    for (Object state : gms.states()) {
      if (!(state instanceof Holder holder)) continue;
      try {
        lines.addAll(holder.restartCommands());
        if (checkpoint) lines.addAll(holder.checkpointCommands());
      } catch (RuntimeException e) {
        gms.log("state", "not kept: " + e);
      }
    }
    Path file = dir.resolve(FILE);
    Path temp = dir.resolve(FILE + ".tmp");
    try {
      if (lines.isEmpty()) {
        Files.deleteIfExists(file);
        return;
      }
      if (!Files.isDirectory(dir)) {
        Files.createDirectories(dir);
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
      }
      Files.write(temp, lines, StandardCharsets.UTF_8);
      Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      gms.log("state", "not kept: " + e);
      try {
        Files.deleteIfExists(temp);
        Files.deleteIfExists(file);
      } catch (IOException again) {
        gms.log("state", "an earlier state is left: " + again);
      }
    }
  }

  /**
   * In a launch that is an app's restart or a replay, after the launch options are read: the file's lines. In a restart
   * then real FCM's connection, which Gms.install leaves to this so that a `gms fcm disconnect` or `mode` comes first.
   */
  public static void restore() {
    Gms gms = Gms.current();
    Path dir = gms == null ? null : gms.dir();
    if (dir == null) return;
    run(gms, dir.resolve(FILE));
    if (System.getProperty("apksim.restart") != null && "real".equals(GmsGate.fcm())) RealFcm.resume(gms);
  }

  private static void run(Gms gms, Path file) {
    if (!Files.exists(file)) return;
    List<String> lines;
    try {
      lines = Files.readAllLines(file, StandardCharsets.UTF_8);
      Files.delete(file);
    } catch (IOException e) {
      gms.log("state", "not restored: " + e);
      return;
    }
    for (String line : lines) {
      try {
        if (line.startsWith("@")) register(gms, line);
        else gms.log("state", "restored: " + line + " -> " + GmsCommands.run(line.split(" ")));
      } catch (RuntimeException e) {
        gms.log("state", "not restored: " + line + ": " + e);
      }
    }
  }

  private static void register(Gms gms, String line) {
    int space = line.indexOf(' ');
    String by = line.substring(1, space);
    // A recording's file is someone else's: no class but the simulation's.
    if (!by.startsWith("dev.apksim.gms.")) throw new IllegalArgumentException("no restorer " + by);
    byte[] bytes = Base64.getDecoder().decode(line.substring(space + 1));
    Parcel parcel = Parcel.obtain();
    try {
      parcel.unmarshall(bytes, 0, bytes.length);
      parcel.setDataPosition(0);
      gms.instance(by, Restorer.class).restore(gms, parcel);
    } finally {
      parcel.recycle();
    }
  }
}
