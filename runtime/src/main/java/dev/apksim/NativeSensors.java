package dev.apksim;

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
  /** Sensor handles are below this (sensors.c SENSORS). */
  private static final int HANDLES = 64;

  private static HandlerThread thread;

  private static final class Queue implements SensorEventListener {
    final int fd;
    final Handler handler;
    /** The enabled sensors by handle. Guarded by this, as are closed and sent. */
    final Map<Integer, Sensor> enabled = new HashMap<>();
    /** Each sensor's last timestamp: one disabled and enabled again in the same millisecond must not repeat it. */
    final long[] sent = new long[HANDLES];
    boolean closed;

    Queue(int fd, Handler handler) {
      this.fd = fd;
      this.handler = handler;
    }

    @Override
    public synchronized void onSensorChanged(SensorEvent e) {
      // Under the lock close() takes: the descriptor is this queue's until that returns.
      if (closed) return;
      int handle = e.sensor.getHandle();
      sent[handle] = Math.max(e.timestamp, sent[handle] + 1);
      send(fd, handle, e.sensor.getType(), sent[handle], e.values);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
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

  private static Sensor sensor(int handle) {
    for (Sensor s : Sensors.list()) if (s.getHandle() == handle) return s;
    return null;
  }

  /** enableSensor and registerSensor: a sensor already enabled takes the new period and stays registered. */
  static int enable(Object queue, int handle, int periodUs) {
    Queue q = (Queue) queue;
    Sensor sensor = sensor(handle);
    if (sensor == null) return -EINVAL;
    long us = Sensors.cappedUs(sensor.getType(), periodUs);
    if (us < 0) return -EPERM;
    synchronized (q) {
      // Asked of Sensors first, not of this queue: a test run's reset drops every registration.
      if (Sensors.setRate(q, sensor, us)) return 0;
      if (!Sensors.registerUs(q, sensor, us, q.handler)) return -EINVAL;
      q.enabled.put(handle, sensor);
      return 0;
    }
  }

  /** setEventRate: on a sensor not enabled there is nothing to change. */
  static int rate(Object queue, int handle, int periodUs) {
    Queue q = (Queue) queue;
    Sensor sensor = sensor(handle);
    if (sensor == null) return -EINVAL;
    long us = Sensors.cappedUs(sensor.getType(), periodUs);
    if (us < 0) return -EPERM;
    synchronized (q) {
      Sensor on = q.enabled.get(handle);
      if (on != null) Sensors.setRate(q, on, us);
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
