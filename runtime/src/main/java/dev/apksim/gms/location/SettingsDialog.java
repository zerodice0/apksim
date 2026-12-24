package dev.apksim.gms.location;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.location.LocationManager;
import android.provider.Settings;
import dev.apksim.LocationSim;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import dev.apksim.gms.RestartState;
import java.util.List;

/**
 * The dialog that asks to turn location, and for more than passive requests Google Location Accuracy, on, which a
 * settings check offers while they are off, answered without one: by default they are turned on and the result is OK;
 * `gms location next cancel` leaves them, for one dialog.
 */
public final class SettingsDialog implements GmsActivity {
  /** Whether the request needs Google Location Accuracy, in the dialog's intent. */
  static final String ACCURACY_EXTRA = "accuracy";
  private static final String STATES_EXTRA = "com.google.android.gms.location.LOCATION_SETTINGS_STATES";

  /** The next dialog's answer (`gms location next`). */
  static final class Next implements RestartState.Holder {
    private volatile boolean cancel;

    static Next of(Gms gms) {
      return gms.state(Next.class, Next::new);
    }

    void set(boolean cancel) {
      this.cancel = cancel;
    }

    boolean cancel() {
      return cancel;
    }

    @Override
    public List<String> restartCommands() {
      return cancel ? List.of("gms location next cancel") : List.of();
    }
  }

  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    Next next = Next.of(gms);
    boolean cancel = next.cancel();
    next.set(false);
    ContentResolver resolver = gms.app().getContentResolver();
    if (!cancel) {
      Settings.Secure.putInt(resolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_HIGH_ACCURACY);
      if (request.intent().getBooleanExtra(ACCURACY_EXTRA, false)) {
        Settings.Secure.putInt(resolver, LocationSim.ACCURACY_SETTING, 1);
      }
    }
    boolean on = gms.app().getSystemService(LocationManager.class).isLocationEnabled();
    boolean network = on && LocationSim.accuracy(resolver);
    gms.log("location", "settings dialog: " + (cancel ? "cancelled" : "turned on"));
    Intent result =
        new Intent().putExtra(STATES_EXTRA, Parcels.bytes(p -> Parcels.writeSettingsStates(p, on, network)));
    request.finish(cancel ? Activity.RESULT_CANCELED : Activity.RESULT_OK, result);
  }
}
