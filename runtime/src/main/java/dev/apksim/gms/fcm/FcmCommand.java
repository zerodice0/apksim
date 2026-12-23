package dev.apksim.gms.fcm;

import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.io.IOException;

/**
 * {@code gms fcm} (the mode, the connection and the first 12 characters of the token), {@code gms fcm mode off|local}
 * (how a session without {@code --fcm} turns FCM on) and {@code gms fcm disconnect|connect} (real FCM's connection).
 */
public final class FcmCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms fcm [mode off|local | disconnect | connect]";

  @Override
  public String run(Gms gms, String[] args) {
    String mode = GmsGate.fcm();
    try {
      if (args.length == 1) {
        return switch (mode) {
          case "local" -> LocalTokens.of(gms).status();
          case "real" -> RealFcm.of(gms).status();
          default -> "fcm off";
        };
      }
      if (args.length == 3 && args[1].equals("mode") && (args[2].equals("off") || args[2].equals("local"))) {
        if (mode.equals("real")) RealFcm.of(gms).disconnect();
        gms.state(LaunchMode.class, () -> new LaunchMode(gms));
        System.setProperty("apksim.fcm", args[2]);
        return "fcm " + args[2];
      }
      if (args.length == 2 && (args[1].equals("disconnect") || args[1].equals("connect"))) {
        if (!mode.equals("real")) return "error: gms fcm " + args[1] + " is for --fcm real";
        if (args[1].equals("disconnect")) {
          RealFcm.of(gms).disconnect();
          return "fcm disconnected";
        }
        return RealFcm.of(gms).allow() ? "fcm connecting"
            : "error: this data slot has no checked-in device yet: the app's first token request makes one";
      }
      return USAGE;
    } catch (IOException e) {
      return "error: gms fcm: " + e.getMessage();
    }
  }

  /** The launch's mode, put back when this Application is replaced: a test's `mode` command does not reach the next. */
  private static final class LaunchMode {
    LaunchMode(Gms gms) {
      String mode = System.getProperty("apksim.fcm");
      gms.onClose(() -> {
        if (mode == null) System.clearProperty("apksim.fcm");
        else System.setProperty("apksim.fcm", mode);
      });
    }
  }
}
