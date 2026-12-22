package dev.apksim;

import org.robolectric.shadows.ShadowSystemClock;

/**
 * The delay a Flutter app hands its engine with each vsync, put on the clock the frame time is on. Flutter's
 * VsyncWaiter computes {@code delay = System.nanoTime() - frameTimeNanos} in a Choreographer frame callback, and the
 * engine takes {@code frame_time = Now() - delay}, the time its Dart code sees each frame at. On a device all three are
 * the same clock, and the delay is how long after the vsync the callback ran. Here the Choreographer runs on Host's
 * simulated clock, which framework code reads as {@code System.nanoTime()} (Robolectric's {@link ShadowSystemClock}),
 * while app code reads the JVM's, the Mac's uptime clock, which is days ahead of it: every frame looked days old to the
 * engine, and its frame timings and jank counts said so. The translator sends the delay argument of FlutterJNI's native
 * {@code nativeOnVsync} (the one name JNI keeps in a minified build) through {@link #delay}.
 *
 * <p>In a running instance Host records, each time it moves the simulated clock, how far the app's {@code
 * System.nanoTime()} of the line it moves to is ahead of that line ({@link #clockMoved}). The delay less that offset is
 * how long ago the vsync's line was in real time, as a device's is: the engine's frame time is then a real time on the
 * vsync grid, and Dart's timestamps follow the grid's spacing instead of the loop's or the callback's lateness. In a test
 * run the clock jumps over idle time and has no real-time vsync, so the delay is passed on as it is: frame times there
 * stay a constant offset from the simulated clock, and a Flutter animation ends in simulated time, not in the wall time
 * its length says.
 */
public final class VsyncClock {
  private VsyncClock() {}

  private static final long UNSET = Long.MIN_VALUE;

  // Host's loop writes it, the Choreographer's callback (on the same thread) reads it.
  private static volatile long offsetNanos = UNSET;

  /** Host moved the simulated clock to a line whose real time, as the app's {@code System.nanoTime()}, is [offset] more. */
  static void clockMoved(long offset) {
    offsetNanos = offset;
  }

  /** [delay] as the app computed it (the Mac's uptime clock minus a frame time of the simulated clock), made how late the callback is. */
  public static long delay(long delay) {
    if (System.getProperty("apksim.instrument") != null) return delay;
    long offset = offsetNanos;
    // Before Host has moved the clock: the two clocks' difference now.
    if (offset == UNSET) offset = System.nanoTime() - ShadowSystemClock.nanoTime();
    long d = delay - offset;
    // The callback can run before the line's real time: Host's clock may be up to a frame ahead of it.
    return d < 0 ? 0 : d;
  }
}
