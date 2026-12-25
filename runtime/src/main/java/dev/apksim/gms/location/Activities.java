package dev.apksim.gms.location;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.Registrations;
import dev.apksim.gms.RestartState;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Activity recognition (ActivityRecognitionClient): the activity is what `gms activity` last said, STILL until then. An
 * update request gets an ActivityRecognitionResult at once, at each change and every detection interval; a transition
 * request gets an ActivityTransitionResult at each change it asked for. Registrations outlive the app's process
 * (RestartState, Registrations). Everything runs on the main looper.
 */
final class Activities implements RestartState.Holder {
  // DetectedActivity's types.
  private static final int IN_VEHICLE = 0;
  private static final int ON_BICYCLE = 1;
  private static final int ON_FOOT = 2;
  private static final int STILL = 3;
  private static final int UNKNOWN = 4;
  private static final int TILTING = 5;
  private static final int WALKING = 7;
  private static final int RUNNING = 8;
  /** By type; no type 6. */
  private static final String[] NAMES =
      {"IN_VEHICLE", "ON_BICYCLE", "ON_FOOT", "STILL", "UNKNOWN", "TILTING", null, "WALKING", "RUNNING"};
  private static final int ENTER = 0;
  private static final int EXIT = 1;
  private static final long MIN_PERIOD_MS = 1000;
  /** A restart line's first int. */
  private static final int KEPT_UPDATES = 1;
  private static final int KEPT_TRANSITIONS = 2;
  private static final String RESULT_EXTRA = "com.google.android.location.internal.EXTRA_ACTIVITY_RESULT";
  private static final String TRANSITION_EXTRA =
      "com.google.android.location.internal.EXTRA_ACTIVITY_TRANSITION_RESULT";

  private static final class Updates {
    final PendingIntent intent;
    final long periodMs;
    Runnable tick;
    /** The uptime {@link #tick} is to run at next; 0 before its first run. */
    long nextAt;

    Updates(PendingIntent intent, long periodMs) {
      this.intent = intent;
      this.periodMs = periodMs;
    }
  }

  private final Gms gms;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<PendingIntent, Updates> updates = new LinkedHashMap<>();
  private final Map<PendingIntent, List<Parcels.Transition>> transitions = new LinkedHashMap<>();
  /** `gms activity routes on`: the built-in routes set the activity. */
  private boolean followRoutes;
  /** The built-in route the location is on, or null. */
  private String route;
  private int current = STILL;
  private int confidence = 100;
  /** The activity transitions start from: UNKNOWN and TILTING are not activities to enter or leave. */
  private int tracked = STILL;

  private Activities(Gms gms) {
    this.gms = gms;
    gms.onClose(this::close);
  }

  static Activities of(Gms gms) {
    return gms.state(Activities.class, () -> new Activities(gms));
  }

  /** The type named, or -1. */
  static int type(String name) {
    for (int i = 0; i < NAMES.length; i++) {
      if (name.equalsIgnoreCase(NAMES[i])) return i;
    }
    return -1;
  }

  String status() {
    return "activity " + NAMES[current] + " " + confidence + "; " + updates.size() + " update requests, "
        + transitions.size() + " transition requests" + (followRoutes ? "; routes set the activity" : "");
  }

  void followRoutes(boolean on) {
    followRoutes = on;
    if (on && route != null) set(routeType(route), 100);
  }

  /** The location's built-in route, or null once it is a position again. */
  /** A route that is none of the built-in ones took over: the activity stays. */
  void forgetRoute() {
    route = null;
  }

  void route(String started) {
    String last = route;
    route = started;
    if (!followRoutes) return;
    if (started != null) set(routeType(started), 100);
    else if (last != null) set(STILL, 100);  // the route ended: the device came to rest
  }

  private static int routeType(String route) {
    return route.equals("run") ? RUNNING : route.equals("bike") ? ON_BICYCLE : IN_VEHICLE;
  }

  /** {@code status} is null for the old requestActivityUpdates, which takes no callback. */
  void request(PendingIntent intent, long intervalMs, IBinder status) {
    Updates request = add(intent, intervalMs);
    log("updates requested");
    succeed(status);
    main.post(request.tick);
  }

  private Updates add(PendingIntent intent, long intervalMs) {
    stop(intent);
    Updates request = new Updates(intent, Fixes.delay(Math.max(MIN_PERIOD_MS, intervalMs)));
    request.tick = () -> {
      schedule(request, request.periodMs);
      send(request);
    };
    updates.put(intent, request);
    return request;
  }

  void remove(PendingIntent intent) {
    stop(intent);
    log("updates removed");
  }

  void requestTransitions(PendingIntent intent, List<Parcels.Transition> wanted, IBinder status) {
    transitions.put(intent, wanted);
    log("transitions requested");
    succeed(status);
  }

  void removeTransitions(PendingIntent intent, IBinder status) {
    transitions.remove(intent);
    log("transitions removed");
    succeed(status);
  }

  private void schedule(Updates request, long delay) {
    request.nextAt = SystemClock.uptimeMillis() + delay;
    main.postDelayed(request.tick, delay);
  }

