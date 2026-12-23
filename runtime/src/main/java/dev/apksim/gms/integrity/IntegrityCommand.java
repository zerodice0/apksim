package dev.apksim.gms.integrity;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/** `gms integrity [verdict KEY=VALUE... | next ok|error CODE]`: the test tokens' verdict and the next answer. */
public final class IntegrityCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms integrity [verdict [device=MEETS_DEVICE_INTEGRITY|"
      + "MEETS_BASIC_INTEGRITY|none] [app=PLAY_RECOGNIZED|UNRECOGNIZED_VERSION|UNEVALUATED]"
      + " [licensing=LICENSED|UNLICENSED|UNEVALUATED] | next ok|error CODE]";

  @Override
  public String run(Gms gms, String[] args) {
    IntegrityService.State state = IntegrityService.State.of(gms);
    if (args.length == 1) return state.status();
    if (args.length < 3) return USAGE;
    switch (args[1]) {
      case "verdict" -> {
        String device = null;
        String app = null;
        String licensing = null;
        for (int i = 2; i < args.length; i++) {
          if (args[i].matches("device=(MEETS_DEVICE_INTEGRITY|MEETS_BASIC_INTEGRITY|none)")) {
            device = args[i].substring("device=".length());
          } else if (args[i].matches("app=(PLAY_RECOGNIZED|UNRECOGNIZED_VERSION|UNEVALUATED)")) {
            app = args[i].substring("app=".length());
          } else if (args[i].matches("licensing=(LICENSED|UNLICENSED|UNEVALUATED)")) {
            licensing = args[i].substring("licensing=".length());
          } else {
            return USAGE;
          }
        }
        state.verdict(device, app, licensing);
        return "ok: verdict " + state.verdict();
      }
      case "next" -> {
        if (args.length == 3 && args[2].equals("ok")) state.next(0);
        // The codes of IntegrityErrorCode and StandardIntegrityErrorCode.
        else if (args.length == 4 && args[2].equals("error") && args[3].matches("-([1-9]|1[0-9]|100)")) {
          state.next(Integer.parseInt(args[3]));
        } else return USAGE;
        return "ok";
      }
      default -> {
        return USAGE;
      }
    }
  }
}
