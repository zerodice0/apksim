package dev.apksim.gms.integrity;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.util.Arrays;

/**
 * `gms integrity [verdict KEY=VALUE... | optin NAME=on|off... | next ok|error CODE|dialog RESULT | expire]`: the test
 * tokens' verdicts, the optional ones opted in, the next answer and the standard token providers' expiry.
 */
public final class IntegrityCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms integrity [verdict [device=LABEL[,LABEL...]|none]"
      + " [app=PLAY_RECOGNIZED|UNRECOGNIZED_VERSION|UNEVALUATED] [licensing=LICENSED|UNLICENSED|UNEVALUATED]"
      + " [sdk=N|current|none] [recent=LEVEL_1|LEVEL_2|LEVEL_3|LEVEL_4|UNEVALUATED] [access=APP[,APP...]|none]"
      + " [protect=NO_ISSUES|NO_DATA|POSSIBLE_RISK|MEDIUM_RISK|HIGH_RISK|UNEVALUATED] [recall=BITS|none]"
      + " [location=RISK[,RISK...]|none] [account=UNEVALUATED|UNUSUAL|UNKNOWN|TYPICAL_BASIC|TYPICAL_STRONG]"
      + " | optin all|labels|attributes|recent|recall|access|protect|location|account|testing=on|off..."
      + " | next ok|error CODE|dialog successful|cancelled|failed|unavailable | expire]";

  @Override
  public String run(Gms gms, String[] args) {
    IntegrityService.State state = IntegrityService.State.of(gms);
    if (args.length == 1) return state.status();
    String[] rest = Arrays.copyOfRange(args, 2, args.length);
    switch (args[1]) {
      case "verdict" -> {
        String set = rest.length == 0 ? null : state.verdict(rest);
        return set == null ? USAGE : "ok: verdict " + set;
      }
      case "optin" -> {
        String now = rest.length == 0 ? null : state.optIn(rest);
        return now == null ? USAGE : "ok: optin " + now;
      }
      case "next" -> {
        if (rest.length == 1 && rest[0].equals("ok")) state.next(0);
        // The codes of IntegrityErrorCode and StandardIntegrityErrorCode.
        else if (rest.length == 2 && rest[0].equals("error") && rest[1].matches("-([1-9]|1[0-9]|100)")) {
          state.next(Integer.parseInt(rest[1]));
        } else if (rest.length == 2 && rest[0].equals("dialog")
            && rest[1].matches("successful|cancelled|failed|unavailable")) {
          state.nextDialog(rest[1]);
        } else return USAGE;
        return "ok";
      }
      case "expire" -> {
        if (rest.length != 0) return USAGE;
        state.expire();
        return "ok";
      }
      default -> {
        return USAGE;
      }
    }
  }
}
