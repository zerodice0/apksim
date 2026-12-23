package dev.apksim.gms.location;

import android.app.PendingIntent;
import android.location.Location;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.util.List;
import java.util.function.Consumer;

/**
 * The SafeParcelables of play-services-location 21.x, and the update requests of clients up to 20, by field number
 * (docs/internals/play-services.md "Location").
 * The client writes a parameter as writeInt(1) and the object (writeInt(0) for none): {@link #argument}.
 */
final class Parcels {
  private Parcels() {}

  /** LocationReceiver: what a call answers to. {@code replaced}: the listener this registration takes over from. */
  record Receiver(int type, IBinder replaced, IBinder binder, PendingIntent intent) {
    static final int LISTENER = 1;
    static final int CALLBACK = 2;
    static final int PENDING_INTENT = 3;
  }

  /**
   * LocationRequest: {@code intervalMs} is the time between updates; {@code durationMs} is Long.MAX_VALUE and
   * {@code maxUpdates} Integer.MAX_VALUE when unlimited. {@code granularity}: 0 what the permission allows, 1 coarse, 2
   * fine. {@code legacy}: from a client up to 20. {@code emptyAtExpiry}: that client's getCurrentLocation, which waits
   * for a result even when there is no fix.
   */
  record Request(long intervalMs, float minDistance, int maxUpdates, long durationMs, long maxAgeMs, int granularity,
      int priority, boolean legacy, boolean emptyAtExpiry) {}

  /** Priority's values. */
  static final int PRIORITY_HIGH_ACCURACY = 100;
  static final int PRIORITY_BALANCED = 102;
  static final int PRIORITY_LOW_POWER = 104;
  static final int PRIORITY_PASSIVE = 105;

  /** LastLocationRequest and CurrentLocationRequest: how old a fix may be, and (current only) how long to wait. */
  record Single(long maxAgeMs, long durationMs, int granularity, int priority) {}

  /** A client up to 20's request or removal of updates; {@code done} is an IFusedLocationProviderCallback. */
  record Update(boolean remove, Request request, Receiver receiver, IBinder done) {}

  /**
   * A Geofence (ParcelableGeofence): {@code expiresAt} is in elapsed realtime, -1 for never; {@code transitions} and a
   * request's initial trigger are bits of 1 enter, 2 exit, 4 dwell.
   */
  record Fence(String id, long expiresAt, int type, double latitude, double longitude, float radius, int transitions,
      int responsivenessMs, int loiteringMs) {}

  /** GeofencingRequest. */
  record Fencing(List<Fence> fences, int initialTrigger) {}

  /** RemoveGeofencingRequest: by request IDs, or (ids null) by the PendingIntent. */
  record Removal(List<String> ids, PendingIntent intent) {}

  /** An ActivityTransition: a DetectedActivity type, and 0 enter or 1 exit. */
  record Transition(int activity, int type) {}

  /**
   * DeviceOrientationRequestUpdateData: {@code operation} 1 register, 2 remove; {@code done} is an
   * IFusedLocationProviderCallback.
   */
  record OrientationUpdate(int operation, long periodUs, IBinder listener, IBinder done) {}

  static <T> T argument(Parcel p, SafeParcel.Reader<T> reader) {
    return p.readInt() == 0 ? null : reader.read(p);
  }

  /** Moves past an object whose fields do not matter. */
  static Void skipObject(Parcel p) {
    p.setDataPosition(SafeParcel.beginRead(p));
    return null;
  }

  /** 1 type, 2 the listener replaced, 3 the listener, callback or status callback, 4 the PendingIntent, 6 its ID. */
  static Receiver receiver(Parcel p) {
    int type = 0;
    IBinder replaced = null;
    IBinder binder = null;
    PendingIntent intent = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> type = SafeParcel.readInt(p, h);
        case 2 -> replaced = SafeParcel.readBinder(p, h);
        case 3 -> binder = SafeParcel.readBinder(p, h);
        case 4 -> intent = SafeParcel.readParcelable(p, h, PendingIntent.CREATOR);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Receiver(type, replaced, binder, intent);
  }

