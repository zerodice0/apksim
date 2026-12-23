package dev.apksim.gms;

import android.accounts.Account;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import java.util.ArrayList;
import java.util.List;

/**
 * IGmsServiceBroker, what a bind to a broker service of Play services connects to: getService (code 46) reads the
 * GetServiceRequest, asks the service for its binder and answers on the client's IGmsCallbacks.
 */
final class GmsBroker extends GmsBinder {
  private static final String CALLBACKS = "com.google.android.gms.common.internal.IGmsCallbacks";
  private static final int GET_SERVICE = 46;
  /** IGmsCallbacks: onPostInitComplete, and the same with ConnectionInfo. */
  private static final int COMPLETE = 1;
  private static final int COMPLETE_WITH_INFO = 3;
  /** ConnectionResult.API_UNAVAILABLE. */
  private static final int API_UNAVAILABLE = 16;

  private final Gms gms;
  private final GmsTable.Service row;
  private final List<GmsCall> calls;

  GmsBroker(Gms gms, GmsTable.Service row, List<GmsCall> calls) {
    super("com.google.android.gms.common.internal.IGmsServiceBroker");
    this.gms = gms;
    this.row = row;
    this.calls = calls;
  }

  @Override
  protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
    if (code != GET_SERVICE) return false;
    IBinder callbacks = data.readStrongBinder();
    if (callbacks == null || data.readInt() == 0) throw new IllegalArgumentException("getService without a request");

    int serviceId = 0;
    int version = 0;
    String callingPackage = null;
    String[] scopes = new String[0];
    Bundle extras = null;
    Account account = null;
    Feature[] features = Feature.NONE;
    boolean connectionInfo = false;
    int end = SafeParcel.beginRead(data);
    while (data.dataPosition() < end) {
      int h = SafeParcel.header(data);
      switch (SafeParcel.id(h)) {
        case 2 -> serviceId = SafeParcel.readInt(data, h);
        case 3 -> version = SafeParcel.readInt(data, h);
        case 4 -> callingPackage = SafeParcel.readString(data, h);
        case 6 -> {
          List<String> read = SafeParcel.readList(data, h, GmsBroker::readScope);
          if (read != null) scopes = read.toArray(new String[0]);
        }
        case 7 -> {
          extras = SafeParcel.readBundle(data, h);
          if (extras != null) extras.setClassLoader(gms.app().getClassLoader());
        }
        case 8 -> account = SafeParcel.readParcelable(data, h, Account.CREATOR);
        case 11 -> {
          List<Feature> read = SafeParcel.readList(data, h, Wire::readFeature);
          if (read != null) features = read.toArray(Feature.NONE);
        }
        case 12 -> connectionInfo = SafeParcel.readBoolean(data, h);
        default -> SafeParcel.skip(data, h);
      }
    }

    IBinder binder = null;
    int status = 0;
    Feature[] offered = Feature.NONE;
    if (serviceId != row.serviceId()) {
      status = API_UNAVAILABLE;
      gms.log(row.key(), "service " + serviceId + " asked of " + row.action() + " (serviceId " + row.serviceId() + ")");
    } else {
      GmsCall call = new GmsCall(gms, callingPackage, version, extras, scopes, account, features);
      try {
        GmsService service = gms.instance(row.impl(), GmsService.class);
        binder = service.connect(call);
        offered = service.features();
        synchronized (calls) {
          calls.add(call);
        }
      } catch (GmsFailure e) {
        status = e.code();
        gms.log(row.key(), "refused (" + status + "): " + e.getMessage());
      }
    }
    reply.writeNoException();
    answer(callbacks, status, binder, offered, connectionInfo);
    return true;
  }

  private void answer(IBinder callbacks, int status, IBinder binder, Feature[] features, boolean connectionInfo) {
    gms.reply(() -> {
      Parcel data = Wire.call(CALLBACKS);
      data.writeInt(status);
      data.writeStrongBinder(binder);
      if (connectionInfo) {
        data.writeInt(1);
        int start = SafeParcel.beginWrite(data);
        SafeParcel.writeList(data, 2, List.of(features), Wire::writeFeature);
        SafeParcel.endWrite(data, start);
        Wire.send(callbacks, COMPLETE_WITH_INFO, data);
      } else {
        data.writeInt(0);  // no extras Bundle
        Wire.send(callbacks, COMPLETE, data);
      }
    });
  }

  /** Scope: 1 int version, 2 the scope's URI. */
  private static String readScope(Parcel p) {
    String uri = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 2) uri = SafeParcel.readString(p, h);
      else SafeParcel.skip(p, h);
    }
    return uri;
  }
}
