package dev.apksim;

import org.robolectric.shadows.ShadowSystemClock;

/**
 * The delay a Flutter app hands its engine with each vsync, put on the clock the frame time is on. Flutter's
 * VsyncWaiter computes {@code delay = System.nanoTime() - frameTimeNanos} in a Choreographer frame callback, and the
 * engine takes {@code frame_time = Now() - delay}. On a device all three are the same clock. Here the Choreographer
 * runs on Host's simulated clock, which framework code reads as {@code System.nanoTime()} (Robolectric's
 * {@link ShadowSystemClock}), while app code reads the JVM's, the Mac's uptime clock, which is days ahead of it: every
 * frame looked days old to the engine, and its frame timings and jank counts said so. The translator sends the delay
 * argument of FlutterJNI's native {@code nativeOnVsync} (the one name JNI keeps in a minified build) through
 * {@link #delay}, which takes the difference between the two clocks out of it again, leaving what a device reports: how
 * long after the vsync the callback ran. Nothing else changes: no clock moves, and no other frame time an app sees.
 */
public final class VsyncClock {
  private VsyncClock() {}

  /** [delay] as the app computed it (the Mac's uptime clock minus a frame time of the simulated clock), now on the simulated clock. */
  public static long delay(long delay) {
    long skew = System.nanoTime() - ShadowSystemClock.nanoTime();
    long d = delay - skew;
    // The vsync's own time can be later than the callback's read of the clock by the time between the two reads.
    return d < 0 ? 0 : d;
  }
}
