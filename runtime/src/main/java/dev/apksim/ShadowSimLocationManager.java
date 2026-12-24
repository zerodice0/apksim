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
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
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
 * LocationManager as AOSP answers it where Robolectric's does not: no last location from a disabled provider, which also
 * forgets what it had; no network provider with Google Location Accuracy off; a SecurityException for reading or asking
 * without either location permission; and for an app without ACCESS_FINE_LOCATION coarse fixes ({@link Fudger}),
 * updates 10 minutes apart at least and a last location that changes as seldom (LocationProviderManager's
 * MIN_COARSE_INTERVAL_MS). As on a device, a listener or getCurrentLocation asked for without the fine location stays
 * coarse after a grant; a PendingIntent gets what the permission allows when the fix is made.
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
  /** What Robolectric holds in place of each of the app's listeners. */
  private final Map<LocationListener, Registered> registered = Collections.synchronizedMap(new IdentityHashMap<>());
  private Fudger fudger;

  /** A listener as registered: AOSP fixes a request's permission level when it is made. */
  private final class Registered implements LocationListener {
    private final LocationListener listener;
    private volatile boolean coarse;

    Registered(LocationListener listener) {
      this.listener = listener;
    }

    @Override
    public void onLocationChanged(Location location) {
      listener.onLocationChanged(asAsked(location, coarse));
    }

    @Override
    public void onLocationChanged(List<Location> locations) {
      List<Location> as = new ArrayList<>(locations.size());
      for (Location location : locations) as.add(asAsked(location, coarse));
      listener.onLocationChanged(as);
    }

    @Override
    public void onFlushComplete(int requestCode) {
      listener.onFlushComplete(requestCode);
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
      listener.onStatusChanged(provider, status, extras);
    }

    @Override
    public void onProviderEnabled(String provider) {
      listener.onProviderEnabled(provider);
    }

    @Override
    public void onProviderDisabled(String provider) {
      listener.onProviderDisabled(provider);
    }
  }

  /** The listener to register for the app's {@code listener}, asked for with the permission as it is now. */
  private LocationListener asRegistered(LocationListener listener) {
    if (listener == null || listener instanceof ExactListener) return listener;
    Registered held = registered.computeIfAbsent(listener, Registered::new);
    held.coarse = !fine();
    return held;
  }

  private LocationListener registrationOf(LocationListener listener) {
    Registered held = registered.get(listener);
    return held != null ? held : listener;
  }

  /** A fix for a request made without the fine location; one that was coarse when it was made is left alone. */
  private Location asAsked(Location location, boolean coarse) {
    return location != null && coarse && location.getAccuracy() < Fudger.ACCURACY_M ? coarse(location) : location;
  }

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
    // `exact` first: it is written before Robolectric's own, which holds the coarse fix for an app without the fine one.
    Location made = exact.get(provider);
    return made != null ? new Location(made) : super.getLastKnownLocation(provider);
  }

  @Override
  public void setLastKnownLocation(String provider, Location location) {
    if (location == null) {
      exact.remove(provider);
      held.remove(provider);
    } else {
      remember(provider, location);
    }
    super.setLastKnownLocation(provider, location);
  }

  // AOSP clears the last locations of a provider that is disabled, by itself or by the location setting.

  @Override
  public void setProviderEnabled(String provider, boolean enabled) {
    super.setProviderEnabled(provider, enabled);
    if (!enabled && exact.containsKey(provider)) setLastKnownLocation(provider, null);
  }

  @Implementation
  @Override
  protected void setLocationEnabledForUser(boolean enabled, UserHandle user) {
    super.setLocationEnabledForUser(enabled, user);
    if (!enabled) forgetAll();
  }

  @Override
  public void setLocationMode(int mode) {
    super.setLocationMode(mode);
    if (mode == Settings.Secure.LOCATION_MODE_OFF) forgetAll();
  }

  private void forgetAll() {
    for (String provider : new ArrayList<>(exact.keySet())) setLastKnownLocation(provider, null);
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
    if (!isLocationEnabled() || !isProviderEnabled(provider)) return null;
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
    super.requestLocationUpdates(provider, interval(minTime, listener), minDistance, asRegistered(listener));
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, long minTime, float minDistance, LocationListener listener, Looper looper) {
    super.requestLocationUpdates(provider, interval(minTime, listener), minDistance, asRegistered(listener), looper);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, long minTime, float minDistance, Executor executor, LocationListener listener) {
    super.requestLocationUpdates(provider, interval(minTime, listener), minDistance, executor, asRegistered(listener));
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      long minTime, float minDistance, Criteria criteria, LocationListener listener, Looper looper) {
    super.requestLocationUpdates(interval(minTime, listener), minDistance, criteria, asRegistered(listener), looper);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      long minTime, float minDistance, Criteria criteria, Executor executor, LocationListener listener) {
    super.requestLocationUpdates(interval(minTime, listener), minDistance, criteria, executor, asRegistered(listener));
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
    super.requestLocationUpdates(request(request, listener), executor, asRegistered(listener));
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(LocationRequest request, LocationListener listener, Looper looper) {
    super.requestLocationUpdates(request(request, listener), asRegistered(listener), looper);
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
    super.requestLocationUpdates(provider, request(request, listener), executor, asRegistered(listener));
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(String provider, LocationRequest request, PendingIntent intent) {
    super.requestLocationUpdates(provider, request(request, null), intent);
  }

  @Implementation
  @Override
  protected void removeUpdates(LocationListener listener) {
    Registered held = registered.remove(listener);
    super.removeUpdates(held != null ? held : listener);
  }

  @Implementation
  @Override
  protected void requestFlush(String provider, LocationListener listener, int requestCode) {
    super.requestFlush(provider, registrationOf(listener), requestCode);
  }

  // One fix needs the permission too, and no interval. A disabled provider has none to give, which is said at once.

  @Implementation
  @Override
  protected void getCurrentLocation(
      String provider, CancellationSignal cancel, Executor executor, Consumer<Location> consumer) {
    requirePermission();
    if (!isProviderEnabled(provider)) {
      executor.execute(() -> consumer.accept(null));
      return;
    }
    super.getCurrentLocation(provider, cancel, executor, asRegistered(consumer));
  }

  @Implementation
  @Override
  protected void getCurrentLocation(String provider, LocationRequest request, CancellationSignal cancel,
      Executor executor, Consumer<Location> consumer) {
    requirePermission();
    if (!isProviderEnabled(provider)) {
      executor.execute(() -> consumer.accept(null));
      return;
    }
    super.getCurrentLocation(provider, request, cancel, executor, asRegistered(consumer));
  }

  private Consumer<Location> asRegistered(Consumer<Location> consumer) {
    boolean coarse = !fine();
    return location -> consumer.accept(asAsked(location, coarse));
  }

  @Implementation
  @Override
  protected void requestSingleUpdate(String provider, LocationListener listener, Looper looper) {
    requirePermission();
    super.requestSingleUpdate(provider, asRegistered(listener), looper);
  }

  @Implementation
  @Override
  protected void requestSingleUpdate(Criteria criteria, LocationListener listener, Looper looper) {
    requirePermission();
    super.requestSingleUpdate(criteria, asRegistered(listener), looper);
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
