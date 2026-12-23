package dev.apksim.gms.location;

import android.location.LocationManager;
import dev.apksim.LocationSim;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;

/** `gms location [next ok|cancel]`: how the dialog that asks to turn location or its accuracy on is answered. */
public final class LocationCommand implements GmsCommand {
  @Override
  public String run(Gms gms, String[] args) {
    SettingsDialog.Next next = SettingsDialog.Next.of(gms);
    if (args.length == 1) {
      boolean on = gms.app().getSystemService(LocationManager.class).isLocationEnabled();
      return "location " + (on ? "on" : "off") + ", accuracy "
          + (LocationSim.accuracy(gms.app().getContentResolver()) ? "on" : "off") + "; next settings dialog "
          + (next.cancel() ? "cancel" : "ok");
    }
    if (args.length != 3 || !args[1].equals("next") || !args[2].equals("ok") && !args[2].equals("cancel")) {
      return "error: usage: gms location [next ok|cancel]";
    }
    next.set(args[2].equals("cancel"));
    return "ok";
  }
}
