package dev.apksim;

/**
 * What the native window surfaces (dev.apksim.surface) ask of the host window and the captures, which are package
 * private to dev.apksim.
 */
public final class WindowLayers {
  private WindowLayers() {}

  private static volatile boolean composing;
  private static volatile boolean nativeWindows;

  /** Whether native code has asked for a window of any Surface: the views' shadows tell dev.apksim.surface only from then on. */
  public static boolean nativeWindows() {
    return nativeWindows;
  }

  /** Native code asked for its first window. */
  public static void nativeWindows(boolean on) {
    nativeWindows = on;
  }

  /**
   * Whether a SurfaceView has a native producer's frame to compose into captures. Checked before anything of
   * dev.apksim.surface is touched, so a process with no such view never loads it.
   */
  public static boolean composing() {
    return composing;
  }

  /** The first frame of a native producer reached a SurfaceView. */
  public static void composing(boolean on) {
    composing = on;
  }

  /** simwindow.m's function for a SurfaceView's layers, or 0 when there is no window to show them in. */
  public static long presenter() {
    return SimWindow.surfacePresenter();
  }

  /** Whether a recording, a stream or the flight recorder takes the screen's frames: those compose SurfaceViews. */
  public static boolean capturing() {
    return MjpegRecorder.recording() || FrameStream.active() || SharedSurface.active() || FlightRecorder.screen || SimWindow.recording();
  }
}
