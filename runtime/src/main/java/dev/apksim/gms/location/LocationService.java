package dev.apksim.gms.location;

import android.Manifest;
import android.app.Application;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.Wire;

/**
 * IGoogleLocationManagerService, what FusedLocationProviderClient talks to (docs/internals/play-services.md
 * "Location"). The fixes are the framework's {@code fused} provider's, so `location`, `--location` and routes apply.
 * The settings check is always satisfied. Geofences, activity recognition and mock mode are not simulated: their codes
 * are unknown ones.
 */
public final class LocationService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.location.internal.IGoogleLocationManagerService";
  private static final String CANCEL_TOKEN = "com.google.android.gms.common.internal.ICancelToken";
  /** Offering these makes a 21.x client use 88-92 alone. */
  private static final Feature[] FEATURES = {
    new Feature("location_updates_with_callback", 1),
    new Feature("get_last_location_with_request", 1),
    new Feature("get_current_location", 2),
  };
  private static final int CHECK_SETTINGS = 63;
  private static final int FLUSH = 67;
  private static final int REGISTER = 88;
  private static final int UNREGISTER = 89;
  private static final int LAST_LOCATION = 90;
  private static final int AVAILABILITY = 91;
  private static final int CURRENT_LOCATION = 92;
  private static final int CANCEL = 2;

  private Fixes fixes;

  @Override
  public synchronized IBinder connect(GmsCall call) {
    if (fixes == null) {
      fixes = new Fixes(call.gms());
      call.gms().onClose(fixes::close);
    }
    return new Connection(call, fixes);
  }

  @Override
  public Feature[] features() {
    return FEATURES.clone();
  }

  @Override
  public synchronized void disconnected(GmsCall call) {
    Fixes held = fixes;
    call.gms().onMain(() -> held.drop(call));
  }

  /** As the device's service: a call without either location permission fails with this. */
  private static void requirePermission(Application app) {
    if (app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        && app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException("Client must have ACCESS_COARSE_LOCATION or ACCESS_FINE_LOCATION permission to "
          + "perform any location operations.");
    }
  }

  /**
   * One client's connection. Arguments are read on the client's thread; everything that touches the subscriptions runs
   * on the main looper, in the order asked.
   */
  private static final class Connection extends GmsBinder {
    private final GmsCall owner;
    private final Gms gms;
    private final Fixes fixes;

    Connection(GmsCall owner, Fixes fixes) {
      super(DESCRIPTOR);
      this.owner = owner;
      this.gms = owner.gms();
      this.fixes = fixes;
    }

    @Override
    protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
      switch (code) {
        case LAST_LOCATION -> {
          Parcels.Single request = Parcels.argument(data, Parcels::lastRequest);
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          requirePermission(gms.app());
          gms.onMain(() -> fixes.last(request, receiver));
          reply.writeNoException();
        }
        case CURRENT_LOCATION -> {
          Parcels.Single request = Parcels.argument(data, Parcels::currentRequest);
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          requirePermission(gms.app());
          Fixes.Pending pending = new Fixes.Pending(owner, request, receiver);
          gms.onMain(() -> fixes.current(pending));
          reply.writeNoException();
          reply.writeStrongBinder(cancelToken(pending));
        }
        case REGISTER -> {
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          Parcels.Request request = Parcels.argument(data, Parcels::request);
          IBinder status = data.readStrongBinder();
          requirePermission(gms.app());
          gms.onMain(() -> fixes.register(owner, receiver, request, status));
          reply.writeNoException();
        }
        case UNREGISTER -> {
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          IBinder status = data.readStrongBinder();
          gms.onMain(() -> fixes.unregister(receiver, status));
          reply.writeNoException();
        }
        case AVAILABILITY -> {
          // Nothing in the request before the receiver changes the answer.
          Parcels.argument(data, Parcels::skipObject);
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          requirePermission(gms.app());
          gms.onMain(() -> fixes.availability(receiver));
          reply.writeNoException();
        }
        case CHECK_SETTINGS -> {
          // Whatever the request asks for, the settings have it: no permission needed, no dialog.
          Parcels.argument(data, Parcels::skipObject);
          IBinder callback = data.readStrongBinder();
          gms.onMain(() -> gms.reply(() -> {
            Parcel out = Wire.call("com.google.android.gms.location.internal.ISettingsCallbacks");
            out.writeInt(1);
            Parcels.writeSettingsSatisfied(out);
            Wire.send(callback, 1, out);
          }));
          reply.writeNoException();
        }
        case FLUSH -> {
          IBinder callback = data.readStrongBinder();
          gms.onMain(() -> gms.reply(() -> {
            Parcel out = Wire.call("com.google.android.gms.location.internal.IFusedLocationProviderCallback");
            out.writeInt(1);
            Parcels.writeFusedResult(out, Wire.Status.SUCCESS);
            Wire.send(callback, 1, out);
          }));
          reply.writeNoException();
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private IBinder cancelToken(Fixes.Pending pending) {
      return new GmsBinder(CANCEL_TOKEN) {
        @Override
        protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
          if (code != CANCEL) return false;
          gms.onMain(() -> fixes.cancel(pending));
          if (!oneway) reply.writeNoException();
          return true;
        }
      };
    }
  }
}
