package dev.apksim.surface;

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
    bind(dev.apksim.WindowLayers.presenter());
  }

  private NativeWindows() {}

  // Called from native/nativewindow.c.

  static int register(Surface surface, int[] out) {
    return Surfaces.register(surface, out);
  }

  static void queued(int id) {
    Surfaces.queued(id);
  }

  static void textureFrame(int id, ByteBuffer pixels, int width, int height) {
    Surfaces.textureFrame(id, pixels, width, height);
  }

  // Calls into native/nativewindow.c.

  /** simwindow.m's function that shows a window's frames, or 0 (no window to show them in). */
  static native void bind(long presenter);

  /** The window's consumer is gone: its buffers are freed, and a producer is told it lost the surface. */
  static native void abandon(int id);

  /** The consumer's size or format changed (WINDOW_FORMAT_*); the next buffer a producer gets has it. */
  static native void configure(int id, int width, int height, int format);

  static native void place(int id, int x, int y, int width, int height, boolean onTop);

  /** Composes a capture's frame with the SurfaceViews' frames into out; how many views were drawn. */
  static native int compose(ByteBuffer frame, ByteBuffer out, int width, int height);

  static native String report();
}
