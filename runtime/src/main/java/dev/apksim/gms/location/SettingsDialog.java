package dev.apksim.gms.location;

import android.app.Activity;
import android.content.Intent;
import android.location.LocationManager;
import android.provider.Settings;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;

/**
 * The dialog that asks to turn location on, which a settings check offers while it is off, answered without one: by
 * default location is turned on and the result is OK; `gms location next cancel` leaves it off, for one dialog.
 */
public final class SettingsDialog implements GmsActivity {
  private static final String STATES_EXTRA = "com.google.android.gms.location.LOCATION_SETTINGS_STATES";

  /** The next dialog's answer (`gms location next`). */
  static final class Next {
    private boolean cancel;

    static Next of(Gms gms) {
      return gms.state(Next.class, Next::new);
    }

    void set(boolean cancel) {
      this.cancel = cancel;
    }

    boolean cancel() {
      return cancel;
    }
  }

  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    Next next = Next.of(gms);
    boolean cancel = next.cancel();
    next.set(false);
    if (!cancel) {
      Settings.Secure.putInt(gms.app().getContentResolver(), Settings.Secure.LOCATION_MODE,
          Settings.Secure.LOCATION_MODE_HIGH_ACCURACY);
    }
    boolean on = gms.app().getSystemService(LocationManager.class).isLocationEnabled();
    gms.log("location", "settings dialog: " + (cancel ? "cancelled" : "location turned on"));
    Intent result = new Intent().putExtra(STATES_EXTRA, Parcels.bytes(p -> Parcels.writeSettingsStates(p, on)));
    request.finish(cancel ? Activity.RESULT_CANCELED : Activity.RESULT_OK, result);
  }
}