  @Override
  public List<String> restartCommands() {
    List<String> commands = new ArrayList<>();
    // TILTING and UNKNOWN leave the activity transitions start from as it was: set that one first.
    if (tracked != STILL && tracked != current) commands.add("gms activity " + NAMES[tracked]);
    if (current != STILL || confidence != 100) commands.add("gms activity " + NAMES[current] + " " + confidence);
    if (followRoutes) commands.add("gms activity routes on");
    return commands;
  }

  /** After {@link #restartCommands}'s activity: setting it then reports no change to them. */
  @Override
  public List<String> registrationLines() {
    List<String> commands = new ArrayList<>();
    for (Updates request : updates.values()) {
      RestartState.registration(commands, gms, ActivityCommand.class, request.intent, p -> {
        p.writeInt(KEPT_UPDATES);
        p.writeLong(request.periodMs);
        p.writeLong(Math.max(0, request.nextAt - SystemClock.uptimeMillis()));
      });
    }
    transitions.forEach((intent, wanted) -> RestartState.registration(commands, gms, ActivityCommand.class, intent, p -> {
      p.writeInt(KEPT_TRANSITIONS);
      p.writeInt(wanted.size());
      for (Parcels.Transition each : wanted) {
        p.writeInt(each.activity());
        p.writeInt(each.type());
      }
    }));
    return commands;
  }

  /** One registration line of {@link #registrationLines}: updates go on when the next one was due. */
  void restore(Parcel in) {
    LocationService.heldBack(gms, "activity", LocationService.mayGetActivity(gms.app()), "ACTIVITY_RECOGNITION");
    if (in.readInt() == KEPT_UPDATES) {
      long period = in.readLong();
      long left = in.readLong() - RestartState.away();
      // The line's time is the last write's, not the last update's: the phase is what stays.
      if (left < 0) left = Math.floorMod(left, period);
      Updates request = add(RestartState.readPendingIntent(in, gms.app()), period);
      schedule(request, left);
      log("updates restored");
    } else {
      List<Parcels.Transition> wanted = new ArrayList<>();
      for (int n = in.readInt(); n > 0; n--) wanted.add(new Parcels.Transition(in.readInt(), in.readInt()));
      transitions.put(RestartState.readPendingIntent(in, gms.app()), wanted);
      log("transitions restored");
    }
  }

  void set(int type, int confidence) {
    current = type;
    this.confidence = confidence;
    log(NAMES[type] + " " + confidence);
    for (Updates request : new ArrayList<>(updates.values())) {
      main.removeCallbacks(request.tick);
      request.tick.run();
    }
    if (type == UNKNOWN || type == TILTING || type == tracked) return;
    List<Integer> left = activities(tracked);
    List<Integer> entered = activities(type);
    tracked = type;
    for (Map.Entry<PendingIntent, List<Parcels.Transition>> each : new ArrayList<>(transitions.entrySet())) {
      List<Parcels.Transition> events = new ArrayList<>();
      for (int activity : left) {
        if (!entered.contains(activity)) add(events, each.getValue(), new Parcels.Transition(activity, EXIT));
      }
      for (int activity : entered) {
        if (!left.contains(activity)) add(events, each.getValue(), new Parcels.Transition(activity, ENTER));
      }
      if (events.isEmpty()) continue;
      long now = SystemClock.elapsedRealtimeNanos();
      byte[] result = Parcels.bytes(p -> Parcels.writeTransitionResult(p, events, now));
      if (!deliver(each.getKey(), TRANSITION_EXTRA, result)) transitions.remove(each.getKey());
    }
  }

  private static void add(List<Parcels.Transition> events, List<Parcels.Transition> wanted, Parcels.Transition event) {
    if (wanted.contains(event)) events.add(event);
  }

  /** The activity and, for walking and running, ON_FOOT, which they are kinds of. */
  private static List<Integer> activities(int type) {
    return type == WALKING || type == RUNNING ? List.of(type, ON_FOOT) : List.of(type);
  }

  private void send(Updates request) {
    List<Integer> probable = activities(current);
    // ActivityRecognitionResult refuses a time of zero.
    long time = Math.max(1, SimClock.currentTimeMillis());
    long elapsed = Math.max(1, SystemClock.elapsedRealtime());
    byte[] result = Parcels.bytes(p -> Parcels.writeActivityResult(p, probable, confidence, time, elapsed));
    if (!deliver(request.intent, RESULT_EXTRA, result)) stop(request.intent);
  }

  /** False when the PendingIntent was cancelled; a held back event is dropped. */
  private boolean deliver(PendingIntent intent, String extra, byte[] result) {
    if (!LocationService.mayGetActivity(gms.app())) return true;
    try {
      intent.send(gms.app(), 0, new Intent().putExtra(extra, result));
      return true;
    } catch (PendingIntent.CanceledException e) {
      log("a cancelled PendingIntent was dropped");
      return false;
    }
  }

  private void stop(PendingIntent intent) {
    Updates request = updates.remove(intent);
    if (request != null) main.removeCallbacks(request.tick);
  }

  private void close() {
    for (Updates request : updates.values()) main.removeCallbacks(request.tick);
    updates.clear();
    transitions.clear();
  }

  private void succeed(IBinder status) {
    if (status != null) Wire.statusCallback(gms, status, Wire.Status.SUCCESS);
  }

  private void log(String what) {
    Registrations.changed(gms);
    gms.log("activity", what);
  }
}
