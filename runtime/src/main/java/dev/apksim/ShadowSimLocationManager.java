package dev.apksim;

import android.Manifest;
import android.app.PendingIntent;
import android.content.pm.PackageManager;
import android.location.Criteria;
import android.location.GnssCapabilities;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLocationManager;

/**
 * LocationManager as AOSP answers it where Robolectric's does not: no last location with location off, no network
 * provider with Google Location Accuracy off, a SecurityException for reading or asking without either location
 * permission, and for an app without ACCESS_FINE_LOCATION coarse fixes ({@link Fudger}), updates 10 minutes apart at least and a last location that changes as seldom (LocationProviderManager's
 * MIN_COARSE_INTERVAL_MS). Listeners and PendingIntents get the fix as the permission is when it is made; the interval is
 * the permission's when updates are requested.
 */
@Implements(LocationManager.class)
public class ShadowSimLocationManager extends ShadowLocationManager {
  /** AOSP's MIN_COARSE_INTERVAL_MS. */
  public static final long MIN_COARSE_INTERVAL_MS = 10 * 60 * 1000;

  /** apksim's own listener, told at every fix: it applies the permission to what it hands on. */
  public interface ExactListener extends LocationListener {}

  /** Each provider's last fix as it was made, and the one a coarse last location is made from. */
  private final Map<String, Location> exact = new ConcurrentHashMap<>();
  private final Map<String, Location> held = new ConcurrentHashMap<>();
  private Fudger fudger;

  public static boolean fine() {
    return RuntimeEnvironment.getApplication().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        == PackageManager.PERMISSION_GRANTED;
  }

  /** As AOSP's LocationPermissions does for every read and request of a location, with its message. */
  private static void requirePermission() {
    if (!fine() && RuntimeEnvironment.getApplication().checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException("uid " + Process.myUid() + " does not have "
          + Manifest.permission.ACCESS_COARSE_LOCATION + " or " + Manifest.permission.ACCESS_FINE_LOCATION + ".");
    }
  }

  /** The provider's last fix whatever the app's permission and the location setting, or null. */
  public static Location exactLastKnown(LocationManager manager, String provider) {
    ShadowSimLocationManager shadow = Shadow.extract(manager);
    return shadow.stored(provider);
  }

  private Location stored(String provider) {
    Location last = super.getLastKnownLocation(provider);
    if (last == null) return null;
    Location made = exact.get(provider);
    // Another one was stored behind simulateLocation (setLastKnownLocation).
    return made != null && made.getElapsedRealtimeNanos() == last.getElapsedRealtimeNanos() ? new Location(made) : last;
  }

  @Override
  public void simulateLocation(String provider, Location... locations) {
    boolean fine = fine();
    Location[] delivered = fine ? locations : new Location[locations.length];
    for (int i = 0; i < locations.length; i++) {
      remember(provider, locations[i]);
      remember(LocationManager.PASSIVE_PROVIDER, locations[i]);
      if (!fine) delivered[i] = coarse(locations[i]);
    }
    super.simulateLocation(provider, delivered);
  }

  private void remember(String provider, Location location) {
    Location copy = new Location(location);
    exact.put(provider, copy);
    Location old = held.get(provider);
    if (old == null || copy.getElapsedRealtimeNanos() - old.getElapsedRealtimeNanos()
        > MIN_COARSE_INTERVAL_MS * 1_000_000) {
      held.put(provider, copy);
    }
  }

  private synchronized Location coarse(Location location) {
    if (fudger == null) {
      // ANDROID_ID follows from the data slot, so the offsets do too.
      fudger = new Fudger(Settings.Secure.getString(
          RuntimeEnvironment.getApplication().getContentResolver(), Settings.Secure.ANDROID_ID));
    }
    return fudger.coarsen(location);
  }

  /** The simulated GPS gives positions and nothing else (no measurements, navigation messages, antenna info). */
  @Implementation
  @Override
  protected GnssCapabilities getGnssCapabilities() {
    GnssCapabilities set = super.getGnssCapabilities();
    return set != null ? set : new GnssCapabilities.Builder().build();
  }

  @Implementation
  @Override
  protected Location getLastKnownLocation(String provider) {
    requirePermission();
    if (!isLocationEnabled() || !network(provider)) return null;
    Location last = stored(provider);
    if (last == null || fine()) return last;
    Location old = held.get(provider);
    return coarse(old != null ? old : last);
  }

