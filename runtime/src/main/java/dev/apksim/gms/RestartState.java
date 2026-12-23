package dev.apksim.gms;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

  /** As the app's process ends to be launched again. Always writes, so that a file left by an earlier exit is not run. */
  public static void save() {
    Gms gms = Gms.current();
    Path dir = gms == null ? null : gms.dir();
    if (dir == null) return;
    List<String> commands = new ArrayList<>();
    for (Object state : gms.states()) {
      if (state instanceof Holder holder) commands.addAll(holder.restartCommands());
    }
    try {
      Files.write(dir.resolve(FILE), commands, StandardCharsets.UTF_8);
    } catch (IOException e) {
      gms.log("state", "not kept across the app's restart: " + e);
    }
  }

  /** In a launch that is an app's restart, after the launch options are read. */
  public static void restore() {
    Gms gms = Gms.current();
    Path dir = gms == null ? null : gms.dir();
    if (dir == null || !Files.exists(dir.resolve(FILE))) return;
    List<String> commands;
    try {
      commands = Files.readAllLines(dir.resolve(FILE), StandardCharsets.UTF_8);
      Files.delete(dir.resolve(FILE));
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
