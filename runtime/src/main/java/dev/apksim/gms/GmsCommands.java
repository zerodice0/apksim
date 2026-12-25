package dev.apksim.gms;

import java.util.Arrays;

/** The `gms` control command: the simulation's state, and `gms NAME ...` for a module's. */
public final class GmsCommands {
  private GmsCommands() {}

  /** {@code a[0]} is "gms". One line. */
  public static String run(String[] a) {
    Gms gms = Gms.current();
    if (gms == null) return "error: the Play services simulation was not installed at this launch";
    if (a.length == 1) return gms.status();
    String impl = GmsTable.command(a[1]);
    if (impl == null) {
      return "error: usage: gms [fcm|signin|billing|integrity|activity|sleep|location|adsid|safetynet|wear|availability"
          + "|analytics ...]";
    }
    if (!GmsTable.present(impl)) return "error: gms " + a[1] + ": no implementation in this build";
    return gms.instance(impl, GmsCommand.class).run(gms, Arrays.copyOfRange(a, 1, a.length));
  }
}
