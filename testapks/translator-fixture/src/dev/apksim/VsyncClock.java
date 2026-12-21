package dev.apksim;

/**
 * A stand-in for the runtime's VsyncClock, which needs Robolectric's clock and so cannot run on a plain JVM: the
 * translator check loads this class from the fixture in its place (TranslatorCheck), with the same signature, and it
 * marks the value so a call is told from a value passed on untouched.
 */
public final class VsyncClock {
  private VsyncClock() {}

  public static long delay(long delay) {
    return delay * 2 + 1;
  }
}
