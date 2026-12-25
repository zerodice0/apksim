package dev.apksim.gmsfixture;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.google.android.gms.location.ActivityRecognitionResult;
import com.google.android.gms.location.ActivityTransitionResult;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingEvent;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.SleepClassifyEvent;
import com.google.android.gms.location.SleepSegmentEvent;

/**
 * Geofence events, location updates, activity recognition and sleep events with no screen's help: they arrive after the
 * activities were rebuilt too.
 */
public class FenceReceiver extends BroadcastReceiver {
  @Override
  public void onReceive(Context context, Intent intent) {
    if (LocationResult.hasResult(intent)) {
      Report.line("location.slow", "update");
      return;
    }
    if (ActivityRecognitionResult.hasResult(intent)) {
      Report.line("activity.slow", "update");
      return;
    }
    if (ActivityTransitionResult.hasResult(intent)) {
      Report.line("activity.slow", "transition");
      return;
    }
    if (SleepSegmentEvent.hasEvents(intent) || SleepClassifyEvent.hasEvents(intent)) {
      Report.line("sleep.slow", "event");
      return;
    }
    GeofencingEvent event = GeofencingEvent.fromIntent(intent);
    if (event == null || event.hasError()) {
      Report.line("location.lasting", "error");
      return;
    }
    String note = intent.getStringExtra("note");
    Report.line("location.lasting",
        (event.getGeofenceTransition() == Geofence.GEOFENCE_TRANSITION_ENTER ? "ENTER " : "other ")
            + event.getTriggeringGeofences().get(0).getRequestId() + (note == null ? "" : " note=" + note));
  }
}
