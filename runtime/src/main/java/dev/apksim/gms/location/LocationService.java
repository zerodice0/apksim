package dev.apksim.gms.location;

import android.Manifest;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import dev.apksim.GmsGate;
import dev.apksim.LocationSim;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.RestartState;
import dev.apksim.gms.Wire;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * IGoogleLocationManagerService, what FusedLocationProviderClient, FusedOrientationProviderClient, SettingsClient,
 * GeofencingClient and ActivityRecognitionClient talk to (docs/internals/play-services.md "Location"). The fixes are
 * the framework's {@code fused} provider's, so `location`, `--location` and routes apply, unless the app turned mock
 * mode on. With the device's location setting or Google Location Accuracy off the settings check offers the dialog that
 * turns it on. Clients before 21.1 send their own codes for some or all of these: which, depends on the version.
 */
public final class LocationService implements GmsService, RestartState.Restorer {
  private static final String DESCRIPTOR = "com.google.android.gms.location.internal.IGoogleLocationManagerService";
  private static final String CANCEL_TOKEN = "com.google.android.gms.common.internal.ICancelToken";
  /** Offering these makes a client of 21.1 or later use the codes with callbacks alone. */
  private static final Feature[] FEATURES = {
    new Feature("location_updates_with_callback", 1),
    new Feature("get_last_location_with_request", 1),
    new Feature("get_current_location", 2),
    new Feature("geofences_with_callback", 1),
    new Feature("set_mock_mode_with_callback", 1),
    new Feature("set_mock_location_with_callback", 1),
    new Feature("name_sleep_segment_request", 1),
    new Feature("google_location_accuracy_enabled", 1),
  };
  // Clients before 21.1. 5 is also the deprecated ActivityRecognitionApi's requestActivityUpdates in 21.
  private static final int OLD_REMOVE_GEOFENCES_BY_INTENT = 2;
  private static final int OLD_REMOVE_GEOFENCES_BY_ID = 3;
  private static final int OLD_ACTIVITY_UPDATES = 5;
  private static final int OLD_LAST_LOCATION = 7;
  private static final int OLD_MOCK_MODE = 12;
  private static final int OLD_MOCK_LOCATION = 13;
  private static final int OLD_AVAILABILITY = 34;
  private static final int OLD_ADD_GEOFENCES = 57;
  private static final int OLD_UPDATES = 59;
  private static final int OLD_REMOVE_GEOFENCES = 74;
  /** IGeofencerCallbacks' methods. */
  private static final int ADDED = 1;
  private static final int REMOVED_BY_ID = 2;
  private static final int REMOVED_BY_INTENT = 3;
  private static final int REMOVE_ACTIVITY_UPDATES = 6;
  private static final int CHECK_SETTINGS = 63;
  private static final int FLUSH = 67;
  private static final int REGISTER = 88;
  private static final int UNREGISTER = 89;
  private static final int LAST_LOCATION = 90;
  private static final int AVAILABILITY = 91;
  private static final int CURRENT_LOCATION = 92;
  // As 90 and 92 with the callback itself for a LocationReceiver: what the two reads' features make 20.0 and 21.0 send.
  private static final int CALLBACK_LAST_LOCATION = 82;
  private static final int CALLBACK_CURRENT_LOCATION = 87;
  private static final int ACTIVITY_UPDATES = 70;
  private static final int ACTIVITY_TRANSITIONS = 72;
  private static final int REMOVE_ACTIVITY_TRANSITIONS = 73;
  private static final int SET_MOCK_MODE = 84;
  private static final int SET_MOCK_LOCATION = 85;
  private static final int ADD_GEOFENCES = 97;
  private static final int REMOVE_GEOFENCES = 98;
  private static final int REMOVE_SLEEP_UPDATES = 69;
  private static final int ORIENTATION = 75;
  private static final int SLEEP_UPDATES = 79;
  private static final int ACCURACY_ENABLED = 95;
  /** LocationSettingsStatusCodes.RESOLUTION_REQUIRED. */
  private static final int RESOLUTION_REQUIRED = 6;
  private static final int CANCEL = 2;
  /** GeofenceStatusCodes. */
  private static final int GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION = 1004;

