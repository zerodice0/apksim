package dev.apksim.gmsfixture.legacy;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Location;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.GoogleApiClient;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingClient;
import com.google.android.gms.location.GeofencingEvent;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.LocationAvailability;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationListener;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.tasks.Task;
import java.util.List;
import java.util.Locale;

/**
 * On launch: the last and current location, updates to a callback, a PendingIntent and, through a GoogleApiClient, a
 * listener. Buttons for a geofence and for mock mode. Each result is one "gms-fixture: ITEM RESULT" log line.
 */
@SuppressWarnings({"deprecation", "MissingPermission"})
public class LegacyActivity extends Activity {
  private static final String UPDATES = "dev.apksim.gmsfixture.legacy.LOCATION";
  private static final String FENCE = "dev.apksim.gmsfixture.legacy.GEOFENCE";

  private FusedLocationProviderClient client;
  private GeofencingClient geofencing;
  private GoogleApiClient api;
  private LinearLayout buttons;

  private static void line(String item, String result) {
    Log.i("gms-fixture", item + " " + result.replace('\n', ' '));
  }

  private static void failure(String item, Throwable e) {
    line(item, "failure " + (e instanceof ApiException ? "code=" + ((ApiException) e).getStatusCode() + " " : "") + e);
  }

  private static <T> void report(String item, String done, Task<T> task) {
    task.addOnSuccessListener(v -> line(item, done)).addOnFailureListener(e -> failure(item, e));
  }

  private static String describe(Location location) {
    if (location == null) return "null";
    return String.format(Locale.US, "ok lat=%.6f lng=%.6f provider=%s", location.getLatitude(),
        location.getLongitude(), location.getProvider());
  }

  private static LocationRequest every(long millis) {
    return LocationRequest.create().setInterval(millis).setFastestInterval(millis / 2)
        .setPriority(LocationRequest.PRIORITY_HIGH_ACCURACY);
  }

  private void button(String text, Runnable pressed) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    buttons.addView(button);
  }

  private PendingIntent broadcast(String action, int code) {
    return PendingIntent.getBroadcast(getApplicationContext(), code, new Intent(action).setPackage(getPackageName()),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.VERTICAL);
    buttons.setFitsSystemWindows(true);
    setContentView(buttons);
    client = LocationServices.getFusedLocationProviderClient(this);
    geofencing = LocationServices.getGeofencingClient(this);
    button("geofence", this::addGeofence);
    button("remove geofence", () -> report("legacy.geofence", "removed", geofencing.removeGeofences(List.of("home"))));
    button("mock", this::mock);
    listen(UPDATES, intent -> {
      LocationResult result = LocationResult.extractResult(intent);
      LocationAvailability availability = LocationAvailability.extractLocationAvailability(intent);
      if (availability != null) line("legacy.intentAvailability", String.valueOf(availability.isLocationAvailable()));
      if (result == null && availability != null) return;  // the availability alone
      line("legacy.intent", result == null ? "no result" : describe(result.getLastLocation()));
    });
    listen(FENCE, intent -> {
      GeofencingEvent event = GeofencingEvent.fromIntent(intent);
      if (event == null || event.hasError()) {
        line("legacy.fence", "error");
        return;
      }
      line("legacy.fence", (event.getGeofenceTransition() == Geofence.GEOFENCE_TRANSITION_ENTER ? "ENTER "
          : event.getGeofenceTransition() == Geofence.GEOFENCE_TRANSITION_EXIT ? "EXIT " : "DWELL ")
          + event.getTriggeringGeofences().get(0).getRequestId());
    });
    start();
  }

  private void listen(String action, java.util.function.Consumer<Intent> received) {
    registerReceiver(new BroadcastReceiver() {
      @Override
      public void onReceive(Context context, Intent intent) {
        received.accept(intent);
      }
    }, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
  }

  private void start() {
    client.getLastLocation()
        .addOnSuccessListener(location -> line("legacy.last", describe(location)))
        .addOnFailureListener(e -> failure("legacy.last", e));
    client.getCurrentLocation(LocationRequest.PRIORITY_HIGH_ACCURACY, null)
        .addOnSuccessListener(location -> line("legacy.current", describe(location)))
        .addOnFailureListener(e -> failure("legacy.current", e));
    client.getLocationAvailability()
        .addOnSuccessListener(a -> line("legacy.availability", String.valueOf(a.isLocationAvailable())))
        .addOnFailureListener(e -> failure("legacy.availability", e));
    LocationCallback callback = new LocationCallback() {
      private int count;

      @Override
      public void onLocationResult(LocationResult result) {
        if (count == 2) return;
        line("legacy.callback", ++count + " " + describe(result.getLastLocation()));
        if (count == 2) report("legacy.callbackRemoved", "ok", client.removeLocationUpdates(this));
      }
    };
    report("legacy.callbackRequested", "ok", client.requestLocationUpdates(every(1000), callback, Looper.getMainLooper()));
    report("legacy.intentRequested", "ok", client.requestLocationUpdates(every(1000), broadcast(UPDATES, 1)));
    api = new GoogleApiClient.Builder(this)
        .addApi(LocationServices.API)
        .addConnectionCallbacks(new GoogleApiClient.ConnectionCallbacks() {
          @Override
          public void onConnected(Bundle hint) {
            Runnable last = () -> line("legacy.api.last",
                describe(LocationServices.FusedLocationApi.getLastLocation(api)));
            if (BuildConfig.LAST_ON_MAIN) last.run();
            else new Thread(last).start();
            LocationListener listener = new LocationListener() {
              private int count;

              @Override
              public void onLocationChanged(Location location) {
                line("legacy.api.update", ++count + " " + describe(location));
              }
            };
            LocationServices.FusedLocationApi.requestLocationUpdates(api, every(1000), listener, Looper.getMainLooper())
                .setResultCallback(status -> line("legacy.api.requested", String.valueOf(status.isSuccess())));
          }

          @Override
          public void onConnectionSuspended(int cause) {
            line("legacy.api", "suspended " + cause);
          }
        })
        .addOnConnectionFailedListener(result -> line("legacy.api", "failed " + result.getErrorCode()))
        .build();
    api.connect();
  }

  private void addGeofence() {
    GeofencingRequest request = new GeofencingRequest.Builder()
        .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
        .addGeofence(new Geofence.Builder()
            .setRequestId("home")
            .setCircularRegion(37.5665, 126.9780, 200)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT)
            .build())
        .build();
    report("legacy.geofence", "added", geofencing.addGeofences(request, broadcast(FENCE, 2)));
  }

  private void mock() {
    Location there = new Location("mock");
    there.setLatitude(48.8584);
    there.setLongitude(2.2945);
    there.setAccuracy(3);
    there.setTime(System.currentTimeMillis());
    there.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
    report("legacy.mock", "on", client.setMockMode(true));
    client.setMockLocation(there)
        .continueWithTask(set -> client.getLastLocation())
        .addOnSuccessListener(location -> line("legacy.mocked", describe(location)))
        .addOnFailureListener(e -> failure("legacy.mocked", e));
  }

  @Override
  protected void onDestroy() {
    client.removeLocationUpdates(broadcast(UPDATES, 1));
    if (api != null) api.disconnect();
    super.onDestroy();
  }
}
