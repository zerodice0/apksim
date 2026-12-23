package dev.apksim.gms.location;

import android.app.PendingIntent;
import android.content.Intent;
import android.location.Location;
import android.os.Handler;
import android.os.SystemClock;
import dev.apksim.gms.Gms;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The app's registered geofences (GeofencingClient), checked against each fix {@link Fixes} delivers; a transition is
 * sent to the PendingIntent as GeofencingEvent.fromIntent reads it. A fix is inside when it is within the radius of the
 * centre: its accuracy and the notification responsiveness are not acted on. Registrations are in memory only.
 * Everything runs on the main looper.
 */
final class Geofences {
  // Geofence transitions, and GeofencingRequest's initial trigger bits, which have the same values.
  private static final int ENTER = 1;
  private static final int EXIT = 2;
  private static final int DWELL = 4;
  /** Play services' limits for one app, and the GeofenceStatusCodes past them. */
  private static final int MAX_FENCES = 100;
  private static final int MAX_INTENTS = 5;
  static final int NOT_AVAILABLE = 1000;
  private static final int TOO_MANY_GEOFENCES = 1001;
  private static final int TOO_MANY_PENDING_INTENTS = 1002;

  private static final String EXTRA = "com.google.android.location.intent.extra.";

  private static final class Fence {
    final Parcels.Fence spec;
    final PendingIntent intent;
    final int initialTrigger;
    /** Null until the first fix. */
    Boolean inside;
    Runnable dwell;
    Runnable expiry;

    Fence(Parcels.Fence spec, PendingIntent intent, int initialTrigger) {
      this.spec = spec;
      this.intent = intent;
      this.initialTrigger = initialTrigger;
    }
  }

  private final Gms gms;
  private final Handler main;
  /** Called when a registration ends by itself. */
  private final Runnable ended;
  /** By request ID, which is what a new geofence replaces an old one by. */
  private final Map<String, Fence> fences = new LinkedHashMap<>();
  private Location last;

  Geofences(Gms gms, Handler main, Runnable ended) {
    this.gms = gms;
    this.main = main;
    this.ended = ended;
  }

  boolean isEmpty() {
    return fences.isEmpty();
  }

  /** Registers the request's geofences: 0, or the status code for why none was. */
  int add(Parcels.Fencing request, PendingIntent intent) {
    Set<String> ids = new HashSet<>();
    for (Parcels.Fence spec : request.fences()) ids.add(spec.id());
    Set<PendingIntent> intents = new HashSet<>();
    intents.add(intent);
    int kept = 0;
    for (Fence f : fences.values()) {
      if (ids.contains(f.spec.id())) continue;
      intents.add(f.intent);
      kept++;
    }
    if (kept + ids.size() > MAX_FENCES) return TOO_MANY_GEOFENCES;
    if (intents.size() > MAX_INTENTS) return TOO_MANY_PENDING_INTENTS;
    for (Parcels.Fence spec : request.fences()) {
      drop(fences.remove(spec.id()));
      long left = spec.expiresAt() == -1 ? Long.MAX_VALUE : spec.expiresAt() - SystemClock.elapsedRealtime();
      if (left <= 0) continue;
      Fence fence = new Fence(spec, intent, request.initialTrigger());
      fences.put(spec.id(), fence);
      if (spec.expiresAt() == -1) continue;
      fence.expiry = () -> {
        drop(fences.remove(spec.id()));
        log("geofence expired");
        ended.run();
      };
      main.postDelayed(fence.expiry, Fixes.delay(left));
    }
    log("geofences added");
    return 0;
  }

  void remove(Parcels.Removal removal) {
    if (removal.ids() != null) {
      for (String id : removal.ids()) drop(fences.remove(id));
    } else {
      removeFor(removal.intent());
    }
    log("geofences removed");
  }

  void clear() {
    fences.values().forEach(this::drop);
    fences.clear();
  }

  /** ENTER and EXIT for the geofences this fix is on the other side of than the last one (the first: the triggers). */
  void evaluate(Location fix) {
    last = fix;
    if (fences.isEmpty()) return;
    Map<PendingIntent, List<Parcels.Fence>> entered = new LinkedHashMap<>();
    Map<PendingIntent, List<Parcels.Fence>> exited = new LinkedHashMap<>();
    float[] distance = new float[1];
    for (Fence f : fences.values()) {
      Location.distanceBetween(f.spec.latitude(), f.spec.longitude(), fix.getLatitude(), fix.getLongitude(), distance);
      boolean inside = distance[0] <= f.spec.radius();
      if (f.inside != null && f.inside == inside) continue;
      int wanted = f.inside == null ? f.spec.transitions() & f.initialTrigger : f.spec.transitions();
      f.inside = inside;
      if (inside) {
        if ((wanted & ENTER) != 0) entered.computeIfAbsent(f.intent, k -> new ArrayList<>()).add(f.spec);
        if ((wanted & DWELL) != 0) dwell(f);
      } else {
        if (f.dwell != null) main.removeCallbacks(f.dwell);
        if ((wanted & EXIT) != 0) exited.computeIfAbsent(f.intent, k -> new ArrayList<>()).add(f.spec);
      }
    }
    exited.forEach((intent, specs) -> send(intent, EXIT, specs));
    entered.forEach((intent, specs) -> send(intent, ENTER, specs));
  }

  /** DWELL once the fixes have stayed inside for the loitering delay. */
  private void dwell(Fence fence) {
    fence.dwell = () -> send(fence.intent, DWELL, List.of(fence.spec));
    main.postDelayed(fence.dwell, fence.spec.loiteringMs());
  }

  private void send(PendingIntent intent, int transition, List<Parcels.Fence> specs) {
    ArrayList<byte[]> list = new ArrayList<>(specs.size());
    for (Parcels.Fence spec : specs) list.add(Parcels.bytes(p -> Parcels.writeFence(p, spec)));
    Intent extras = new Intent()
        .putExtra(EXTRA + "transition", transition)
        .putExtra(EXTRA + "geofence_list", list)
        .putExtra(EXTRA + "triggering_location", new Location(last));
    log("geofence " + (transition == ENTER ? "ENTER" : transition == EXIT ? "EXIT" : "DWELL") + " x" + specs.size());
    try {
      intent.send(gms.app(), 0, extras);
    } catch (PendingIntent.CanceledException e) {
      removeFor(intent);
      log("geofences dropped: the PendingIntent was cancelled");
      ended.run();
    }
  }

  /**
   * Location or Google Location Accuracy was turned off: each PendingIntent gets an error event and every registration
   * ends, so the app has to add its geofences again.
   */
  void unavailable() {
    Set<PendingIntent> told = new LinkedHashSet<>();
    for (Fence fence : fences.values()) {
      told.add(fence.intent);
      drop(fence);
    }
    fences.clear();
    for (PendingIntent intent : told) {
      try {
        intent.send(gms.app(), 0, new Intent().putExtra("gms_error_code", NOT_AVAILABLE));
      } catch (PendingIntent.CanceledException e) {
        log("a cancelled PendingIntent was not told");
      }
    }
    if (!told.isEmpty()) log("geofences removed: location is not available");
  }

  private void removeFor(PendingIntent intent) {
    fences.values().removeIf(f -> {
      if (!f.intent.equals(intent)) return false;
      drop(f);
      return true;
    });
  }

  private void drop(Fence fence) {
    if (fence == null) return;
    if (fence.dwell != null) main.removeCallbacks(fence.dwell);
    if (fence.expiry != null) main.removeCallbacks(fence.expiry);
  }

  private void log(String what) {
    gms.log("location", what + " (" + fences.size() + " geofences)");
  }
}