  /**
   * 1 priority, 2 interval, 3 minimum interval, 6 maximum updates, 7 minimum distance, 10 duration, 11 maximum age of
   * the first fix, 12 granularity. A passive request's interval is Long.MAX_VALUE: its updates come at its minimum interval.
   */
  static Request request(Parcel p) {
    int priority = PRIORITY_BALANCED;
    long interval = 0;
    long minInterval = 0;
    float minDistance = 0;
    int maxUpdates = Integer.MAX_VALUE;
    long duration = Long.MAX_VALUE;
    long maxAge = 0;
    int granularity = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> priority = SafeParcel.readInt(p, h);
        case 2 -> interval = SafeParcel.readLong(p, h);
        case 3 -> minInterval = SafeParcel.readLong(p, h);
        case 6 -> maxUpdates = SafeParcel.readInt(p, h);
        case 7 -> minDistance = SafeParcel.readFloat(p, h);
        case 10 -> duration = SafeParcel.readLong(p, h);
        case 11 -> maxAge = SafeParcel.readLong(p, h);
        case 12 -> granularity = SafeParcel.readInt(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Request(interval == Long.MAX_VALUE ? minInterval : interval, minDistance, maxUpdates, duration, maxAge,
        granularity, priority, false, false);
  }

  /**
   * LocationRequestUpdateData: 1 operation (1 request, 2 remove), 2 LocationRequestInternal, 3 the ILocationListener,
   * 4 the PendingIntent, 5 the ILocationCallback, 6 the IFusedLocationProviderCallback.
   */
  static Update update(Parcel p) {
    int operation = 0;
    Request request = null;
    IBinder listener = null;
    PendingIntent intent = null;
    IBinder callback = null;
    IBinder done = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> operation = SafeParcel.readInt(p, h);
        case 2 -> request = SafeParcel.readObject(p, h, Parcels::requestInternal);
        case 3 -> listener = SafeParcel.readBinder(p, h);
        case 4 -> intent = SafeParcel.readParcelable(p, h, PendingIntent.CREATOR);
        case 5 -> callback = SafeParcel.readBinder(p, h);
        case 6 -> done = SafeParcel.readBinder(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    Receiver receiver = intent != null ? new Receiver(Receiver.PENDING_INTENT, null, null, intent)
        : callback != null ? new Receiver(Receiver.CALLBACK, null, callback, null)
        : new Receiver(Receiver.LISTENER, null, listener, null);
    return new Update(operation == 2, request, receiver, done);
  }

  /** A client up to 20's LocationRequest, as far as it is acted on; {@code expiresAt} is in elapsed realtime. */
  private record OldRequest(int priority, long intervalMs, float minDistance, int maxUpdates, long expiresAt) {}

  /** LocationRequestInternal: 1 LocationRequest, 12 a flag only getCurrentLocation sets, 14 the first fix's maximum age. */
  private static Request requestInternal(Parcel p) {
    OldRequest request = null;
    boolean current = false;
    long maxAge = Long.MAX_VALUE;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> request = SafeParcel.readObject(p, h, Parcels::oldRequest);
        case 12 -> current = SafeParcel.readBoolean(p, h);
        case 14 -> maxAge = SafeParcel.readLong(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    long duration = request.expiresAt() == Long.MAX_VALUE ? Long.MAX_VALUE
        : Math.max(0, request.expiresAt() - SystemClock.elapsedRealtime());
    return new Request(request.intervalMs(), request.minDistance(), request.maxUpdates(), duration, maxAge, 0,
        request.priority(), true, current);
  }

  /** 1 priority, 2 interval, 3 fastest interval, 5 expiration, 6 maximum updates, 7 smallest displacement. */
  private static OldRequest oldRequest(Parcel p) {
    int priority = PRIORITY_BALANCED;
    long interval = 0;
    long fastest = 0;
    float minDistance = 0;
    int maxUpdates = Integer.MAX_VALUE;
    long expiresAt = Long.MAX_VALUE;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> priority = SafeParcel.readInt(p, h);
        case 2 -> interval = SafeParcel.readLong(p, h);
        case 3 -> fastest = SafeParcel.readLong(p, h);
        case 5 -> expiresAt = SafeParcel.readLong(p, h);
        case 6 -> maxUpdates = SafeParcel.readInt(p, h);
        case 7 -> minDistance = SafeParcel.readFloat(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new OldRequest(priority, interval == Long.MAX_VALUE ? fastest : interval, minDistance, maxUpdates,
        expiresAt);
  }

  /** LastLocationRequest: 1 maximum age, 2 granularity. */
  static Single lastRequest(Parcel p) {
    return single(p, 0, 0);
  }

  /** CurrentLocationRequest: 1 maximum age, 2 granularity, 3 priority, 4 duration. */
  static Single currentRequest(Parcel p) {
    return single(p, 3, 4);
  }

  private static Single single(Parcel p, int priorityField, int durationField) {
    long maxAge = Long.MAX_VALUE;
    long duration = Long.MAX_VALUE;
    int granularity = 0;
    int priority = PRIORITY_BALANCED;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      int id = SafeParcel.id(h);
      if (id == 1) maxAge = SafeParcel.readLong(p, h);
      else if (id == 2) granularity = SafeParcel.readInt(p, h);
      else if (id == priorityField) priority = SafeParcel.readInt(p, h);
      else if (id == durationField) duration = SafeParcel.readLong(p, h);
      else SafeParcel.skip(p, h);
    }
    return new Single(maxAge, duration, granularity, priority);
  }

  /**
   * LocationSettingsRequest: 1 the LocationRequests. Whether one of them asks for more than passive fixes, which takes
   * Google Location Accuracy.
   */
  static boolean settingsNeedAccuracy(Parcel p) {
    boolean need = false;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 1) {
        for (Request request : SafeParcel.readList(p, h, Parcels::request)) need |= request.priority() != PRIORITY_PASSIVE;
      } else {
        SafeParcel.skip(p, h);
      }
    }
    return need;
  }

  /** GeofencingRequest: 1 the list of geofences, 2 the initial trigger. */
  static Fencing fencing(Parcel p) {
    List<Fence> fences = List.of();
    int initialTrigger = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> fences = SafeParcel.readList(p, h, Parcels::fence);
        case 2 -> initialTrigger = SafeParcel.readInt(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Fencing(fences, initialTrigger);
  }

  /**
   * ParcelableGeofence: 1 request ID, 2 expiration, 3 region type, 4 latitude, 5 longitude, 6 radius, 7 transitions,
   * 8 responsiveness, 9 loitering delay.
   */
  private static Fence fence(Parcel p) {
    String id = null;
    long expiresAt = -1;
    int type = 0;
    double latitude = 0;
    double longitude = 0;
    float radius = 0;
    int transitions = 0;
    int responsiveness = 0;
    int loitering = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> id = SafeParcel.readString(p, h);
        case 2 -> expiresAt = SafeParcel.readLong(p, h);
        case 3 -> type = SafeParcel.readInt(p, h);  // a short, written as an int
        case 4 -> latitude = SafeParcel.readDouble(p, h);
        case 5 -> longitude = SafeParcel.readDouble(p, h);
        case 6 -> radius = SafeParcel.readFloat(p, h);
        case 7 -> transitions = SafeParcel.readInt(p, h);
        case 8 -> responsiveness = SafeParcel.readInt(p, h);
        case 9 -> loitering = SafeParcel.readInt(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Fence(id, expiresAt, type, latitude, longitude, radius, transitions, responsiveness, loitering);
  }

  /** As {@link #fence} reads it: what GeofencingEvent's triggering geofences are made of. */
  static void writeFence(Parcel p, Fence fence) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeString(p, 1, fence.id());
    SafeParcel.writeLong(p, 2, fence.expiresAt());
    SafeParcel.writeInt(p, 3, fence.type());
    SafeParcel.writeDouble(p, 4, fence.latitude());
    SafeParcel.writeDouble(p, 5, fence.longitude());
    SafeParcel.writeFloat(p, 6, fence.radius());
    SafeParcel.writeInt(p, 7, fence.transitions());
    SafeParcel.writeInt(p, 8, fence.responsivenessMs());
    SafeParcel.writeInt(p, 9, fence.loiteringMs());
    SafeParcel.endWrite(p, start);
  }

  /** RemoveGeofencingRequest: 1 request IDs (an empty list in a removal by PendingIntent), 2 the PendingIntent. */
  static Removal removal(Parcel p) {
    List<String> ids = null;
    PendingIntent intent = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> ids = SafeParcel.readStringList(p, h);
        case 2 -> intent = SafeParcel.readParcelable(p, h, PendingIntent.CREATOR);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Removal(ids == null || ids.isEmpty() ? null : ids, intent);
  }

  /** ActivityRecognitionRequest: 1 the detection interval. */
  static Long activityInterval(Parcel p) {
    long interval = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 1) interval = SafeParcel.readLong(p, h);
      else SafeParcel.skip(p, h);
    }
    return interval;
  }

