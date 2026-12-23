package dev.apksim.gmsfixture;

import android.Manifest;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Looper;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.LocationSettingsRequest;
import com.google.android.gms.location.LocationSettingsStates;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;
import java.util.Locale;

/**
 * Asks for the permission if it is missing, then calls the three reads whatever the answer. The settings check is a
 * button of its own.
 */
final class LocationScreen extends Screen {
  private static final int PERMISSION = 1;
  private static final int UPDATES = 2;

  private final FusedLocationProviderClient client;
  private final CancellationTokenSource cancel = new CancellationTokenSource();
  private LocationCallback callback;

  LocationScreen(MainActivity activity) {
    super(activity);
    client = LocationServices.getFusedLocationProviderClient(activity);
  }

  @Override
  void open() {
    activity.button("run location", this::run);
    activity.button("request permission", this::request);
    activity.button("check settings", this::checkSettings);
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
  }
}
