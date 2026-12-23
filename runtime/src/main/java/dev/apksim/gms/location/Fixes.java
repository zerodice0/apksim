package dev.apksim.gms.location;

import android.app.PendingIntent;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.List;

/**
 * What the fused location clients are waiting for, fed by the framework's {@code fused} provider: one framework
 * listener while anything waits, none otherwise. Each request's interval, distance, count and duration are applied
 * here. Everything runs on the main looper; durations are the app's clock. Client callbacks go through
 * {@link Gms#reply}.
 */
final class Fixes implements LocationListener {
  private static final String PROVIDER = LocationManager.FUSED_PROVIDER;
  private static final String STATUS_CALLBACK = "com.google.android.gms.location.internal.ILocationStatusCallback";
  private static final String AVAILABILITY_CALLBACK =
      "com.google.android.gms.location.internal.ILocationAvailabilityStatusCallback";
  private static final String RESULT_CALLBACK = "com.google.android.gms.location.ILocationCallback";
  private static final String LISTENER = "com.google.android.gms.location.ILocationListener";
  private static final String RESULT_EXTRA = "com.google.android.gms.location.EXTRA_LOCATION_RESULT_BYTES";
  /** How long a getCurrentLocation without a duration of its own waits for a fix. */
  private static final long CURRENT_TIMEOUT_MS = 30_000;

  /** A getCurrentLocation that has no answer yet. */
  static final class Pending {
    private final GmsCall owner;
    private final Parcels.Single request;
    private final Parcels.Receiver receiver;
    private Runnable timeout;
    private boolean done;

    Pending(GmsCall owner, Parcels.Single request, Parcels.Receiver receiver) {
      this.owner = owner;
      this.request = request;
      this.receiver = receiver;
    }
  }

  /** A requestLocationUpdates: its listener, callback or PendingIntent, and what was sent to it. */
  private static final class Subscription {
    final GmsCall owner;
    final Parcels.Receiver receiver;
    final Parcels.Request request;
    Runnable expiry;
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
  private boolean listening;

  Fixes(Gms gms) {
    this.gms = gms;
    manager = gms.app().getSystemService(LocationManager.class);
  }

  void last(Parcels.Single request, Parcels.Receiver receiver) {
    answer(receiver.binder(), cached(request.maxAgeMs()));
  }

  void current(Pending wanted) {
    if (wanted.done) return;  // cancelled before it got here
    Location cached = cached(wanted.request.maxAgeMs());
    long duration = wanted.request.durationMs();
    if (cached != null || duration == 0) {
      wanted.done = true;
      answer(wanted.receiver.binder(), cached);
      return;
    }
    wanted.timeout = () -> {
      finish(wanted);
      answer(wanted.receiver.binder(), null);
    };
    pending.add(wanted);
    main.postDelayed(wanted.timeout, duration == Long.MAX_VALUE ? CURRENT_TIMEOUT_MS : duration);
    listen();
  }

  void cancel(Pending wanted) {
    finish(wanted);
  }

  void register(GmsCall owner, Parcels.Receiver receiver, Parcels.Request request, IBinder status) {
    subscriptions.removeIf(s -> {
      boolean replaced = s.isFor(receiver) || receiver.replaced() != null && s.receiver.binder() == receiver.replaced();
      if (replaced) main.removeCallbacks(s.expiry);
      return replaced;
    });
    Subscription subscription = new Subscription(owner, receiver, request);
    subscriptions.add(subscription);
    log("updates requested");
    listen();
    succeed(status);
    if (request.durationMs() != Long.MAX_VALUE) {
      subscription.expiry = () -> remove(subscription, "updates expired");
      main.postDelayed(subscription.expiry, request.durationMs());
    }
    Location cached = cached(Long.MAX_VALUE);
    subscription.available = cached != null;
    sendAvailability(subscription);
    if (cached != null && age(cached) <= request.maxAgeMs()) offer(subscription, cached);
  }