  /** ActivityTransitionRequest: 1 the list of ActivityTransitions (1 activity type, 2 transition type). */
  static List<Transition> transitions(Parcel p) {
    List<Transition> transitions = List.of();
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 1) transitions = SafeParcel.readList(p, h, Parcels::transition);
      else SafeParcel.skip(p, h);
    }
    return transitions;
  }

  private static Transition transition(Parcel p) {
    int activity = 0;
    int type = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> activity = SafeParcel.readInt(p, h);
        case 2 -> type = SafeParcel.readInt(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Transition(activity, type);
  }

  /** SleepSegmentRequest: 2 the requested data (0 segments and classifications, 1 segments, 2 classifications). */
  static Integer sleepData(Parcel p) {
    int data = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 2) data = SafeParcel.readInt(p, h);
      else SafeParcel.skip(p, h);
    }
    return data;
  }

  /**
   * DeviceOrientationRequestUpdateData: 1 operation, 2 the request's wrapper, 3 the IDeviceOrientationListener, 4 the
   * IFusedLocationProviderCallback.
   */
  static OrientationUpdate orientationUpdate(Parcel p) {
    int operation = 0;
    Long periodUs = null;
    IBinder listener = null;
    IBinder done = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> operation = SafeParcel.readInt(p, h);
        case 2 -> periodUs = SafeParcel.readObject(p, h, Parcels::orientationWrapper);
        case 3 -> listener = SafeParcel.readBinder(p, h);
        case 4 -> done = SafeParcel.readBinder(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new OrientationUpdate(operation, periodUs == null ? 0 : periodUs, listener, done);
  }

  /** The request's wrapper: 1 DeviceOrientationRequest, whose field 2 is the sampling period in microseconds. */
  private static Long orientationWrapper(Parcel p) {
    Long periodUs = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 1) periodUs = SafeParcel.readObject(p, h, Parcels::orientationRequest);
      else SafeParcel.skip(p, h);
    }
    return periodUs;
  }

  private static Long orientationRequest(Parcel p) {
    long periodUs = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 2) periodUs = SafeParcel.readLong(p, h);
      else SafeParcel.skip(p, h);
    }
    return periodUs;
  }

  /**
   * DeviceOrientation: 1 attitude quaternion (x, y, z, w), 4 heading, 5 heading error, 6 elapsed realtime in ns, 7 a
   * mask of the optional values present (0: neither), 8 one of them, 9 the conservative heading error.
   */
  static void writeOrientation(Parcel p, float[] attitude, float heading, float headingError, long elapsedNanos) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeFloats(p, 1, attitude);
    SafeParcel.writeFloat(p, 4, heading);
    SafeParcel.writeFloat(p, 5, headingError);
    SafeParcel.writeLong(p, 6, elapsedNanos);
    SafeParcel.writeInt(p, 7, 0);  // a byte, written as an int
    SafeParcel.writeFloat(p, 8, 0);
    SafeParcel.writeFloat(p, 9, 180);
    SafeParcel.endWrite(p, start);
  }

  /** SleepSegmentEvent: 1 start and 2 end in ms, 3 status, 4 and 5 unnamed ints. */
  static void writeSleepSegment(Parcel p, long startMillis, long endMillis, int status) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeLong(p, 1, startMillis);
    SafeParcel.writeLong(p, 2, endMillis);
    SafeParcel.writeInt(p, 3, status);
    SafeParcel.writeInt(p, 4, 0);
    SafeParcel.writeInt(p, 5, 0);
    SafeParcel.endWrite(p, start);
  }

  /**
   * SleepClassifyEvent: 1 time in seconds, 2 confidence, 3 motion, 4 light, 5 to 7 unnamed ints, 8 a boolean, 9 an int.
   */
  static void writeSleepClassify(Parcel p, int seconds, int confidence, int motion, int light) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeInt(p, 1, seconds);
    SafeParcel.writeInt(p, 2, confidence);
    SafeParcel.writeInt(p, 3, motion);
    SafeParcel.writeInt(p, 4, light);
    for (int field = 5; field <= 7; field++) SafeParcel.writeInt(p, field, 0);
    SafeParcel.writeBoolean(p, 8, false);
    SafeParcel.writeInt(p, 9, 0);
    SafeParcel.endWrite(p, start);
  }

  /**
   * ActivityRecognitionResult: 1 the DetectedActivities (1 type, 2 confidence), most probable first, 2 time, 3 elapsed
   * realtime in ms, 4 an unused int.
   */
  static void writeActivityResult(Parcel p, List<Integer> activities, int confidence, long time, long elapsedMs) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeList(p, 1, activities, (out, activity) -> {
      int detected = SafeParcel.beginWrite(out);
      SafeParcel.writeInt(out, 1, activity);
      SafeParcel.writeInt(out, 2, confidence);
      SafeParcel.endWrite(out, detected);
    });
    SafeParcel.writeLong(p, 2, time);
    SafeParcel.writeLong(p, 3, elapsedMs);
    SafeParcel.writeInt(p, 4, 0);
    SafeParcel.endWrite(p, start);
  }

  /** ActivityTransitionResult: 1 the ActivityTransitionEvents (1 activity type, 2 transition type, 3 elapsed nanos). */
  static void writeTransitionResult(Parcel p, List<Transition> events, long elapsedNanos) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeList(p, 1, events, (out, event) -> {
      int written = SafeParcel.beginWrite(out);
      SafeParcel.writeInt(out, 1, event.activity());
      SafeParcel.writeInt(out, 2, event.type());
      SafeParcel.writeLong(out, 3, elapsedNanos);
      SafeParcel.endWrite(out, written);
    });
    SafeParcel.endWrite(p, start);
  }

  /** The marshalled object, as a PendingIntent's extra carries it: the client unmarshals it with its own CREATOR. */
  static byte[] bytes(Consumer<Parcel> writer) {
    Parcel parcel = Parcel.obtain();
    writer.accept(parcel);
    byte[] bytes = parcel.marshall();
    parcel.recycle();
    return bytes;
  }

  /** LocationResult: 1 the list of Locations, empty with a null {@code location}. */
  static void writeResult(Parcel p, Location location) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeList(p, 1, location == null ? List.of() : List.of(location), (out, l) -> l.writeToParcel(out, 0));
    SafeParcel.endWrite(p, start);
  }

  /** LocationAvailability: 1, 2 the deprecated cell and Wi-Fi states, 3 time, 4 status (below 1000: available). */
  static void writeAvailability(Parcel p, boolean available) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeInt(p, 1, 1);
    SafeParcel.writeInt(p, 2, 1);
    SafeParcel.writeLong(p, 3, 0);
    SafeParcel.writeInt(p, 4, available ? 0 : 1000);
    SafeParcel.writeBoolean(p, 6, available);
    SafeParcel.endWrite(p, start);
  }

  /** LocationSettingsResult: 1 Status, 2 LocationSettingsStates. */
  static void writeSettingsResult(Parcel p, Wire.Status status, boolean on, boolean network) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeObject(p, 1, status, Wire::writeStatus);
    SafeParcel.writeObject(p, 2, network, (out, usable) -> writeSettingsStates(out, on, usable));
    SafeParcel.endWrite(p, start);
  }

  /**
   * LocationSettingsStates: 1 to 3 GPS, network and BLE location usable (GPS and BLE with location on, network with
   * accuracy too), 4 to 6 present.
   */
  static void writeSettingsStates(Parcel p, boolean on, boolean network) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeBoolean(p, 1, on);
    SafeParcel.writeBoolean(p, 2, network);
    SafeParcel.writeBoolean(p, 3, on);
    for (int field = 4; field <= 6; field++) SafeParcel.writeBoolean(p, field, true);
    SafeParcel.endWrite(p, start);
  }

  /** FusedLocationProviderResult, what a flush answers: 1 Status. */
  static void writeFusedResult(Parcel p, Wire.Status status) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeObject(p, 1, status, Wire::writeStatus);
    SafeParcel.endWrite(p, start);
  }
}
