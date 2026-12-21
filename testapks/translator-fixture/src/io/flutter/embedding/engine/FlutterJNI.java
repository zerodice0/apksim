package io.flutter.embedding.engine;

/**
 * The shape of Flutter's FlutterJNI around its vsync call: a public {@code onVsync} calling a private instance
 * {@code nativeOnVsync(JJJ)V} (a native in the engine, which JNI keeps by name in a minified build; here an ordinary
 * method that records its arguments, so the check runs on a plain JVM). The translator sends the first argument, the
 * frame delay, through dev.apksim.VsyncClock.delay and the other two on unchanged (scripts/check-translator.sh).
 */
public final class FlutterJNI {
  public long delay;
  public long refreshPeriod;
  public long cookie;

  public void onVsync(long frameDelayNanos, long refreshPeriodNanos, long cookie) {
    nativeOnVsync(frameDelayNanos, refreshPeriodNanos, cookie);
  }

  private void nativeOnVsync(long frameDelayNanos, long refreshPeriodNanos, long cookie) {
    this.delay = frameDelayNanos;
    this.refreshPeriod = refreshPeriodNanos;
    this.cookie = cookie;
  }
}
