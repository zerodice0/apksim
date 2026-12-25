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
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowPendingIntent;
import org.robolectric.util.ReflectionHelpers;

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
     * The {@link #registration} lines of what a device's Play services keeps for an app that is not running: a restart
     * and a checkpoint have them after {@link #restartCommands}, and so does the next launch (Registrations).
     */
    default List<String> registrationLines() {
      return List.of();
    }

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

  private static long away;
  /** While this thread collects the registration lines: what hears of them, or null. */
  private static final ThreadLocal<Noting> NOTING = new ThreadLocal<>();

  private record Noting(Consumer<String> leftOut, Map<PendingIntent, byte[]> sent) {}

  private RestartState() {}

  /** While a {@link Restorer} runs: how long ago its line was written, in ms of the app's clock; 0 for a restart. */
  public static long away() {
    return away;
  }

  /**
   * Every holder's {@link Holder#registrationLines}, or null when one could not be read. {@code leftOut} hears of what
   * cannot be written, and {@code sent} gets each written PendingIntent with what {@link #sent(PendingIntent)} says
   * of it.
   */
  static List<String> registrationLines(Gms gms, Consumer<String> leftOut, Map<PendingIntent, byte[]> sent) {
    List<String> lines = new ArrayList<>();
    NOTING.set(new Noting(leftOut, sent));
    try {
      for (Object state : gms.states()) {
        if (!(state instanceof Holder holder)) continue;
        List<String> held = read(gms, holder::registrationLines);
        if (held == null) return null;
        lines.addAll(held);
      }
    } finally {
      NOTING.remove();
    }
    return lines;
  }

  /**
   * What a line of {@code to} would say of it now: null once cancelled, empty when it cannot be written. A cancel() and
   * the new extras of FLAG_UPDATE_CURRENT tell no one, so the kept lines are compared with this.
   */
  static byte[] sent(PendingIntent to) {
    if (Shadows.shadowOf(to).isCanceled()) return null;
    Parcel parcel = Parcel.obtain();
    try {
      writePendingIntent(parcel, to);
      return parcel.marshall();
    } catch (RuntimeException | AssertionError e) {
      return new byte[0];
    } finally {
      parcel.recycle();
    }
  }

  /** The registration lines a launch kept, {@code ms} old. */
  static void restoreAfter(Gms gms, long ms, List<String> lines) {
    away = ms;
    try {
      run(gms, lines);
    } finally {
      away = 0;
    }
  }

  /**
   * Adds to {@code lines} the line that hands what {@code writer} wrote to {@code by}: {@code @CLASS BASE64}. One that
   * cannot be written is logged and left out: this never throws into a checkpoint, and the writer may run the app's own
   * writeToParcel.
   */
  public static void registration(List<String> lines, Gms gms, Class<? extends Restorer> by, Consumer<Parcel> writer) {
    Parcel parcel = Parcel.obtain();
    try {
      writer.accept(parcel);
      lines.add("@" + by.getName() + " " + Base64.getEncoder().encodeToString(parcel.marshall()));
    } catch (RuntimeException | AssertionError e) {
      // AssertionError: what Robolectric's marshall throws for a Binder (a Messenger or ResultReceiver extra).
      Noting noting = NOTING.get();
      if (noting != null) noting.leftOut().accept(e.toString());
      else gms.log("state", "a registration is not kept: " + e);
    } finally {
      parcel.recycle();
    }
  }

  /**
   * As the other {@code registration}, for one that sends to {@code to}: written after what {@code writer} wrote, and
   * read back with {@link #readPendingIntent}. No line for a cancelled PendingIntent: the app ended it, and the next
   * send would drop the registration.
   */
  public static void registration(List<String> lines, Gms gms, Class<? extends Restorer> by, PendingIntent to,
      Consumer<Parcel> writer) {
    if (Shadows.shadowOf(to).isCanceled()) return;
    int before = lines.size();
    registration(lines, gms, by, parcel -> {
      writer.accept(parcel);
      writePendingIntent(parcel, to);
    });
    Noting noting = NOTING.get();
    if (noting != null && lines.size() > before) noting.sent().computeIfAbsent(to, RestartState::sent);
  }

  /** What makes the same PendingIntent again: its kind, request code, flags and intents. */
  private static void writePendingIntent(Parcel out, PendingIntent intent) {
    ShadowPendingIntent shadow = Shadows.shadowOf(intent);
    out.writeInt(shadow.isBroadcast() ? 0 : shadow.isService() ? 1 : shadow.isForegroundService() ? 2 : 3);
    out.writeInt(shadow.getRequestCode());
    out.writeInt(shadow.getFlags());
    Intent[] intents = shadow.getSavedIntents();
    out.writeInt(intents.length);
    // Robolectric writes a PendingIntent as its place in a list of this process, with no error: one in the extras, at
    // any depth, would be another or none in the next process.
    List<?> parceled = ReflectionHelpers.getStaticField(ShadowPendingIntent.class, "parceledPendingIntents");
    int before = parceled.size();
    for (Intent each : intents) each.writeToParcel(out, 0);
    if (parceled.size() != before) {
      throw new IllegalStateException("a PendingIntent in its intent's extras cannot be read by another process");
    }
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
      List<String> more = read(gms, () -> {
        List<String> held = new ArrayList<>(holder.restartCommands());
        held.addAll(holder.registrationLines());
        if (checkpoint) held.addAll(holder.checkpointCommands());
        return held;
      });
      if (more != null) lines.addAll(more);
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
   * One holder's lines, or null. An app's restart reads them on the thread that exits, which need not be the main thread
   * the holders' lists belong to: what fails on a list changing under it is read again.
   */
  private static List<String> read(Gms gms, Supplier<List<String>> holder) {
    for (int attempt = 1; ; attempt++) {
      try {
        return holder.get();
      } catch (RuntimeException | AssertionError e) {
        if (attempt == 3) {
          gms.log("state", "not kept: " + e);
          return null;
        }
      }
    }
  }

  /**
   * In a launch that is neither an app's restart nor a replay: a file an earlier exit left (its relaunch failed) is not
   * for this launch, nor for a later one's recording. {@code device}: the slot's .device folder, or null.
   */
  public static void discard(Path device) {
    if (device == null) return;
    try {
      Files.deleteIfExists(device.resolve("gms").resolve(FILE));
    } catch (IOException e) {
      Gms.current().log("state", "an earlier state is left: " + e);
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
    run(gms, lines);
  }

  private static void run(Gms gms, List<String> lines) {
    for (String line : lines) {
      try {
        if (line.startsWith("@")) register(gms, line);
        else gms.log("state", "restored: " + line + " -> " + GmsCommands.run(line.split(" ")));
      } catch (RuntimeException | AssertionError e) {
        // A registration's line holds the app's intent and extras: only its class goes to the log.
        gms.log("state", "not restored: " + (line.startsWith("@") ? line.split(" ", 2)[0] : line) + ": " + e);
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
