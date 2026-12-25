package dev.apksim.gms;

import java.util.ArrayList;
import java.util.List;

/**
 * `gms availability [ok|1|2|3|9 | next ok|cancel]`: the state Play services is in, as the codes of
 * GoogleApiAvailability that the library calls resolvable. The package in the app's PackageManager is put in that state,
 * so the library's own check answers the code; the screen its resolution opens (Resolution) puts it right. Kept across
 * the app's restart of its process (RestartState).
 */
public final class Availability implements GmsCommand {
  /** ConnectionResult's codes. */
  static final int OK = 0, SERVICE_MISSING = 1, SERVICE_VERSION_UPDATE_REQUIRED = 2, SERVICE_DISABLED = 3,
      SERVICE_INVALID = 9;

  private static final String USAGE = "error: usage: gms availability [ok|1|2|3|9 | next ok|cancel]";

  private static final class State implements RestartState.Holder {
    int code;
    boolean cancelNext;

    @Override
    public List<String> restartCommands() {
      List<String> commands = new ArrayList<>();
      if (code != OK) commands.add("gms availability " + code);
      if (cancelNext) commands.add("gms availability next cancel");
      return commands;
    }
  }

  private static State of(Gms gms) {
    return gms.state(State.class, State::new);
  }

  /** Whether Play services' own services can run: not when the package is missing or disabled. */
  public static boolean runs(Gms gms) {
    int code = of(gms).code;
    return code != SERVICE_MISSING && code != SERVICE_DISABLED;
  }

  /**
   * A resolution screen came up: the Play Store's page installs or updates, the Settings page enables. True if that put
   * Play services right; false if there was nothing for this page to do, or `next cancel` backed out of it.
   */
  static boolean resolve(Gms gms, boolean store) {
    State state = of(gms);
    boolean cancel = state.cancelNext;
    state.cancelNext = false;
    boolean repairs = store ? state.code == SERVICE_MISSING || state.code == SERVICE_VERSION_UPDATE_REQUIRED
        : state.code == SERVICE_DISABLED;
    if (cancel || !repairs) return false;
    set(gms, OK);
    return true;
  }

  private static void set(Gms gms, int code) {
    State state = of(gms);
    if (state.code == code) return;
    state.code = code;
    gms.log("availability", "Play services is " + name(code));
    GmsPackages.services(gms, code);
    // A device replaces or stops the package's process for any of these: what was connected to it is disconnected.
    if (code != OK) GmsBinds.drop(gms);
  }

  private static String name(int code) {
    return switch (code) {
      case SERVICE_MISSING -> "SERVICE_MISSING";
      case SERVICE_VERSION_UPDATE_REQUIRED -> "SERVICE_VERSION_UPDATE_REQUIRED";
      case SERVICE_DISABLED -> "SERVICE_DISABLED";
      case SERVICE_INVALID -> "SERVICE_INVALID";
      default -> "available";
    };
  }

  private static String status(Gms gms) {
    State state = of(gms);
    return "availability: " + (state.code == OK ? "ok" : state.code + " " + name(state.code))
        + (state.cancelNext ? "; the next resolution screen is cancelled" : "");
  }

  @Override
  public String run(Gms gms, String[] args) {
    if (args.length == 1) return status(gms);
    if (args.length == 3 && args[1].equals("next") && args[2].matches("ok|cancel")) {
      of(gms).cancelNext = args[2].equals("cancel");
      return "ok";
    }
    if (args.length != 2 || !args[1].matches("ok|[1239]")) return USAGE;
    set(gms, args[1].equals("ok") ? OK : Integer.parseInt(args[1]));
    return "ok: " + status(gms);
  }
}
