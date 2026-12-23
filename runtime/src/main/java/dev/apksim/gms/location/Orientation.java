package dev.apksim.gms.location;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * FusedOrientationProviderClient: the pose of apksim's sensors (`sensor tilt`, `sensor accel`, `rotate`), read from the
 * rotation vector sensor at the period asked for (100 a second at most). The heading is where the top of a device lying
 * flat, or the back of one held upright, points; north is wherever the sensors have it. A device without a rotation
 * vector sensor gets one orientation: flat, facing north. Everything runs on the main looper.
 */
final class Orientation {
  private static final String LISTENER = "com.google.android.gms.location.IDeviceOrientationListener";
  /** The rotation vector's shortest delay. */
  private static final long MIN_PERIOD_US = 10_000;
  private static final float HEADING_ERROR_DEGREES = 5;
  private static final float[] FLAT_NORTH = {0, 0, 0, 1};

  /** {@code sensor} is null on a device without a rotation vector sensor. */
  private record Registration(GmsCall owner, SensorEventListener sensor) {}

  private final Gms gms;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<IBinder, Registration> registrations = new LinkedHashMap<>();

  private Orientation(Gms gms) {
    this.gms = gms;
    gms.onClose(() -> {
      for (IBinder listener : new ArrayList<>(registrations.keySet())) remove(listener);
    });
  }

  static Orientation of(Gms gms) {
    return gms.state(Orientation.class, () -> new Orientation(gms));
  }

  void register(GmsCall owner, IBinder listener, long periodUs) {
    remove(listener);
    SensorManager manager = gms.app().getSystemService(SensorManager.class);
    Sensor rotation = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
    if (rotation == null) {
      registrations.put(listener, new Registration(owner, null));
      send(listener, FLAT_NORTH, SystemClock.elapsedRealtimeNanos());
      return;
    }
    SensorEventListener sensor = new SensorEventListener() {
      @Override
      public void onSensorChanged(SensorEvent event) {
        float[] v = event.values;
        send(listener, new float[] {v[0], v[1], v[2], v[3]}, event.timestamp);
      }

      @Override
      public void onAccuracyChanged(Sensor changed, int accuracy) {}
    };
    registrations.put(listener, new Registration(owner, sensor));
    int period = (int) Math.max(MIN_PERIOD_US, Math.min(periodUs, Integer.MAX_VALUE));
    manager.registerListener(sensor, rotation, period, main);
    gms.log("location", "orientation updates requested");
  }

  void remove(IBinder listener) {
    Registration registration = registrations.remove(listener);
    if (registration == null) return;
    if (registration.sensor() != null) {
      gms.app().getSystemService(SensorManager.class).unregisterListener(registration.sensor());
    }
    gms.log("location", "orientation updates removed");
  }

  /** The connection of {@code owner} was unbound. */
  void drop(GmsCall owner) {
    for (Map.Entry<IBinder, Registration> each : new ArrayList<>(registrations.entrySet())) {
      if (each.getValue().owner() == owner) remove(each.getKey());
    }
  }

  private void send(IBinder listener, float[] attitude, long elapsedNanos) {
    float heading = heading(attitude);
    gms.reply(() -> {
      Parcel out = Wire.call(LISTENER);
      out.writeInt(1);
      Parcels.writeOrientation(out, attitude, heading, HEADING_ERROR_DEGREES, elapsedNanos);
      Wire.send(listener, 1, out);
    });
  }

  /** Degrees clockwise from north, [0, 360). */
  private static float heading(float[] attitude) {
    // Device to world (x east, y north, z up), by rows: column 1 is the device's top, column 2 its face.
    float[] r = new float[9];
    SensorManager.getRotationMatrixFromVector(r, attitude);
    boolean flat = Math.abs(r[8]) > Math.sqrt(0.5);
    double degrees = flat ? Math.toDegrees(Math.atan2(r[1], r[4])) : Math.toDegrees(Math.atan2(-r[2], -r[5]));
    float heading = (float) (degrees < 0 ? degrees + 360 : degrees);
    return heading >= 360 ? 0 : heading + 0f;
  }
}