  void unregister(Parcels.Receiver receiver, IBinder status) {
    for (Subscription s : new ArrayList<>(subscriptions)) {
      if (s.isFor(receiver)) remove(s, "updates removed");
    }
    succeed(status);
  }

  void availability(Parcels.Receiver receiver) {
    boolean available = cached(Long.MAX_VALUE) != null;
    gms.reply(() -> {
      Parcel out = Wire.call(AVAILABILITY_CALLBACK);
      out.writeInt(1);
      Wire.writeStatus(out, Wire.Status.SUCCESS);
      out.writeInt(1);
      Parcels.writeAvailability(out, available);
      Wire.send(receiver.binder(), 1, out);
    });
  }

  /**
   * The connection of {@code owner} was unbound. A PendingIntent's updates stay, as on a device: an idle client unbinds
   * soon after registering one (15 s in the background), which is what that form is for.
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
    for (Subscription s : subscriptions) main.removeCallbacks(s.expiry);
    for (Pending p : pending) main.removeCallbacks(p.timeout);
    subscriptions.clear();
    pending.clear();
    stopIfIdle();
  }

  @Override
  public void onLocationChanged(Location location) {
    Location fix = fused(location);
    for (Pending p : new ArrayList<>(pending)) {
      finish(p);
      answer(p.receiver.binder(), fix);
    }
    for (Subscription s : new ArrayList<>(subscriptions)) offer(s, fix);
  }

  @Override
  public void onProviderEnabled(String provider) {}

  /** `location none`. A fix turns availability back on (offer). */
  @Override
  public void onProviderDisabled(String provider) {
    for (Subscription s : subscriptions) {
      if (!s.available) continue;
      s.available = false;
      sendAvailability(s);
    }
  }

  private void offer(Subscription s, Location fix) {
    // By the fixes' own times: when the looper delivers them is not part of the interval.
    if (s.sent != null && ((fix.getElapsedRealtimeNanos() - s.sent.getElapsedRealtimeNanos()) / 1_000_000
        < s.request.intervalMs() || s.sent.distanceTo(fix) < s.request.minDistance())) {
      return;
    }
    if (!s.available) {
      s.available = true;
      sendAvailability(s);
    }
    s.sent = fix;
    send(s, fix);
    if (++s.updates >= s.request.maxUpdates()) remove(s, "updates complete");
  }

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
        // LocationResult.extractResult unmarshals it with the app's own CREATOR.
        Parcel parcel = Parcel.obtain();
        Parcels.writeResult(parcel, fix);
        Intent extras = new Intent().putExtra(RESULT_EXTRA, parcel.marshall());
        parcel.recycle();
        try {
          s.receiver.intent().send(gms.app(), 0, extras);
        } catch (PendingIntent.CanceledException e) {
          remove(s, "updates dropped: the PendingIntent was cancelled");
        }
      }
      default -> gms.log("location", "receiver type " + s.receiver.type() + " is not simulated");
    }
  }

  /**
   * onLocationAvailability, to a LocationCallback. A PendingIntent's availability extra is a Parcelable of the client's
   * own class, which the simulation does not name, and is not sent.
   */
  private void sendAvailability(Subscription s) {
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

  private void succeed(IBinder status) {
    if (status != null) Wire.statusCallback(gms, status, Wire.Status.SUCCESS);
  }

  /** The provider's last fix, or null with no location set (`location none`) or one older than {@code maxAgeMs}. */
  private Location cached(long maxAgeMs) {
    if (!manager.isProviderEnabled(PROVIDER)) return null;
    Location last = manager.getLastKnownLocation(PROVIDER);
    if (last == null || age(last) > maxAgeMs) return null;
    return fused(last);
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
    if (!listening || !subscriptions.isEmpty() || !pending.isEmpty()) return;
    listening = false;
    manager.removeUpdates(this);
    log("framework updates stopped");
  }

  private void log(String what) {
    gms.log("location", what + " (" + subscriptions.size() + " subscribed)");
  }
}
