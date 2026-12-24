package dev.apksim.gmsfixture;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingEvent;
import com.google.android.gms.location.LocationResult;

/**
 * Geofence events and location updates with no screen's help: they arrive after the activities were rebuilt too.
 */
public class FenceReceiver extends BroadcastReceiver {
  @Override
  public void onReceive(Context context, Intent intent) {
    if (LocationResult.hasResult(intent)) {
      Report.line("location.slow", "update");
      return;
    }
    GeofencingEvent event = GeofencingEvent.fromIntent(intent);
    if (event == null || event.hasError()) {
      Report.line("location.lasting", "error");
      return;
    }
    Report.line("location.lasting",
        (event.getGeofenceTransition() == Geofence.GEOFENCE_TRANSITION_ENTER ? "ENTER " : "other ")
            + event.getTriggeringGeofences().get(0).getRequestId());
  }
}
