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
 * sent to the PendingIntent as GeofencingEvent.fromIntent reads it. A fix says inside when all of its accuracy circle is
 * within the radius, outside when none of it is, and nothing in between, as two devices did. A crossing is reported the
 * geofence's notification responsiveness after the fix that made it, unless a fix crossed back first; what the first
 * fix finds is reported at once. Registrations are in memory only. Everything runs on the main looper.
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

  /**
   * When two devices first evaluated a new geofence: one found inside at registration got its ENTER at once, and its
   * DWELL this much later than the loitering delay.
   */
  private static final long FIRST_EVALUATION_MS = 4600;

  private static final String EXTRA = "com.google.android.location.intent.extra.";

  private static final class Fence {
    final Parcels.Fence spec;
    final PendingIntent intent;
    final int initialTrigger;
    /** The side last reported; null until the first fix. */
    Boolean inside;
    /** The side to report at {@link #due} (uptime), or null. */
    Boolean next;
    long due;
    /** A fix left the geofence while its DWELL was waiting. */
    boolean cut;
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
  private final Runnable report = this::report;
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
    main.removeCallbacks(report);
    fences.values().forEach(this::drop);
    fences.clear();
  }

  /** ENTER and EXIT for the geofences this fix is on the other side of than the last report (the first: the triggers). */
  void evaluate(Location fix) {
    last = fix;
    if (fences.isEmpty()) return;
    long now = SystemClock.uptimeMillis();
    float[] distance = new float[1];
    for (Fence f : fences.values()) {
      Location.distanceBetween(f.spec.latitude(), f.spec.longitude(), fix.getLatitude(), fix.getLongitude(), distance);
      float radius = f.spec.radius();
      boolean inside = distance[0] + fix.getAccuracy() <= radius;
      if (!inside && distance[0] - fix.getAccuracy() <= radius) continue;  // the fix cannot tell
      if (f.next != null) {
        if (f.inside != null && inside == f.inside) {  // back before the report: as if it never left
          f.next = null;
          if (f.cut) {
            f.cut = false;
            dwell(f, f.spec.loiteringMs());
          }
        }
      } else if (f.inside == null || inside != f.inside) {
        f.next = inside;
        f.due = now + (f.inside == null ? 0 : Math.max(0, f.spec.responsivenessMs()));
        if (!inside && f.dwell != null) {
          main.removeCallbacks(f.dwell);
          f.dwell = null;
          f.cut = true;
        }
      }
    }
    report();
  }

  /** Sends what is due, the geofences one moment moves the same way in one event, and waits for the next. */
  private void report() {
    main.removeCallbacks(report);
    long now = SystemClock.uptimeMillis();
    long soonest = Long.MAX_VALUE;
    Map<PendingIntent, List<Parcels.Fence>> entered = new LinkedHashMap<>();
    Map<PendingIntent, List<Parcels.Fence>> exited = new LinkedHashMap<>();
    for (Fence f : fences.values()) {
      if (f.next == null) continue;
      if (f.due > now) {
        soonest = Math.min(soonest, f.due);
        continue;
      }
      boolean first = f.inside == null;
      int wanted = first ? f.spec.transitions() & f.initialTrigger : f.spec.transitions();
      f.inside = f.next;
      f.next = null;
      f.cut = false;
      if (f.inside) {
        if ((wanted & ENTER) != 0) entered.computeIfAbsent(f.intent, k -> new ArrayList<>()).add(f.spec);
        if ((wanted & DWELL) != 0) dwell(f, (first ? FIRST_EVALUATION_MS : 0) + f.spec.loiteringMs());
      } else if ((wanted & EXIT) != 0) {
        exited.computeIfAbsent(f.intent, k -> new ArrayList<>()).add(f.spec);
      }
    }
    if (soonest != Long.MAX_VALUE) main.postDelayed(report, Fixes.delay(soonest - now));
    exited.forEach((intent, specs) -> send(intent, EXIT, specs));
    entered.forEach((intent, specs) -> send(intent, ENTER, specs));
  }

  /** DWELL once the fixes have stayed inside for {@code delayMs}. */
  private void dwell(Fence fence, long delayMs) {
    fence.dwell = () -> {
      fence.dwell = null;
      send(fence.intent, DWELL, List.of(fence.spec));
    };
    main.postDelayed(fence.dwell, Fixes.delay(delayMs));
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
    main.removeCallbacks(report);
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
