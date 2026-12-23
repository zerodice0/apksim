package dev.apksim.gms.location;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/** `gms activity [TYPE [CONFIDENCE]]`: the activity the recognition requests are told, and what is registered. */
public final class ActivityCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms activity [STILL|WALKING|RUNNING|ON_BICYCLE|IN_VEHICLE|ON_FOOT"
      + "|TILTING|UNKNOWN [CONFIDENCE 0-100]]";

  @Override
  public String run(Gms gms, String[] args) {
    Activities activities = Activities.of(gms);
    if (args.length == 1) return activities.status();
    int type = Activities.type(args[1]);
    if (type < 0 || args.length > 3 || args.length == 3 && !args[2].matches("100|[0-9]{1,2}")) return USAGE;
    activities.set(type, args.length == 3 ? Integer.parseInt(args[2]) : 100);
    return "ok";
  }
}
