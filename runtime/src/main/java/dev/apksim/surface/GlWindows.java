package dev.apksim.surface;

import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import dev.apksim.gl.Gl;
import dev.apksim.video.VideoSurfaces;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the Java EGL (ShadowSimEGL14, which EGL10 goes through) presents to. A window surface made over a real GLES is a
 * pbuffer of the window's size, which nothing shows by itself. When the window is a view's (a SurfaceView's holder, a
 * TextureView's SurfaceTexture or the Surface made of it) or an ImageReader's, each eglSwapBuffers reads the pbuffer back
 * and queues the frame into the consumer's native window (native/nativewindow.c): the view shows it, and the reader hands
 * it out as an Image, as for a producer of native code. This stands in for the window surface a native EGL on the
 * window's own buffers would be: a copy of every frame, which the display's rate (ShadowSimEGL14.awaitDisplay) keeps to
 * what is shown. Test runs (apksim.instrument) and the stand-in EGL (no -Dapksim.gles) read nothing back.
 */
public final class GlWindows {
  private GlWindows() {}

  /** A consumer's window and what the frames it gets are read back into. */
  public static final class Window {
    final long handle;
    final int width;
    final int height;
    final ByteBuffer pixels;
    private volatile boolean lost;

    Window(long handle, int width, int height) {
      this.handle = handle;
      this.width = width;
      this.height = height;
      this.pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
    }

    /** The size of the pbuffer that stands in for the window. */
    public int width() {
      return width;
    }

    public int height() {
      return height;
    }
  }

  /** The windows by the handle of the EGL surface made for them. */
  private static final ConcurrentHashMap<Long, Window> BY_EGL_SURFACE = new ConcurrentHashMap<>();

  /**
   * The window behind what eglCreateWindowSurface was given (a Surface, SurfaceHolder, SurfaceView or SurfaceTexture), or
   * null when nothing here takes its frames.
   */
  public static Window open(Object win) {
    // Linux's loader has no native windows (the image does not link nativewindow.c): its window surfaces stay pbuffers.
    if (!dev.apksim.HostOs.MAC || System.getProperty("apksim.instrument") != null) return null;
    Surface surface = surfaceOf(win);
    if (surface == null || !surface.isValid() || !Surfaces.consumed(surface)) return null;
    int[] size = new int[2];
    long handle = NativeWindows.openWindow(surface, size);
    if (handle == 0) return null;
    // A view not laid out yet has no size: the stand-in's 512 square, as an unseen window surface has.
    int w = size[0] > 1 ? size[0] : 512, h = size[1] > 1 ? size[1] : 512;
    // The buffers follow the pbuffer, as the buffers of a window follow the surface a producer made from it.
    NativeWindows.setWindowSize(handle, w, h);
    return new Window(handle, w, h);
  }

  private static Surface surfaceOf(Object win) {
    if (win instanceof Surface s) return s;
    if (win instanceof SurfaceHolder h) return h.getSurface();
    if (win instanceof SurfaceView v) return v.getHolder().getSurface();
    if (win instanceof SurfaceTexture t) return VideoSurfaces.viewOf(t) == null ? null : new Surface(t);
    return null;
  }

  /** The EGL surface made over [window]: its frames are read back from now on. */
  public static void attach(long eglSurface, Window window) {
    BY_EGL_SURFACE.put(eglSurface, window);
  }

  /** The window of a window surface that was not made (no pbuffer to read). */
  public static void discard(Window window) {
    NativeWindows.closeWindow(window.handle);
  }

  /** eglSwapBuffers returned for the EGL surface: its frame goes to the window if this thread draws into it. */
  public static void swapped(long eglSurface) {
    Window w = BY_EGL_SURFACE.get(eglSurface);
    if (w == null || w.lost) return;
    // A pbuffer can be read only while it is what the thread's context draws to.
    long current = ((MemorySegment) Gl.call("eglGetCurrentSurface", "PI", 0x3059 /* EGL_DRAW */)).address();
    if (current != eglSurface) return;
    try (Arena a = Arena.ofConfined()) {
      MemorySegment binding = a.allocate(ValueLayout.JAVA_INT);
      Gl.call("glGetIntegerv", "VIP", 0x8CA6 /* GL_FRAMEBUFFER_BINDING */, binding);
      int framebuffer = binding.get(ValueLayout.JAVA_INT, 0);
      // The window's own framebuffer, wherever the app's drawing is bound at the swap.
      if (framebuffer != 0) Gl.call("glBindFramebuffer", "VII", 0x8D40 /* GL_FRAMEBUFFER */, 0);
      Gl.call("glReadPixels", "VIIIIIIP", 0, 0, w.width, w.height, 0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, MemorySegment.ofBuffer(w.pixels));
      if (framebuffer != 0) Gl.call("glBindFramebuffer", "VII", 0x8D40, framebuffer);
    }
    // -ENODEV: the consumer is gone (its view left the window); the app learns it from the surface callbacks.
    if (NativeWindows.post(w.handle, w.pixels, w.width, w.height) == -19) w.lost = true;
  }

  /** eglDestroySurface: the window is let go. */
  public static void destroyed(long eglSurface) {
    Window w = BY_EGL_SURFACE.remove(eglSurface);
    if (w != null) NativeWindows.closeWindow(w.handle);
  }
}
