package dev.apksim.gms.analytics;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/** `gms analytics [events [N] | clear]`: what the app's Firebase Analytics has recorded (Analytics). */
public final class AnalyticsCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms analytics [events [COUNT] | clear]";

  @Override
  public String run(Gms gms, String[] args) {
    Analytics analytics = Analytics.of(gms);
    if (args.length == 1) return analytics.status();
    if (args[1].equals("events") && (args.length == 2 || args.length == 3 && args[2].matches("[1-9][0-9]{0,3}"))) {
      return analytics.events(args.length == 3 ? Integer.parseInt(args[2]) : 20);
    }
    if (args.length == 2 && args[1].equals("clear")) {
      analytics.clear();
      return "ok";
    }
    return USAGE;
  }
}
