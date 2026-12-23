package dev.apksim.gms.safetynet;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/** `gms safetynet [verifyapps on|off | harmful add PACKAGE CATEGORY | harmful clear]`: what Verify Apps answers. */
public final class SafetyNetCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms safetynet [verifyapps on|off | harmful add PACKAGE CATEGORY"
      + " | harmful clear]";

  @Override
  public String run(Gms gms, String[] args) {
    SafetyNetState state = SafetyNetState.of(gms);
    if (args.length == 1) return state.status();
    if (args.length == 3 && args[1].equals("verifyapps") && (args[2].equals("on") || args[2].equals("off"))) {
      state.verifyApps(args[2].equals("on"));
    } else if (args.length == 3 && args[1].equals("harmful") && args[2].equals("clear")) {
      state.clearHarmful();
    } else if (args.length == 5 && args[1].equals("harmful") && args[2].equals("add")
        && args[3].matches("[A-Za-z0-9_.]{1,150}") && args[4].matches("[1-9]|1[0-9]|2[01]")) {  // VerifyAppsConstants
      state.addHarmful(args[3], Integer.parseInt(args[4]));
    } else {
      return USAGE;
    }
    return "ok";
  }
}
