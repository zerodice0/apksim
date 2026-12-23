package dev.apksim.gms.location;

import android.app.PendingIntent;
import android.location.Location;
import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.util.List;

/**
 * The SafeParcelables of play-services-location 21.x, by field number (docs/internals/play-services.md "Location").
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
   * {@code maxUpdates} Integer.MAX_VALUE when unlimited.
   */
  record Request(long intervalMs, float minDistance, int maxUpdates, long durationMs, long maxAgeMs) {}

  /** LastLocationRequest and CurrentLocationRequest: how old a fix may be, and (current only) how long to wait. */
  record Single(long maxAgeMs, long durationMs) {}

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
   * 2 interval, 3 minimum interval, 6 maximum updates, 7 minimum distance, 10 duration, 11 maximum age of the first
   * fix. A passive request's interval is Long.MAX_VALUE: its updates come at its minimum interval.
   */
  static Request request(Parcel p) {
    long interval = 0;
    long minInterval = 0;
    float minDistance = 0;
    int maxUpdates = Integer.MAX_VALUE;
    long duration = Long.MAX_VALUE;
    long maxAge = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 2 -> interval = SafeParcel.readLong(p, h);
        case 3 -> minInterval = SafeParcel.readLong(p, h);
        case 6 -> maxUpdates = SafeParcel.readInt(p, h);
        case 7 -> minDistance = SafeParcel.readFloat(p, h);
        case 10 -> duration = SafeParcel.readLong(p, h);
        case 11 -> maxAge = SafeParcel.readLong(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Request(interval == Long.MAX_VALUE ? minInterval : interval, minDistance, maxUpdates, duration, maxAge);
  }

  /** LastLocationRequest: 1 maximum age. */
  static Single lastRequest(Parcel p) {
    return single(p, 0);
  }

  /** CurrentLocationRequest: 1 maximum age, 4 duration. */
  static Single currentRequest(Parcel p) {
    return single(p, 4);
  }

  private static Single single(Parcel p, int durationField) {
    long maxAge = Long.MAX_VALUE;
    long duration = Long.MAX_VALUE;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      int id = SafeParcel.id(h);
      if (id == 1) maxAge = SafeParcel.readLong(p, h);
      else if (id == durationField) duration = SafeParcel.readLong(p, h);
      else SafeParcel.skip(p, h);
    }
    return new Single(maxAge, duration);
  }

  /** LocationResult: 1 the list of Locations. */
  static void writeResult(Parcel p, Location location) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeList(p, 1, List.of(location), (out, l) -> l.writeToParcel(out, 0));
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

  /**
   * LocationSettingsResult: 1 Status, 2 LocationSettingsStates (1 to 3 GPS, network and BLE location usable, 4 to 6
   * present).
   */
  static void writeSettingsSatisfied(Parcel p) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeObject(p, 1, Wire.Status.SUCCESS, Wire::writeStatus);
    SafeParcel.writeObject(p, 2, true, (out, usable) -> {
      int states = SafeParcel.beginWrite(out);
      for (int field = 1; field <= 6; field++) SafeParcel.writeBoolean(out, field, usable);
      SafeParcel.endWrite(out, states);
    });
    SafeParcel.endWrite(p, start);
  }

  /** FusedLocationProviderResult, what a flush answers: 1 Status. */
  static void writeFusedResult(Parcel p, Wire.Status status) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeObject(p, 1, status, Wire::writeStatus);
    SafeParcel.endWrite(p, start);
  }
}