  @Override
  public IBinder connect(GmsCall call) {
    return new Connection(call, Fixes.of(call.gms()));
  }

  /** A registration or mock mode Fixes held, from a restart or a checkpoint. */
  @Override
  public void restore(Gms gms, Parcel in) {
    Fixes.of(gms).restore(in);
  }

  @Override
  public Feature[] features() {
    return FEATURES.clone();
  }

  @Override
  public void disconnected(GmsCall call) {
    Fixes held = Fixes.of(call.gms());
    call.gms().onMain(() -> {
      held.drop(call);
      Orientation.of(call.gms()).drop(call);
    });
  }

  // The messages are the ones two devices gave; a flush and the mock calls name the permissions the other way round.

  /** As the device's service: a call without either location permission fails with this. */
  private static void requirePermission(Application app) {
    requireEither(app, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION);
  }

  private static void requirePermissionCoarseFirst(Application app) {
    requireEither(app, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION);
  }

  /**
   * What setMockMode(true) and setMockLocation need: the permission, and with `gms location mock-app none` the app
   * selected as the developer options' mock location app.
   */
  private static void requireMocking(Gms gms) {
    requirePermissionCoarseFirst(gms.app());
    if (LocationCommand.mockRefused(gms)) {
      throw new SecurityException("Caller must be selected as the mock location app in developer settings.");
    }
  }

  private static void requireEither(Application app, String first, String second) {
    if (app.checkSelfPermission(first) != PackageManager.PERMISSION_GRANTED
        && app.checkSelfPermission(second) != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException(
          "uid " + Process.myUid() + " does not have any of [" + first + ", " + second + "].");
    }
  }

  /** A request for fine fixes needs the fine location; any other gets coarse ones without it (Fixes). */
  private static void requirePermission(Application app, int granularity) {
    requirePermission(app);
    if (granularity == Fixes.GRANULARITY_FINE
        && app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException("GRANULARITY_FINE needs the ACCESS_FINE_LOCATION permission.");
    }
  }

  /** As on a device, geofencing needs the fine location; in the background too from Android 10, see addGeofences. */
  private static void requireFineLocation(Application app) {
    if (app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException(
          "uid " + Process.myUid() + " does not have " + Manifest.permission.ACCESS_FINE_LOCATION + ".");
    }
  }

  private static void requireActivityRecognition(Application app) {
    if (mayGetActivity(app)) return;
    throw new SecurityException("Activity detection usage requires the ACTIVITY_RECOGNITION permission");
  }

  // What the request for each kind of event needed. A registration outlives the grant (kept for the next launch, or the
  // permission revoked): its events go only while the app holds it.

  static boolean mayGetUpdates(Application app) {
    return holds(app, Manifest.permission.ACCESS_FINE_LOCATION)
        || holds(app, Manifest.permission.ACCESS_COARSE_LOCATION);
  }

  static boolean mayGetGeofences(Application app) {
    return holds(app, Manifest.permission.ACCESS_FINE_LOCATION)
        && (app.getApplicationInfo().targetSdkVersion < 29
            || holds(app, Manifest.permission.ACCESS_BACKGROUND_LOCATION));
  }

  /** Apps for Android 9 and older declare the Play services permission instead, granted at install. */
  static boolean mayGetActivity(Application app) {
    return holds(app, Manifest.permission.ACTIVITY_RECOGNITION)
        || app.getApplicationInfo().targetSdkVersion < 29
            && holds(app, "com.google.android.gms.permission.ACTIVITY_RECOGNITION");
  }

