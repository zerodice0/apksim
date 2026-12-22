package dev.apksim.surface;

import android.hardware.HardwareBuffer;
import android.view.Surface;
import java.nio.ByteBuffer;

/**
 * The Java side of native/nativewindow.c. Native code calls the static methods with no body of their own here (they say
 * what the window's Surface is, and tell the registry of a queued frame); the natives are the registry's calls into the
 * windows. This class is loaded by the first ANativeWindow_fromSurface, never before.
 */
public final class NativeWindows {
  static {
    System.load(dev.apksim.HostOs.runtimeLib("libelfloader").toString());
    bindPresenter();
  }

  private NativeWindows() {}

  /** The presenter is bound once the host window exists, which may be after the first window is asked for (a standby's warm-up). */
  private static volatile boolean presenterBound;

  private static void bindPresenter() {
    if (presenterBound) return;
    long presenter = dev.apksim.WindowLayers.presenter();
    if (presenter == 0) return;
    bind(presenter);
    presenterBound = true;
  }

  // Called from native/nativewindow.c.

  static int register(Surface surface, int[] out) {
    bindPresenter();
    return Surfaces.register(surface, out);
  }

  static void queued(int id) {
    bindPresenter();
    Surfaces.queued(id);
  }

  /** The native window of this id was freed: nothing is asked of it any more. */
  static void closed(int id) {
    Surfaces.windowClosed(id);
  }

  static void textureFrame(int id, ByteBuffer pixels, int width, int height) {
    Surfaces.textureFrame(id, pixels, width, height);
  }

  static void imageFrame(int id, ByteBuffer pixels, int width, int height, long timestamp) {
    Surfaces.imageFrame(id, pixels, width, height, timestamp);
  }

  // Calls into native/nativewindow.c.

  /** simwindow.m's function that shows a window's frames, or 0 (no window to show them in). */
  static native void bind(long presenter);

  /** The window's consumer is gone: its buffers are freed, and a producer is told it lost the surface. */
  static native void abandon(int id);

  /** The consumer's size or format changed (WINDOW_FORMAT_*); the next buffer a producer gets has it. */
  static native void configure(int id, int width, int height, int format);

  /** Where a SurfaceView's frames are shown: its view's place, above the app's frame or below, and among the other views' by order. */
  static native void place(int id, int x, int y, int width, int height, boolean onTop, int order);

  /** Composes a capture's frame with the SurfaceViews' frames into out; how many views were drawn. */
  static native int compose(ByteBuffer frame, ByteBuffer out, int width, int height);

  static native String report();

  /** The frames producers queued for the screen since this call last ran with the same {@code which} (0: fps, 1: frames), as text. */
  static native String pacing(int which);

  /** A window for a Surface that Java code renders into (GlWindows), with one reference to close; its size into size. 0: not valid. */
  public static native long openWindow(Surface surface, int[] size);

  public static native void closeWindow(long window);

  /** The size of the window's next buffers. 0, or a negative errno. */
  static native int setWindowSize(long window, int width, int height);

  /** Queues a frame of w x h pixels (R, G, B, A, the bottom row first) as the window's next. 0, or a negative errno. */
  static native int post(long window, ByteBuffer rgba, int width, int height);

  /** Queues a frame of w x h pixels (B, G, R, A, the top row first, as a Bitmap holds them here) as the window's next. 0, or a negative errno. */
  public static native int postBitmap(long window, ByteBuffer bgra, int width, int height);

  /** The size the window's next buffers have now, into size. False when the handle is not a window. */
  public static native boolean windowSize(long window, int[] size);

  /** Makes a HardwareBuffer's pixels (w x h of R, G, B, A, tightly packed) what native code reads from its AHardwareBuffer. */
  static native void setHardwareBufferPixels(HardwareBuffer buffer, ByteBuffer rgba, int width, int height);

  /** A HardwareBuffer with this native handle (its mNativeObject) was closed: its AHardwareBuffer, if any, is let go. */
  static native void closeHardwareBuffer(long handle);

  /** What native code wrote into a HardwareBuffer's AHardwareBuffer, as R, G, B, A. False when it has no pixels. */
  static native boolean getHardwareBufferPixels(HardwareBuffer buffer, ByteBuffer rgba);
}
