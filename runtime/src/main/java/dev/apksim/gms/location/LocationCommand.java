package dev.apksim.gms.location;

import android.location.LocationManager;
import android.provider.Settings;
import dev.apksim.LocationSim;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/**
 * `gms location [next ok|cancel | mock-app any|selected|none]`: how the dialog that asks to turn location or its
 * accuracy on is answered, and the developer options' "Select mock location app": {@code any} (the default) lets the
 * app mock without being selected, {@code selected} and {@code none} ask for it as a device does.
 */
public final class LocationCommand implements GmsCommand {
  /** A secure setting of apksim's own, so that it is kept in the data slot and --setting gives it. */
  private static final String MOCK_APP_SETTING = "apksim_mock_location_app";
  private static final String USAGE = "error: usage: gms location [next ok|cancel | mock-app any|selected|none]";

  /** Whether the app may not mock the location: the device asks for a selected mock location app, and it is not. */
  static boolean mockRefused(Gms gms) {
    return "none".equals(mockApp(gms));
  }

  private static String mockApp(Gms gms) {
    String value = Settings.Secure.getString(gms.app().getContentResolver(), MOCK_APP_SETTING);
    return value == null ? "any" : value;
  }

  @Override
  public String run(Gms gms, String[] args) {
    SettingsDialog.Next next = SettingsDialog.Next.of(gms);
    if (args.length == 1) {
      boolean on = gms.app().getSystemService(LocationManager.class).isLocationEnabled();
      return "location " + (on ? "on" : "off") + ", accuracy "
          + (LocationSim.accuracy(gms.app().getContentResolver()) ? "on" : "off") + "; next settings dialog "
          + (next.cancel() ? "cancel" : "ok") + (mockApp(gms).equals("any") ? "" : "; mock location app " + mockApp(gms));
    }
    if (args.length == 3 && args[1].equals("mock-app") && args[2].matches("any|selected|none")) {
      Settings.Secure.putString(gms.app().getContentResolver(), MOCK_APP_SETTING, args[2]);
      return "ok";
    }
    if (args.length != 3 || !args[1].equals("next") || !args[2].equals("ok") && !args[2].equals("cancel")) {
      return USAGE;
    }
    next.set(args[2].equals("cancel"));
    return "ok";
  }
}