  private static boolean holds(Application app, String permission) {
    return app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  /** As a registration is restored: says so when the app cannot have its events yet. */
  static void heldBack(Gms gms, String module, boolean may, String permission) {
    if (!may) gms.log(module, "its events are held back until the app has " + permission);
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
        case LAST_LOCATION, CALLBACK_LAST_LOCATION -> {
          Parcels.Single request = Parcels.argument(data, Parcels::lastRequest);
          IBinder callback = statusCallback(data, code == LAST_LOCATION);
          requirePermission(gms.app(), request.granularity());
          // Not posted: the GoogleApiClient form of getLastLocation() blocks its thread, the main one too, for this.
          fixes.last(request, callback);
          reply.writeNoException();
        }
        case CURRENT_LOCATION, CALLBACK_CURRENT_LOCATION -> {
          Parcels.Single request = Parcels.argument(data, Parcels::currentRequest);
          IBinder callback = statusCallback(data, code == CURRENT_LOCATION);
          requirePermission(gms.app(), request.granularity());
          Fixes.Pending pending = new Fixes.Pending(owner, request, callback);
          gms.onMain(() -> fixes.current(pending));
          reply.writeNoException();
          reply.writeStrongBinder(cancelToken(pending));
        }
        case REGISTER -> {
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          Parcels.Request request = Parcels.argument(data, Parcels::request);
          IBinder status = data.readStrongBinder();
          requirePermission(gms.app(), request.granularity());
          gms.onMain(() -> fixes.register(owner, receiver, request, success(status)));
          reply.writeNoException();
        }
        case UNREGISTER -> {
          Parcels.Receiver receiver = Parcels.argument(data, Parcels::receiver);
          IBinder status = data.readStrongBinder();
          gms.onMain(() -> fixes.unregister(receiver, success(status)));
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
          // Met with location on, and accuracy too unless every request is passive. No permission needed.
          boolean needsAccuracy = Parcels.argument(data, Parcels::settingsNeedAccuracy);
          IBinder callback = data.readStrongBinder();
          gms.onMain(() -> checkSettings(needsAccuracy, callback));
          reply.writeNoException();
        }
        case ACCURACY_ENABLED -> {
          IBinder callback = data.readStrongBinder();
          gms.onMain(() -> {
            boolean enabled = locationEnabled() && accuracyEnabled();
            gms.reply(() -> {
              Parcel out = Wire.call("com.google.android.gms.location.internal.IBooleanStatusCallback");
              out.writeInt(1);
              Wire.writeStatus(out, Wire.Status.SUCCESS);
              out.writeInt(enabled ? 1 : 0);
              Wire.send(callback, 1, out);
            });
          });
          reply.writeNoException();
        }
        case ORIENTATION -> {
          // No permission: the orientation says nothing about where the device is.
          Parcels.OrientationUpdate update = Parcels.argument(data, Parcels::orientationUpdate);
          gms.onMain(() -> {
            if (update.operation() == 1) {
              Orientation.of(gms).register(owner, update.listener(), update.periodUs());
            } else {
              Orientation.of(gms).remove(update.listener());
            }
            fusedSuccess(update.done()).run();
          });
          reply.writeNoException();
        }
        case SLEEP_UPDATES -> {
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          Integer wanted = Parcels.argument(data, Parcels::sleepData);
          IBinder status = data.readStrongBinder();
          requireActivityRecognition(gms.app());
          gms.onMain(() -> Sleep.of(gms).request(intent, wanted, status));
          reply.writeNoException();
        }
        case REMOVE_SLEEP_UPDATES -> {
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          IBinder status = data.readStrongBinder();
          gms.onMain(() -> Sleep.of(gms).remove(intent, status));
          reply.writeNoException();
        }
        case FLUSH -> {
          IBinder callback = data.readStrongBinder();
          requirePermissionCoarseFirst(gms.app());
          gms.onMain(fusedSuccess(callback));
          reply.writeNoException();
        }
        case ADD_GEOFENCES -> {
          Parcels.Fencing request = Parcels.argument(data, Parcels::fencing);
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          IBinder status = data.readStrongBinder();
          addGeofences(request, intent, added -> Wire.statusCallback(gms, status,
              added == 0 ? Wire.Status.SUCCESS : new Wire.Status(added, null, null)));
          reply.writeNoException();
        }
        case REMOVE_GEOFENCES -> {
          Parcels.Removal removal = Parcels.argument(data, Parcels::removal);
          IBinder status = data.readStrongBinder();
          gms.onMain(() -> fixes.removeGeofences(removal, success(status)));
          reply.writeNoException();
        }
        case OLD_ADD_GEOFENCES -> {
          Parcels.Fencing request = Parcels.argument(data, Parcels::fencing);
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          IBinder callbacks = data.readStrongBinder();
          String[] ids = request.fences().stream().map(Parcels.Fence::id).toArray(String[]::new);
          addGeofences(request, intent, added -> geofencer(callbacks, ADDED, added, ids));
          reply.writeNoException();
        }
        case OLD_REMOVE_GEOFENCES -> {
          removeGeofences(Parcels.argument(data, Parcels::removal), data.readStrongBinder());
          reply.writeNoException();
        }
        case OLD_REMOVE_GEOFENCES_BY_INTENT -> {
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          removeGeofences(new Parcels.Removal(null, intent), data.readStrongBinder());
          reply.writeNoException();
        }
        case OLD_REMOVE_GEOFENCES_BY_ID -> {
          String[] ids = data.createStringArray();
          removeGeofences(new Parcels.Removal(List.of(ids), null), data.readStrongBinder());
          reply.writeNoException();
        }
        case OLD_UPDATES -> {
          Parcels.Update update = Parcels.argument(data, Parcels::update);
          if (update.remove()) {
            gms.onMain(() -> fixes.unregister(update.receiver(), fusedSuccess(update.done())));
          } else {
            requirePermission(gms.app());
            gms.onMain(() -> fixes.register(owner, update.receiver(), update.request(), fusedSuccess(update.done())));
          }
          reply.writeNoException();
        }
        case OLD_LAST_LOCATION -> {
          requirePermission(gms.app());
          Location last = fixes.lastSeen();  // the client waits for it, maybe on the main thread
          reply.writeNoException();
          if (last == null) {
            reply.writeInt(0);
          } else {
            reply.writeInt(1);
            last.writeToParcel(reply, 0);
          }
        }
        case OLD_AVAILABILITY -> {
          requirePermission(gms.app());
          reply.writeNoException();
          reply.writeInt(1);
          Parcels.writeAvailability(reply, fixes.available());
        }
        case ACTIVITY_UPDATES -> {
          Long interval = Parcels.argument(data, Parcels::activityInterval);
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          IBinder status = data.readStrongBinder();
          requireActivityRecognition(gms.app());
          gms.onMain(() -> Activities.of(gms).request(intent, interval, status));
          reply.writeNoException();
        }
        case OLD_ACTIVITY_UPDATES -> {
          long interval = data.readLong();
          data.readInt();  // triggerUpload
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          requireActivityRecognition(gms.app());
          gms.onMain(() -> Activities.of(gms).request(intent, interval, null));
          reply.writeNoException();
        }
        case REMOVE_ACTIVITY_UPDATES -> {
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          gms.onMain(() -> Activities.of(gms).remove(intent));
          reply.writeNoException();
        }
        case ACTIVITY_TRANSITIONS -> {
          List<Parcels.Transition> wanted = Parcels.argument(data, Parcels::transitions);
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          IBinder status = data.readStrongBinder();
          requireActivityRecognition(gms.app());
          gms.onMain(() -> Activities.of(gms).requestTransitions(intent, wanted, status));
          reply.writeNoException();
        }
        case REMOVE_ACTIVITY_TRANSITIONS -> {
          PendingIntent intent = Parcels.argument(data, PendingIntent.CREATOR::createFromParcel);
          IBinder status = data.readStrongBinder();
          gms.onMain(() -> Activities.of(gms).removeTransitions(intent, status));
          reply.writeNoException();
        }
        case SET_MOCK_MODE -> {
          boolean on = data.readInt() != 0;
          IBinder status = data.readStrongBinder();
          if (on) requireMocking(gms);
          fixes.mockMode(on);
          gms.onMain(success(status));
          reply.writeNoException();
        }
        case SET_MOCK_LOCATION -> {
          Location location = Parcels.argument(data, Location.CREATOR::createFromParcel);
          IBinder status = data.readStrongBinder();
          requireMocking(gms);
          boolean mocked = fixes.mockLocation(location);
          gms.onMain(() -> Wire.statusCallback(gms, status, mocked ? Wire.Status.SUCCESS
              : new Wire.Status(10, "FLP is not in mock mode.", null)));  // CommonStatusCodes.DEVELOPER_ERROR
          reply.writeNoException();
        }
        case OLD_MOCK_MODE -> {
          boolean on = data.readInt() != 0;
          if (on) requireMocking(gms);
          fixes.mockMode(on);
          reply.writeNoException();
        }
        case OLD_MOCK_LOCATION -> {
          Location location = Parcels.argument(data, Location.CREATOR::createFromParcel);
          requireMocking(gms);
          if (!fixes.mockLocation(location)) gms.log("location", "a mock location was ignored: mock mode is not on");
          reply.writeNoException();
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private boolean locationEnabled() {
      return gms.app().getSystemService(LocationManager.class).isLocationEnabled();
    }

    private boolean accuracyEnabled() {
      return LocationSim.accuracy(gms.app().getContentResolver());
    }

    /**
     * Main looper. When the switches do not meet the request, a Status whose resolution is the dialog that turns them on
     * (SettingsDialog).
     */
    private void checkSettings(boolean needsAccuracy, IBinder callback) {
      boolean on = locationEnabled();
      boolean network = on && accuracyEnabled();
      // Request codes apart: the two ask the dialog for different switches.
      Wire.Status status = (needsAccuracy ? network : on) ? Wire.Status.SUCCESS : new Wire.Status(RESOLUTION_REQUIRED,
          null, PendingIntent.getActivity(gms.app(), needsAccuracy ? 1 : 0,
              new Intent("dev.apksim.gms.location.SETTINGS").setPackage(GmsGate.GMS)
                  .putExtra(SettingsDialog.ACCURACY_EXTRA, needsAccuracy),
              PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
      gms.reply(() -> {
        Parcel out = Wire.call("com.google.android.gms.location.internal.ISettingsCallbacks");
        out.writeInt(1);
        Parcels.writeSettingsResult(out, status, on, network);
        Wire.send(callback, 1, out);
      });
    }

    /** The ILocationStatusCallback a read answers: inside a LocationReceiver, or the argument itself. */
    private static IBinder statusCallback(Parcel data, boolean inReceiver) {
      return inReceiver ? Parcels.argument(data, Parcels::receiver).binder() : data.readStrongBinder();
    }

    private void addGeofences(Parcels.Fencing request, PendingIntent intent, IntConsumer result) {
      requireFineLocation(gms.app());
      if (gms.app().getApplicationInfo().targetSdkVersion >= 29
          && gms.app().checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
              != PackageManager.PERMISSION_GRANTED) {
        gms.onMain(() -> result.accept(GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION));
      } else {
        gms.onMain(() -> fixes.addGeofences(request, intent, result));
      }
    }

    private void removeGeofences(Parcels.Removal removal, IBinder callbacks) {
      String[] ids = removal.ids() == null ? null : removal.ids().toArray(new String[0]);
      gms.onMain(() -> fixes.removeGeofences(removal,
          () -> geofencer(callbacks, ids == null ? REMOVED_BY_INTENT : REMOVED_BY_ID, 0, ids)));
    }

    /**
     * IGeofencerCallbacks, how a client before 21.1 hears of an add or a removal: a status code and the IDs. A removal
     * by PendingIntent gets none back: the client reads the status alone, and Robolectric numbers a PendingIntent
     * written here, off the client's threads, without a lock.
     */
    private void geofencer(IBinder callbacks, int method, int status, String[] ids) {
      gms.reply(() -> {
        Parcel out = Wire.call("com.google.android.gms.location.internal.IGeofencerCallbacks");
        out.writeInt(status);
        if (method == REMOVED_BY_INTENT) {
          out.writeInt(0);
        } else {
          out.writeStringArray(ids);
        }
        Wire.send(callbacks, method, out);
      });
    }

    /** Answers an IStatusCallback with success; nothing for a call without one. */
    private Runnable success(IBinder status) {
      return () -> {
        if (status != null) Wire.statusCallback(gms, status, Wire.Status.SUCCESS);
      };
    }

    /** As {@link #success}, for an IFusedLocationProviderCallback. */
    private Runnable fusedSuccess(IBinder callback) {
      return () -> {
        if (callback == null) return;
        gms.reply(() -> {
          Parcel out = Wire.call("com.google.android.gms.location.internal.IFusedLocationProviderCallback");
          out.writeInt(1);
          Parcels.writeFusedResult(out, Wire.Status.SUCCESS);
          Wire.send(callback, 1, out);
        });
      };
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
