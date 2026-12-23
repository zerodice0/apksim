package dev.apksim.gms;

import dev.apksim.GmsGate;
import dev.apksim.gms.fcm.RealFcm;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * What `gms` commands set that would be lost with the process (the next answers, the verdict, the activity, what
 * overrides a launch option), across an app's restart of its process (dev.apksim.Restarts): on a device Play services is
 * another process and keeps it. The instance that exits writes the commands that set it again to
 * {@code <slot>.device/gms/restart-state}; the next one runs them before the app's first provider.
 */
public final class RestartState {
  /** A module's {@link Gms#state} that holds some of it. */
  public interface Holder {
    /** The `gms` commands, one line each, that set it again. */
    List<String> restartCommands();
  }

  private static final String FILE = "restart-state";

  private RestartState() {}

  /**
   * As the app's process ends to be launched again. Always writes, so that a file left by an earlier exit is not run; the
   * file is renamed into place, so that a half-written command is never run. One save at a time: two threads may end the
   * process.
   */
  public static synchronized void save() {
    Gms gms = Gms.current();
    Path dir = gms == null ? null : gms.dir();
    if (dir == null) return;
    List<String> commands = new ArrayList<>();
    for (Object state : gms.states()) {
      if (state instanceof Holder holder) commands.addAll(holder.restartCommands());
    }
    Path file = dir.resolve(FILE);
    Path temp = dir.resolve(FILE + ".tmp");
    try {
      Files.write(temp, commands, StandardCharsets.UTF_8);
      Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      gms.log("state", "not kept across the app's restart: " + e);
      try {
        Files.deleteIfExists(temp);
        Files.deleteIfExists(file);
      } catch (IOException again) {
        gms.log("state", "an earlier restart's state is left: " + again);
      }
    }
  }

  /**
   * In a launch that is an app's restart, after the launch options are read: the commands, then real FCM's connection,
   * which Gms.install leaves to this so that a `gms fcm disconnect` or `mode` comes first.
   */
  public static void restore() {
    Gms gms = Gms.current();
    Path dir = gms == null ? null : gms.dir();
    if (dir == null) return;
    run(gms, dir.resolve(FILE));
    if ("real".equals(GmsGate.fcm())) RealFcm.resume(gms);
  }

  private static void run(Gms gms, Path file) {
    if (!Files.exists(file)) return;
    List<String> commands;
    try {
      commands = Files.readAllLines(file, StandardCharsets.UTF_8);
      Files.delete(file);
    } catch (IOException e) {
      gms.log("state", "not restored after the app's restart: " + e);
      return;
    }
    for (String command : commands) {
      try {
        gms.log("state", "after the app's restart: " + command + " -> " + GmsCommands.run(command.split(" ")));
      } catch (RuntimeException e) {
        gms.log("state", "after the app's restart: " + command + " failed: " + e);
      }
    }
  }
}
