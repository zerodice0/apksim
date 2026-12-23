package dev.apksim.gmsfixture;

import android.Manifest;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Looper;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationListener;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.LocationSettingsRequest;
import com.google.android.gms.location.LocationSettingsStates;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Asks for the permission if it is missing, then calls the three reads whatever the answer. The settings check and the
 * other forms of the API are buttons of their own.
 */
final class LocationScreen extends Screen {
  private static final int PERMISSION = 1;
  private static final int UPDATES = 2;
  private static final String PENDING = "dev.apksim.gmsfixture.LOCATION";

  private final FusedLocationProviderClient client;
  private final CancellationTokenSource cancel = new CancellationTokenSource();
  private LocationCallback callback;
  private final LocationListener listener = counted("location.listener");
  private final LocationListener[] limited = {
    counted("location.max"), counted("location.duration"), counted("location.interval")
  };
  private final List<LocationListener> subscribed = new ArrayList<>();
  private BroadcastReceiver receiver;

  LocationScreen(MainActivity activity) {
    super(activity);
    client = LocationServices.getFusedLocationProviderClient(activity);
  }

  @Override
  void open() {
    activity.button("run location", this::run);
    activity.button("request permission", this::request);
    activity.button("check settings", this::checkSettings);
    activity.button("listen", () -> subscribe(builder(1000).build(), listener));
    activity.button("limited", this::limited);
    activity.button("availability", this::availability);
    activity.button("flush", this::flush);
    activity.button("pending intent", this::startPending);
    activity.button("remove pending", this::stopPending);
    if (granted()) run();
    else request();
  }

  private boolean granted() {
    return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        || activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
  }

  private void request() {
    activity.requestPermissions(
        new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION},
        PERMISSION);
  }

  @Override
  void onPermissions(int requestCode, int[] grantResults) {
    if (requestCode == PERMISSION) run();
  }

  private void run() {
    Report.line("location.permission", granted() ? "granted" : "denied");
    stop();
    try {
      client.getLastLocation()
          .addOnSuccessListener(location -> Report.line("location.last", describe(location)))
          .addOnFailureListener(e -> Report.failure("location.last", e));
    } catch (RuntimeException e) {
      Report.failure("location.last", e);
    }
    try {
      client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancel.getToken())
          .addOnSuccessListener(location -> Report.line("location.current", describe(location)))
          .addOnFailureListener(e -> Report.failure("location.current", e));
    } catch (RuntimeException e) {
      Report.failure("location.current", e);
    }
    updates();
  }

  private void checkSettings() {
    LocationSettingsRequest request = new LocationSettingsRequest.Builder()
        .addLocationRequest(new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000).build())
        .build();
    try {
      LocationServices.getSettingsClient(activity).checkLocationSettings(request)
          .addOnSuccessListener(response -> {
            LocationSettingsStates states = response.getLocationSettingsStates();
            Report.line("location.settings", "ok location=" + states.isLocationUsable()
                + " network=" + states.isNetworkLocationUsable());
          })
          .addOnFailureListener(e -> Report.failure("location.settings", e));
    } catch (RuntimeException e) {
      Report.failure("location.settings", e);
    }
  }

  private void updates() {
    LocationCallback first = new LocationCallback() {
      private int count;

      @Override
      public void onLocationResult(LocationResult result) {
        for (Location location : result.getLocations()) {
          if (count == UPDATES) return;
          Report.line("location.update", ++count + " " + describe(location));
        }
        if (count == UPDATES) stop();
      }
    };
    callback = first;
    try {
      client.requestLocationUpdates(
              new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000).build(), first,
              Looper.getMainLooper())
          .addOnSuccessListener(v -> Report.line("location.updates", "requested"))
          .addOnFailureListener(e -> Report.failure("location.updates", e));
    } catch (RuntimeException e) {
      Report.failure("location.updates", e);
    }
  }

  private static LocationRequest.Builder builder(long intervalMillis) {
    return new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMillis)
        .setMinUpdateIntervalMillis(Math.min(intervalMillis, 500));
  }

  /** "ITEM N t=MILLIS ok lat=... lng=...", MILLIS the fix's own time since boot. */
  private static LocationListener counted(String item) {
    int[] count = {0};
    return location -> Report.line(item, ++count[0] + " " + at(location));
  }

  private static String at(Location location) {
    return "t=" + location.getElapsedRealtimeNanos() / 1_000_000 + " " + describe(location);
  }

  private void subscribe(LocationRequest request, LocationListener to) {
    subscribed.add(to);
    client.requestLocationUpdates(request, to, Looper.getMainLooper())
        .addOnFailureListener(e -> Report.failure("location.subscribe", e));
  }

  /** Three listeners: at most 2 updates, for 4.5 seconds, and at least 3 seconds apart. */
  private void limited() {
    subscribe(builder(1000).setMaxUpdates(2).build(), limited[0]);
    subscribe(builder(1000).setDurationMillis(4500).build(), limited[1]);
    subscribe(builder(3000).build(), limited[2]);
  }

  private void availability() {
    client.getLocationAvailability()
        .addOnSuccessListener(a -> Report.line("location.availability", String.valueOf(a.isLocationAvailable())))
        .addOnFailureListener(e -> Report.failure("location.availability", e));
  }

  private void flush() {
    client.flushLocations()
        .addOnSuccessListener(v -> Report.line("location.flush", "ok"))
        .addOnFailureListener(e -> Report.failure("location.flush", e));
  }

  private PendingIntent pendingIntent() {
    return PendingIntent.getBroadcast(activity.getApplicationContext(), 1,
        new Intent(PENDING).setPackage(activity.getPackageName()),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  /** Updates by broadcast, which go on while the app is in the background. */
  private void startPending() {
    if (receiver == null) {
      receiver = new BroadcastReceiver() {
        private int count;

        @Override
        public void onReceive(Context context, Intent intent) {
          LocationResult result = LocationResult.extractResult(intent);
          Report.line("location.intent", ++count + " " + (result == null ? "no result" : at(result.getLastLocation())));
        }
      };
      activity.registerReceiver(receiver, new IntentFilter(PENDING), Context.RECEIVER_NOT_EXPORTED);
    }
    client.requestLocationUpdates(builder(1000).build(), pendingIntent())
        .addOnSuccessListener(v -> Report.line("location.pending", "requested"))
        .addOnFailureListener(e -> Report.failure("location.pending", e));
  }

  private void stopPending() {
    client.removeLocationUpdates(pendingIntent())
        .addOnSuccessListener(v -> Report.line("location.pending", "removed"))
        .addOnFailureListener(e -> Report.failure("location.pending", e));
  }

  private static String describe(Location location) {
    if (location == null) return "null";
    return String.format(Locale.US, "ok lat=%.6f lng=%.6f provider=%s", location.getLatitude(),
        location.getLongitude(), location.getProvider());
  }

  private void stop() {
    if (callback != null) client.removeLocationUpdates(callback);
    callback = null;
  }

  @Override
  void close() {
    cancel.cancel();
    stop();
    for (LocationListener each : subscribed) client.removeLocationUpdates(each);
    subscribed.clear();
    if (receiver != null) {
      client.removeLocationUpdates(pendingIntent());
      activity.unregisterReceiver(receiver);
      receiver = null;
    }
  }
}
