package dev.apksim.gms;

import android.app.PendingIntent;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/** The types every API shares, by field number, and calls to a client's callback binder. */
public final class Wire {
  private Wire() {}

  /** com.google.android.gms.common.api.Status; {@code code} is a CommonStatusCodes value, 0 success. */
  public record Status(int code, String message, PendingIntent resolution) {
    public static final Status SUCCESS = new Status(0, null, null);
  }

  /** 1 code, 2 message, 3 resolution, 1000 version. */
  public static void writeStatus(Parcel p, Status s) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeInt(p, 1, s.code());
    SafeParcel.writeString(p, 2, s.message());
    SafeParcel.writeParcelable(p, 3, s.resolution());
    SafeParcel.writeInt(p, 1000, 1);
    SafeParcel.endWrite(p, start);
  }

  /** 1 name, 2 int version (old clients), 3 long version. */
  public static void writeFeature(Parcel p, Feature f) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeString(p, 1, f.name());
    SafeParcel.writeInt(p, 2, (int) f.version());
    SafeParcel.writeLong(p, 3, f.version());
    SafeParcel.endWrite(p, start);
  }

  public static Feature readFeature(Parcel p) {
    String name = null;
    long version = -1;
    int old = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> name = SafeParcel.readString(p, h);
        case 2 -> old = SafeParcel.readInt(p, h);
        case 3 -> version = SafeParcel.readLong(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return new Feature(name, version == -1 ? old : version);
  }

  /** IStatusCallback.onResult(Status). */
  public static void statusCallback(Gms gms, IBinder callback, Status s) {
    gms.reply(() -> {
      Parcel data = call("com.google.android.gms.common.api.internal.IStatusCallback");
      data.writeInt(1);
      writeStatus(data, s);
      send(callback, 1, data);
    });
  }

  /** The Parcel of a call to a client's callback, its interface token written. */
  public static Parcel call(String descriptor) {
    Parcel data = Parcel.obtain();
    data.writeInterfaceToken(descriptor);
    return data;
  }

  /** Makes the call, one-way, and recycles {@code data}. Inside {@link Gms#reply}. */
  public static void send(IBinder callback, int code, Parcel data) {
    // A reply Parcel all the same: a generated Stub writes its "no exception" into the one it is given.
    Parcel reply = Parcel.obtain();
    try {
      callback.transact(code, data, reply, IBinder.FLAG_ONEWAY);
      reply.readException();  // what the callback threw is in the reply (Gms.reply logs it)
    } catch (RemoteException e) {
      // the client is gone
    } finally {
      reply.recycle();
      data.recycle();
    }
  }
}