  @Implementation
  @Override
  protected boolean isProviderEnabled(String provider) {
    return network(provider) && super.isProviderEnabled(provider);
  }

  /** False for the network provider with Google Location Accuracy off, which Play services' is on a device. */
  private static boolean network(String provider) {
    return !LocationManager.NETWORK_PROVIDER.equals(provider)
        || LocationSim.accuracy(RuntimeEnvironment.getApplication().getContentResolver());
  }

  // Every way to ask for updates: the permission, and the interval of an app without the fine location.

  private static long interval(long millis, LocationListener listener) {
    if (listener instanceof ExactListener) return millis;
    requirePermission();
    return fine() ? millis : Math.max(millis, MIN_COARSE_INTERVAL_MS);
  }

  private static LocationRequest request(LocationRequest request, LocationListener listener) {
    if (listener instanceof ExactListener) return request;
    requirePermission();
    if (fine()) return request;
    return new LocationRequest.Builder(request)
        .setIntervalMillis(Math.max(request.getIntervalMillis(), MIN_COARSE_INTERVAL_MS))
        .setMinUpdateIntervalMillis(Math.max(request.getMinUpdateIntervalMillis(), MIN_COARSE_INTERVAL_MS))
        .build();
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(String provider, long minTime, float minDistance, LocationListener listener) {
    super.requestLocationUpdates(provider, interval(minTime, listener), minDistance, listener);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, long minTime, float minDistance, LocationListener listener, Looper looper) {
    super.requestLocationUpdates(provider, interval(minTime, listener), minDistance, listener, looper);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, long minTime, float minDistance, Executor executor, LocationListener listener) {
    super.requestLocationUpdates(provider, interval(minTime, listener), minDistance, executor, listener);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      long minTime, float minDistance, Criteria criteria, LocationListener listener, Looper looper) {
    super.requestLocationUpdates(interval(minTime, listener), minDistance, criteria, listener, looper);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      long minTime, float minDistance, Criteria criteria, Executor executor, LocationListener listener) {
    super.requestLocationUpdates(interval(minTime, listener), minDistance, criteria, executor, listener);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(String provider, long minTime, float minDistance, PendingIntent intent) {
    super.requestLocationUpdates(provider, interval(minTime, null), minDistance, intent);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(long minTime, float minDistance, Criteria criteria, PendingIntent intent) {
    super.requestLocationUpdates(interval(minTime, null), minDistance, criteria, intent);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(LocationRequest request, Executor executor, LocationListener listener) {
    super.requestLocationUpdates(request(request, listener), executor, listener);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(LocationRequest request, LocationListener listener, Looper looper) {
    super.requestLocationUpdates(request(request, listener), listener, looper);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(LocationRequest request, PendingIntent intent) {
    super.requestLocationUpdates(request(request, null), intent);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, LocationRequest request, Executor executor, LocationListener listener) {
    super.requestLocationUpdates(provider, request(request, listener), executor, listener);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(String provider, LocationRequest request, PendingIntent intent) {
    super.requestLocationUpdates(provider, request(request, null), intent);
  }

  // One fix needs the permission too, and no interval.

  @Implementation
  @Override
  protected void getCurrentLocation(
      String provider, CancellationSignal cancel, Executor executor, Consumer<Location> consumer) {
    requirePermission();
    super.getCurrentLocation(provider, cancel, executor, consumer);
  }

  @Implementation
  @Override
  protected void getCurrentLocation(String provider, LocationRequest request, CancellationSignal cancel,
      Executor executor, Consumer<Location> consumer) {
    requirePermission();
    super.getCurrentLocation(provider, request, cancel, executor, consumer);
  }

  @Implementation
  @Override
  protected void requestSingleUpdate(String provider, LocationListener listener, Looper looper) {
    requirePermission();
    super.requestSingleUpdate(provider, listener, looper);
  }

  @Implementation
  @Override
  protected void requestSingleUpdate(Criteria criteria, LocationListener listener, Looper looper) {
    requirePermission();
    super.requestSingleUpdate(criteria, listener, looper);
  }

  @Implementation
  @Override
  protected void requestSingleUpdate(String provider, PendingIntent intent) {
    requirePermission();
    super.requestSingleUpdate(provider, intent);
  }

  @Implementation
  @Override
  protected void requestSingleUpdate(Criteria criteria, PendingIntent intent) {
    requirePermission();
    super.requestSingleUpdate(criteria, intent);
  }
}
