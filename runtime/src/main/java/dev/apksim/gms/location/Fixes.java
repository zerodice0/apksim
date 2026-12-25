package dev.apksim.gms.location;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;
import android.provider.Settings;
import dev.apksim.Fudger;
import dev.apksim.LocationSim;
import dev.apksim.ShadowSimLocationManager;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.Registrations;
import dev.apksim.gms.RestartState;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * What the fused location clients are waiting for, fed by the framework's {@code fused} provider: one framework
 * listener while anything waits, none otherwise. Each request's interval, distance, count and duration are applied
 * here, and the registered geofences are checked against each fix. In mock mode the fixes are the app's mock locations
 * instead. With the device's location setting off there are no fixes, mock ones neither, and subscriptions are told
 * that location is unavailable. With Google Location Accuracy off there is no network location: balanced and low power
 * requests get only the fixes GPS finds for a high accuracy one. Either switch off ends the geofences. A client without
 * the fine location, or asking for coarse fixes, gets them coarsened ({@link Fudger}), and one without it gets updates 10
 * minutes apart at least.
 * Everything runs on the main looper, but for mock mode and the reads a client may block for ({@link #last},
 * {@link #lastSeen}, {@link #available}); durations are the app's clock. Client callbacks go through {@link Gms#reply}.
 * The PendingIntent updates and the geofences outlive a client's process on a device: a restart, a replay and the next
 * launch get them back (RestartState, Registrations), and a replay mock mode too.
 */
final class Fixes implements ShadowSimLocationManager.ExactListener, RestartState.Holder {
  /** A restart line's first int. */
  private static final int KEPT_MOCK = 1;
  private static final int KEPT_UPDATES = 2;
  private static final int KEPT_GEOFENCE = 3;
  private static final String PROVIDER = LocationManager.FUSED_PROVIDER;
  private static final String STATUS_CALLBACK = "com.google.android.gms.location.internal.ILocationStatusCallback";
  private static final String AVAILABILITY_CALLBACK =
      "com.google.android.gms.location.internal.ILocationAvailabilityStatusCallback";
  private static final String RESULT_CALLBACK = "com.google.android.gms.location.ILocationCallback";
  private static final String LISTENER = "com.google.android.gms.location.ILocationListener";
  private static final String RESULT_EXTRA = "com.google.android.gms.location.EXTRA_LOCATION_RESULT_BYTES";
  /** What a client up to 20 reads a PendingIntent's updates from: its own LocationResult object. */
  private static final String OLD_RESULT_EXTRA = "com.google.android.gms.location.EXTRA_LOCATION_RESULT";
  private static final String RESULT_CLASS = "com.google.android.gms.location.LocationResult";
  /** A PendingIntent's availability is the client's own LocationAvailability object, in every version. */
  private static final String AVAILABILITY_EXTRA = "com.google.android.gms.location.EXTRA_LOCATION_AVAILABILITY";
  private static final String AVAILABILITY_CLASS = "com.google.android.gms.location.LocationAvailability";
  /** Granularity's values besides 0, what the permission allows. */
  static final int GRANULARITY_COARSE = 1;
  static final int GRANULARITY_FINE = 2;
  /** How long a getCurrentLocation without a duration of its own waits for a fix. */
  private static final long CURRENT_TIMEOUT_MS = 30_000;

  /** A getCurrentLocation that has no answer yet. */
  static final class Pending {
    private final GmsCall owner;
    private final Parcels.Single request;
    private final IBinder callback;
    private Runnable timeout;
    private boolean done;

    Pending(GmsCall owner, Parcels.Single request, IBinder callback) {
      this.owner = owner;
      this.request = request;
      this.callback = callback;
    }
  }

  /** A requestLocationUpdates: its listener, callback or PendingIntent, and what was sent to it. */
  private static final class Subscription {
    final GmsCall owner;
    final Parcels.Receiver receiver;
    final Parcels.Request request;
    Runnable expiry;
    /** The uptime {@link #expiry} runs at. */
    long expiresAt;
    Location sent;
    int updates;
    boolean available;

    Subscription(GmsCall owner, Parcels.Receiver receiver, Parcels.Request request) {
      this.owner = owner;
      this.receiver = receiver;
      this.request = request;
    }

    boolean isFor(Parcels.Receiver other) {
      return other.intent() != null ? other.intent().equals(receiver.intent()) : other.binder() == receiver.binder();
    }
  }

  private final Gms gms;
  private final LocationManager manager;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final List<Subscription> subscriptions = new ArrayList<>();
  private final List<Pending> pending = new ArrayList<>();
  private final Geofences geofences;
  private boolean listening;
  /** Whether the app's LocationAvailability could not be made, and that was said. */
  private boolean noAvailabilityClass;
  private final ContentObserver locationSwitch;
  private volatile boolean mocking;
  /** The last mock location, in mock mode. */
  private volatile Location mock;
  private volatile Fudger fudger;

  private Fixes(Gms gms) {
    this.gms = gms;
    manager = gms.app().getSystemService(LocationManager.class);
    geofences = new Geofences(gms, main, this::stopIfIdle);
    locationSwitch = new ContentObserver(main) {
      @Override
      public void onChange(boolean selfChange) {
        locationSwitched();
      }

      // Robolectric's instrumented ContentObserver has this, which javac does not see.
      public Object $$robo$getData() {
        try {
          return ContentObserver.class.getField("__robo_data__").get(this);
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(e);
        }
      }
    };
    gms.app().getContentResolver().registerContentObserver(
        Settings.Secure.getUriFor(Settings.Secure.LOCATION_MODE), false, locationSwitch);
    gms.app().getContentResolver().registerContentObserver(
        Settings.Secure.getUriFor(LocationSim.ACCURACY_SETTING), false, locationSwitch);
    gms.onClose(this::close);
  }

  static Fixes of(Gms gms) {
    return gms.state(Fixes.class, () -> new Fixes(gms));
  }

  /** Mock mode ends when its client's process dies, as setMockMode documents: not kept through a restart. */
  @Override
  public List<String> checkpointCommands() {
    List<String> lines = new ArrayList<>();
    if (mocking) {
      Location held = mock;
      RestartState.registration(lines, gms, LocationService.class, p -> {
        p.writeInt(KEPT_MOCK);
        writeLocation(p, held);
      });
    }
    return lines;
  }

  @Override
  public List<String> restartCommands() {
    return List.of();
  }

  @Override
  public List<String> registrationLines() {
    List<String> lines = new ArrayList<>();
    for (Subscription s : subscriptions) {
      if (s.receiver.type() != Parcels.Receiver.PENDING_INTENT) continue;  // the others end with the process
      Parcels.Request r = s.request;
      RestartState.registration(lines, gms, LocationService.class, s.receiver.intent(), p -> {
        p.writeInt(KEPT_UPDATES);
        p.writeLong(r.intervalMs());
        p.writeFloat(r.minDistance());
        p.writeInt(r.maxUpdates());
        p.writeLong(r.durationMs() == Long.MAX_VALUE ? Long.MAX_VALUE
            : Math.max(0, s.expiresAt - SystemClock.uptimeMillis()));
        p.writeLong(r.maxAgeMs());
        p.writeInt(r.granularity());
        p.writeInt(r.priority());
        p.writeInt(r.legacy() ? 1 : 0);
        p.writeInt(s.updates);
        // What the interval and the smallest distance are measured from.
        writeLocation(p, s.sent);
      });
    }
    geofences.save(lines, KEPT_GEOFENCE);
    return lines;
  }

  /** One line of {@link #registrationLines} or {@link #checkpointCommands}. Nothing is sent: the app has had it. */
  void restore(Parcel in) {
    switch (in.readInt()) {
      case KEPT_MOCK -> {
        mocking = true;
        mock = readLocation(in);
        log("mock mode restored");
      }
      case KEPT_UPDATES -> {
        long interval = in.readLong();
        float minDistance = in.readFloat();
        int maxUpdates = in.readInt();
        long duration = in.readLong();
        long maxAge = in.readLong();
        int granularity = in.readInt();
        int priority = in.readInt();
        boolean legacy = in.readInt() != 0;
        int updates = in.readInt();
        Location sent = readLocation(in);
        PendingIntent to = RestartState.readPendingIntent(in, gms.app());
        if (duration != Long.MAX_VALUE) {
          duration -= RestartState.away();
          if (duration <= 0) {
            log("updates expired");
            return;
          }
        }
        Parcels.Request request = new Parcels.Request(interval, minDistance, maxUpdates, duration, maxAge, granularity,
            priority, legacy, false);
        Subscription subscription =
            new Subscription(null, new Parcels.Receiver(Parcels.Receiver.PENDING_INTENT, null, null, to), request);
        subscription.updates = updates;
        subscription.sent = sent;
        subscriptions.add(subscription);
        expireLater(subscription);
        listen();
        log("updates restored");
        LocationService.heldBack(gms, "location", LocationService.mayGetUpdates(gms.app()), "a location permission");
      }
      case KEPT_GEOFENCE -> {
        geofences.restore(in);
        if (geofences.isEmpty()) stopIfIdle();
        else listen();
        LocationService.heldBack(gms, "location", LocationService.mayGetGeofences(gms.app()),
            "ACCESS_FINE_LOCATION and ACCESS_BACKGROUND_LOCATION");
      }
      default -> throw new IllegalArgumentException("unknown location registration");
    }
  }

  /** A fix, or null, with how old it is: {@link #readLocation} gives it that age on another process's clock. */
  static void writeLocation(Parcel out, Location fix) {
    out.writeInt(fix == null ? 0 : 1);
    if (fix == null) return;
    fix.writeToParcel(out, 0);
    out.writeLong(SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos());
  }

  static Location readLocation(Parcel in) {
    if (in.readInt() == 0) return null;
    Location fix = Location.CREATOR.createFromParcel(in);
    // Below zero for a fix older than this process's clock; never 0, which is "no time".
    long at = SystemClock.elapsedRealtimeNanos() - in.readLong() - RestartState.away() * 1_000_000;
    fix.setElapsedRealtimeNanos(at == 0 ? -1 : at);
    return fix;
  }

  /** The device's location setting or Google Location Accuracy changed. */
  private void locationSwitched() {
    boolean on = manager.isLocationEnabled();
    if (!on || !accuracy()) {
      geofences.unavailable();
      stopIfIdle();
    }
    if (!on) {
      for (Pending p : new ArrayList<>(pending)) {
        finish(p);
        answer(p.callback, null);
      }
      for (Subscription s : new ArrayList<>(subscriptions)) {
        s.sent = null;
        unavailable(s);
      }
      return;
    }
    boolean gps = gpsInUse();
    for (Subscription s : new ArrayList<>(subscriptions)) {
      if (!served(s.request.priority(), gps)) unavailable(s);
    }
    Location fix = cached(Long.MAX_VALUE);
    if (fix != null) deliver(fix);
  }

  private boolean accuracy() {
    return LocationSim.accuracy(gms.app().getContentResolver());
  }

  /** Whether a waiting request has GPS on. */
  private boolean gpsInUse() {
    for (Subscription s : subscriptions) {
      if (s.request.priority() == Parcels.PRIORITY_HIGH_ACCURACY) return true;
    }
    for (Pending p : pending) {
      if (p.request.priority() == Parcels.PRIORITY_HIGH_ACCURACY) return true;
    }
    return false;
  }

  /**
   * Whether a request of this priority gets fixes: a balanced or low power one relies on network location, and without
   * it sees only what GPS finds for another request.
   */
  private boolean served(int priority, boolean gps) {
    return priority != Parcels.PRIORITY_BALANCED && priority != Parcels.PRIORITY_LOW_POWER || gps || mocking
        || accuracy();
  }

  /** On the caller's thread, as {@link #mockLocation}: a read right after one sees it. */
  void last(Parcels.Single request, IBinder callback) {
    answer(callback, seen(cached(request.maxAgeMs()), request.granularity()));
  }

  /** The last fix as the app may see it, for a call that waits for the answer: on any thread. */
  Location lastSeen() {
    return seen(cached(Long.MAX_VALUE), 0);
  }

  /** On any thread. */
  boolean available() {
    return cached(Long.MAX_VALUE) != null;
  }

  void current(Pending wanted) {
    if (wanted.done) return;  // cancelled before it got here
    Location cached =
        served(wanted.request.priority(), gpsInUse()) ? cached(wanted.request.maxAgeMs()) : null;
    long duration = wanted.request.durationMs();
    if (cached != null || duration == 0 || !manager.isLocationEnabled()) {
      wanted.done = true;
      answer(wanted.callback, seen(cached, wanted.request.granularity()));
      return;
    }
    wanted.timeout = () -> {
      finish(wanted);
      answer(wanted.callback, null);
    };
    pending.add(wanted);
    main.postDelayed(wanted.timeout, duration == Long.MAX_VALUE ? CURRENT_TIMEOUT_MS : delay(duration));
    listen();
  }

  void cancel(Pending wanted) {
    finish(wanted);
  }

  void register(GmsCall owner, Parcels.Receiver receiver, Parcels.Request request, Runnable registered) {
    subscriptions.removeIf(s -> {
      boolean replaced = s.isFor(receiver) || receiver.replaced() != null && s.receiver.binder() == receiver.replaced();
      if (replaced) main.removeCallbacks(s.expiry);
      return replaced;
    });
    Subscription subscription = new Subscription(owner, receiver, request);
    subscriptions.add(subscription);
    log("updates requested");
    listen();
    registered.run();
    expireLater(subscription);
    Location cached = served(request.priority(), gpsInUse()) ? cached(Long.MAX_VALUE) : null;
    subscription.available = cached != null;
    boolean now = cached != null && age(cached) <= request.maxAgeMs();
    // A PendingIntent's availability comes with its fix when there is one at once. A request made with location off is
    // told nothing, as on a device.
    if (manager.isLocationEnabled() && (!now || receiver.type() != Parcels.Receiver.PENDING_INTENT)) {
      sendAvailability(subscription);
    }
    if (now) offer(subscription, cached, gpsInUse());
  }

  private void expireLater(Subscription subscription) {
    Parcels.Request request = subscription.request;
    if (request.durationMs() == Long.MAX_VALUE) return;
    subscription.expiry = () -> {
      // That client's getCurrentLocation() answers null from an empty result.
      if (request.emptyAtExpiry() && subscription.updates == 0
          && subscription.receiver.type() == Parcels.Receiver.CALLBACK) {
        send(subscription, null);
      }
      remove(subscription, "updates expired");
    };
    long left = delay(request.durationMs());
    subscription.expiresAt = SystemClock.uptimeMillis() + left;
    main.postDelayed(subscription.expiry, left);
  }

  void unregister(Parcels.Receiver receiver, Runnable removed) {
    for (Subscription s : new ArrayList<>(subscriptions)) {
      if (s.isFor(receiver)) remove(s, "updates removed");
    }
    removed.run();
  }

  void availability(Parcels.Receiver receiver) {
    boolean available = available();
    gms.reply(() -> {
      Parcel out = Wire.call(AVAILABILITY_CALLBACK);
      out.writeInt(1);
      Wire.writeStatus(out, Wire.Status.SUCCESS);
      out.writeInt(1);
      Parcels.writeAvailability(out, available);
      Wire.send(receiver.binder(), 1, out);
    });
  }

  void addGeofences(Parcels.Fencing request, PendingIntent intent, IntConsumer result) {
    if (!manager.isLocationEnabled() || !accuracy()) {
      result.accept(Geofences.NOT_AVAILABLE);
      return;
    }
    result.accept(geofences.add(request, intent));
    if (geofences.isEmpty()) {
      stopIfIdle();  // the request replaced the last ones with expired ones
      return;
    }
    listen();
    Location cached = cached(Long.MAX_VALUE);
    if (cached != null) geofences.evaluate(cached);
  }

  void removeGeofences(Parcels.Removal removal, Runnable removed) {
    geofences.remove(removal);
    removed.run();
    stopIfIdle();
  }

  /**
   * From here the fused clients and the geofences see only mock locations; the framework's providers go on. On the
   * caller's thread, so that a getLastLocation() right after sees it.
   */
  void mockMode(boolean on) {
    if (on == mocking) return;
    mock = null;
    mocking = on;
    main.post(() -> {
      // The other source's fix times must not hold back the first of this one's.
      for (Subscription s : subscriptions) s.sent = null;
      log(on ? "mock mode on" : "mock mode off");
    });
  }

  /** False, and nothing done, with mock mode off. As {@link #mockMode} on the caller's thread. */
  boolean mockLocation(Location location) {
    if (!mocking) return false;
    Location fix = new Location(location);
    if (fix.getProvider() == null) fix.setProvider(PROVIDER);  // a device keeps the app's
    fix.setMock(true);
    if (fix.getElapsedRealtimeNanos() == 0) fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
    if (fix.getTime() == 0) fix.setTime(SimClock.currentTimeMillis());
    mock = fix;
    main.post(() -> deliver(new Location(fix)));
    return true;
  }

  /**
   * The connection of {@code owner} was unbound. A PendingIntent's updates and the geofences stay, as on a device: an
   * idle client unbinds soon after registering one (15 s in the background), which is what those are for.
   */
  void drop(GmsCall owner) {
    for (Subscription s : new ArrayList<>(subscriptions)) {
      if (s.owner == owner && s.receiver.type() != Parcels.Receiver.PENDING_INTENT) remove(s, "updates dropped on unbind");
    }
    for (Pending p : new ArrayList<>(pending)) {
      if (p.owner == owner) finish(p);
    }
    log("client unbound");
  }

  /** The next test or launch: nothing of this Application stays registered. */
  void close() {
    gms.app().getContentResolver().unregisterContentObserver(locationSwitch);
    for (Subscription s : subscriptions) main.removeCallbacks(s.expiry);
    for (Pending p : pending) main.removeCallbacks(p.timeout);
    subscriptions.clear();
    pending.clear();
    geofences.clear();
    stopIfIdle();
  }

  @Override
  public void onLocationChanged(Location location) {
    if (mocking) return;
    // Without the fine location the framework's is coarse already; the geofences and seen() start from the exact one.
    Location exact =
        ShadowSimLocationManager.fine() ? null : ShadowSimLocationManager.exactLastKnown(manager, PROVIDER);
    deliver(fused(exact != null ? exact : location));
  }

  private void deliver(Location fix) {
    if (!manager.isLocationEnabled()) return;  // a mock location with the setting off
    boolean gps = gpsInUse();
    for (Pending p : new ArrayList<>(pending)) {
      if (!served(p.request.priority(), gps)) continue;
      finish(p);
      answer(p.callback, seen(fix, p.request.granularity()));
    }
    for (Subscription s : new ArrayList<>(subscriptions)) offer(s, fix, gps);
    geofences.evaluate(fix);
  }

  @Override
  public void onProviderEnabled(String provider) {}

  /** `location none`. A fix turns availability back on (offer). */
  @Override
  public void onProviderDisabled(String provider) {
    if (mocking) return;
    for (Subscription s : new ArrayList<>(subscriptions)) unavailable(s);
  }

  private void unavailable(Subscription s) {
    if (!s.available) return;
    s.available = false;
    sendAvailability(s);
  }

  private boolean heldBack(Subscription s) {
    return s.receiver.type() == Parcels.Receiver.PENDING_INTENT && !LocationService.mayGetUpdates(gms.app());
  }

  private void offer(Subscription s, Location raw, boolean gps) {
    if (heldBack(s)) return;
    if (!served(s.request.priority(), gps)) {
      unavailable(s);
      return;
    }
    Location fix = seen(raw, s.request.granularity());
    long interval = ShadowSimLocationManager.fine() ? s.request.intervalMs()
        : Math.max(s.request.intervalMs(), ShadowSimLocationManager.MIN_COARSE_INTERVAL_MS);
    // By the fixes' own times: when the looper delivers them is not part of the interval.
    boolean held = s.sent != null
        && ((fix.getElapsedRealtimeNanos() - s.sent.getElapsedRealtimeNanos()) / 1_000_000 < interval
            || s.sent.distanceTo(fix) < s.request.minDistance());
    // Location is available again whether or not this fix is sent; a PendingIntent's goes with a fix that is.
    if (!s.available) {
      s.available = true;
      if (held || s.receiver.type() != Parcels.Receiver.PENDING_INTENT) sendAvailability(s);
    }
    if (held) return;
    s.sent = fix;
    if (s.receiver.type() == Parcels.Receiver.PENDING_INTENT) Registrations.changed(gms);
    send(s, fix);
    if (++s.updates >= s.request.maxUpdates()) remove(s, "updates complete");
  }

  /** The fix as a client asking for this granularity sees it; null stays null. */
  private Location seen(Location fix, int granularity) {
    if (fix == null || granularity != GRANULARITY_COARSE
        && gms.app().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
      return fix;
    }
    Fudger coarsen = fudger;
    if (coarsen == null) {
      // ANDROID_ID follows from the data slot, so the offsets do too.
      coarsen = new Fudger(Settings.Secure.getString(gms.app().getContentResolver(), Settings.Secure.ANDROID_ID));
      fudger = coarsen;
    }
    return coarsen.coarsen(fix);
  }

  /** {@code fix} is null only for a LocationCallback's empty result. */
  private void send(Subscription s, Location fix) {
    switch (s.receiver.type()) {
      case Parcels.Receiver.CALLBACK -> gms.reply(() -> {
        Parcel out = Wire.call(RESULT_CALLBACK);
        out.writeInt(1);
        Parcels.writeResult(out, fix);
        Wire.send(s.receiver.binder(), 1, out);
      });
      case Parcels.Receiver.LISTENER -> gms.reply(() -> {
        Parcel out = Wire.call(LISTENER);
        out.writeInt(1);
        fix.writeToParcel(out, 0);
        Wire.send(s.receiver.binder(), 1, out);
      });
      case Parcels.Receiver.PENDING_INTENT -> {
        Intent extras = new Intent();
        if (s.request.legacy()) {
          Parcelable result = appObject(RESULT_CLASS, p -> Parcels.writeResult(p, fix));
          if (result == null) {
            gms.log("location", "cannot make the app's LocationResult");
            remove(s, "updates dropped");
            return;
          }
          extras.putExtra(OLD_RESULT_EXTRA, result);
        } else {
          extras.putExtra(RESULT_EXTRA, Parcels.bytes(p -> Parcels.writeResult(p, fix)));
        }
        Parcelable availability = availability(s);
        if (availability != null) extras.putExtra(AVAILABILITY_EXTRA, availability);
        sendIntent(s, extras);
      }
      default -> gms.log("location", "receiver type " + s.receiver.type() + " is not simulated");
    }
  }

  private void sendIntent(Subscription s, Intent extras) {
    try {
      s.receiver.intent().send(gms.app(), 0, extras);
    } catch (PendingIntent.CanceledException e) {
      remove(s, "updates dropped: the PendingIntent was cancelled");
    }
  }

  /** The app's LocationAvailability, or null, said once: a release build whose code never reads it has none. */
  private Parcelable availability(Subscription s) {
    boolean available = s.available;
    Parcelable made = appObject(AVAILABILITY_CLASS, p -> Parcels.writeAvailability(p, available));
    if (made == null && !noAvailabilityClass) {
      noAvailabilityClass = true;
      gms.log("location", "no availability for a PendingIntent: cannot make the app's LocationAvailability");
    }
    return made;
  }

  /**
   * The app's object made by its CREATOR from what {@code writer} writes (R8 keeps the name and CREATOR of a
   * ReflectedParcelable), or null when this library's cannot be read.
   */
  private Parcelable appObject(String name, Consumer<Parcel> writer) {
    Parcel p = Parcel.obtain();
    try {
      Parcelable.Creator<?> creator =
          (Parcelable.Creator<?>) gms.app().getClassLoader().loadClass(name).getField("CREATOR").get(null);
      writer.accept(p);
      p.setDataPosition(0);
      return (Parcelable) creator.createFromParcel(p);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    } finally {
      p.recycle();
    }
  }

  /** onLocationAvailability to a LocationCallback; to a PendingIntent, an Intent with the availability alone. */
  private void sendAvailability(Subscription s) {
    if (heldBack(s)) return;
    if (s.receiver.type() == Parcels.Receiver.PENDING_INTENT) {
      Parcelable availability = availability(s);
      if (availability != null) sendIntent(s, new Intent().putExtra(AVAILABILITY_EXTRA, availability));
      return;
    }
    if (s.receiver.type() != Parcels.Receiver.CALLBACK) return;
    boolean available = s.available;
    gms.reply(() -> {
      Parcel out = Wire.call(RESULT_CALLBACK);
      out.writeInt(1);
      Parcels.writeAvailability(out, available);
      Wire.send(s.receiver.binder(), 2, out);
    });
  }

  private void answer(IBinder callback, Location fix) {
    gms.reply(() -> {
      Parcel out = Wire.call(STATUS_CALLBACK);
      out.writeInt(1);
      Wire.writeStatus(out, Wire.Status.SUCCESS);
      if (fix == null) {
        out.writeInt(0);
      } else {
        out.writeInt(1);
        fix.writeToParcel(out, 0);
      }
      Wire.send(callback, 1, out);
    });
  }

  /**
   * The provider's last fix (in mock mode the last mock location), or null with none (`location none`, no mock location
   * yet) or one older than {@code maxAgeMs}.
   */
  private Location cached(long maxAgeMs) {
    if (!manager.isLocationEnabled()) return null;  // mock ones neither
    if (mocking) {
      Location held = mock;  // read once: another thread may turn mock mode off
      return held == null || age(held) > maxAgeMs ? null : new Location(held);
    }
    if (!manager.isProviderEnabled(PROVIDER)) return null;
    Location last = ShadowSimLocationManager.exactLastKnown(manager, PROVIDER);
    if (last == null || age(last) > maxAgeMs) return null;
    return fused(last);
  }

  /** A delay for postDelayed, whose uptime plus delay overflows near Long.MAX_VALUE. */
  static long delay(long millis) {
    return Math.min(millis, Integer.MAX_VALUE);
  }

  private static long age(Location location) {
    return (SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1_000_000;
  }

  /** As the app is to see it: from the fused provider, on the app's wall clock (`clock`). */
  private static Location fused(Location from) {
    Location location = new Location(from);
    location.setProvider(PROVIDER);
    location.setTime(SimClock.currentTimeMillis() - age(from));
    return location;
  }

  private void remove(Subscription s, String why) {
    if (!subscriptions.remove(s)) return;
    main.removeCallbacks(s.expiry);
    log(why);
    stopIfIdle();
  }

  private void finish(Pending wanted) {
    wanted.done = true;
    if (!pending.remove(wanted)) return;
    main.removeCallbacks(wanted.timeout);
    stopIfIdle();
  }

  private void listen() {
    if (listening) return;
    listening = true;
    manager.requestLocationUpdates(PROVIDER, 0, 0, this, Looper.getMainLooper());
  }

  private void stopIfIdle() {
    if (!listening || !subscriptions.isEmpty() || !pending.isEmpty() || !geofences.isEmpty()) return;
    listening = false;
    manager.removeUpdates(this);
    log("framework updates stopped");
  }

  private void log(String what) {
    Registrations.changed(gms);
    gms.log("location", what + " (" + subscriptions.size() + " subscribed)");
  }
}
