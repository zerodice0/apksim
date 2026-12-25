package dev.apksim.gms.location;

import android.os.Parcel;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import dev.apksim.gms.RestartState;

/**
 * `gms activity [TYPE [CONFIDENCE] | routes on|off]`: the activity the recognition requests are told, whether the
 * built-in location routes set it, and what is registered.
 */
public final class ActivityCommand implements GmsCommand, RestartState.Restorer {
  private static final String USAGE = "error: usage: gms activity [STILL|WALKING|RUNNING|ON_BICYCLE|IN_VEHICLE|ON_FOOT"
      + "|TILTING|UNKNOWN [CONFIDENCE 0-100] | routes on|off]";

  /** A built-in location route started ("run", "bike", "drive"), or a position or none took its place (null). */
  public static void route(String route) {
    Gms gms = Gms.current();
    if (gms != null) Activities.of(gms).route(route);
  }

  /** A GPX route started: none of the built-in ones is remembered. */
  public static void forgetRoute() {
    Gms gms = Gms.current();
    if (gms != null) Activities.of(gms).forgetRoute();
  }

  @Override
  public void restore(Gms gms, Parcel in) {
    Activities.of(gms).restore(in);
  }

  @Override
  public String run(Gms gms, String[] args) {
    Activities activities = Activities.of(gms);
    if (args.length == 1) return activities.status();
    if (args[1].equals("routes")) {
      if (args.length != 3 || !args[2].equals("on") && !args[2].equals("off")) return USAGE;
      activities.followRoutes(args[2].equals("on"));
      return "ok";
    }
    int type = Activities.type(args[1]);
    if (type < 0 || args.length > 3 || args.length == 3 && !args[2].matches("100|[0-9]{1,2}")) return USAGE;
    activities.set(type, args.length == 3 ? Integer.parseInt(args[2]) : 100);
    return "ok";
  }
}
