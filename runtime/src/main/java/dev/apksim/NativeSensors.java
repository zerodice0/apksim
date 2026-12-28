package dev.apksim;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.os.Handler;
import android.os.HandlerThread;
import java.util.HashMap;
import java.util.Map;

/**
 * The Java side of the NDK's sensors for loaded ELF code (native/sensors.c). The sensors are {@link Sensors}', and a
 * native event queue is one SensorEventListener on them, so it sees the same values, rates, permissions and `sensor`
 * commands as the app's Java code; its events are written to the queue's socket from a thread of their own. An event's
 * timestamp is the one Java's SensorEvent has (SystemClock.elapsedRealtimeNanos, the simulated clock), so native code
 * that reads CLOCK_BOOTTIME sees another origin. Only called from native code.
 */
final class NativeSensors {
  private NativeSensors() {}

  private static final int EPERM = 1, EINVAL = 22;
  /** ASensorEventQueue_enableSensor names no rate: SENSOR_DELAY_NORMAL's. */
  private static final int DEFAULT_PERIOD_US = 200_000;

  private static HandlerThread thread;

  private static final class Queue implements SensorEventListener {
    final int fd;
    final Handler handler;
    /** Sensor handle to the period asked for, in us. Guarded by this, as is closed. */
    final Map<Integer, Integer> periods = new HashMap<>();
    final Map<Integer, Sensor> enabled = new HashMap<>();
    boolean closed;

    Queue(int fd, Handler handler) {
      this.fd = fd;
      this.handler = handler;
    }

    @Override
    public synchronized void onSensorChanged(SensorEvent e) {
      // Under the lock close() takes: the descriptor is this queue's until that returns.
      if (!closed) send(fd, e.sensor.getHandle(), e.sensor.getType(), e.timestamp, e.values);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
  }

  private static Application app() {
    return org.robolectric.RuntimeEnvironment.getApplication();
  }

  /** A row per sensor: handle, type, min delay, reporting mode, wake-up, resolution, name, vendor, string type. */
  static String list() {
    StringBuilder b = new StringBuilder();
    for (Sensor s : Sensors.list()) {
      b.append(s.getHandle()).append('\t').append(s.getType()).append('\t').append(s.getMinDelay()).append('\t')
          .append(s.getReportingMode()).append('\t').append(s.isWakeUpSensor() ? 1 : 0).append('\t').append(s.getResolution())
          .append('\t').append(s.getName()).append('\t').append(s.getVendor()).append('\t').append(s.getStringType()).append('\n');
    }
    return b.toString();
  }

  static synchronized Object open(int fd) {
    if (thread == null || !thread.isAlive()) {
      thread = new HandlerThread("apksim-sensors");
      thread.start();
    }
    return new Queue(fd, new Handler(thread.getLooper()));
  }

  /** periodUs -1: the rate set before, or the default. */
  static int enable(Object queue, int handle, int periodUs) {
    Queue q = (Queue) queue;
    Sensor sensor = null;
    for (Sensor s : Sensors.list()) if (s.getHandle() == handle) sensor = s;
    if (sensor == null) return -EINVAL;
    synchronized (q) {
      int us = periodUs >= 0 ? periodUs : q.periods.getOrDefault(handle, DEFAULT_PERIOD_US);
      // More than 200 Hz needs HIGH_SAMPLING_RATE_SENSORS on an app targeting 31+: the sensor service caps the rate, and
      // tells a debuggable app.
      Application app = app();
      ApplicationInfo info = app.getApplicationInfo();
      if (us < 5000 && info.targetSdkVersion >= 31
          && app.checkSelfPermission("android.permission.HIGH_SAMPLING_RATE_SENSORS") != PackageManager.PERMISSION_GRANTED) {
        if ((info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) return -EPERM;
        us = 5000;
      }
      Integer before = q.periods.put(handle, us);
      // Asked of Sensors, not of this queue: a test run's reset drops every registration.
      if (Sensors.registered(q, sensor)) {
        if (before != null && before == us) return 0;
        Sensors.unregister(q, sensor);
      }
      // Register's 0 to 3 are SensorManager's delay names, not microseconds.
      if (!Sensors.register(q, sensor, us <= 3 ? 0 : us, q.handler)) return -EINVAL;
      q.enabled.put(handle, sensor);
      return 0;
    }
  }

  static int rate(Object queue, int handle, int periodUs) {
    Queue q = (Queue) queue;
    synchronized (q) {
      if (q.enabled.containsKey(handle)) return enable(q, handle, periodUs);
      q.periods.put(handle, periodUs);
      return 0;
    }
  }

  static int disable(Object queue, int handle) {
    Queue q = (Queue) queue;
    synchronized (q) {
      Sensor was = q.enabled.remove(handle);
      if (was != null) Sensors.unregister(q, was);
      return 0;
    }
  }

  static void close(Object queue) {
    Queue q = (Queue) queue;
    synchronized (q) {
      q.closed = true;
      q.enabled.clear();
      Sensors.unregister(q, null);
    }
  }

  private static native void send(int fd, int handle, int type, long timestamp, float[] values);
}
