package dev.apksim.gms.adid;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/**
 * `gms adsid [reset | limit on|off | provider on|off]`: the advertising ID, a new one, the device's limit ad tracking
 * setting, and whether the device has an AndroidX provider.
 */
public final class AdIdCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms adsid [reset | limit on|off | provider on|off]";

  @Override
  public String run(Gms gms, String[] args) {
    AdvertisingId id = AdvertisingId.of(gms);
    if (args.length == 1) return id.status();
    if (args.length == 2 && args[1].equals("reset")) return id.reset();
    if (args.length == 3 && (args[2].equals("on") || args[2].equals("off"))) {
      if (args[1].equals("limit")) return id.limit(args[2].equals("on"));
      if (args[1].equals("provider")) return id.provider(args[2].equals("on"));
    }
    return USAGE;
  }
}
