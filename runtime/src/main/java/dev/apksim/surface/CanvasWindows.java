package dev.apksim.surface;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.Surface;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.lang.ref.Cleaner;
import org.robolectric.util.ReflectionHelpers;

/**
 * Surface.lockCanvas for a Surface whose consumer is a view or an ImageReader (a SurfaceView's holder, a TextureView's
 * SurfaceTexture, the Surface of an ImageReader), as on a device: the app draws with the Java Canvas the Surface hands out
 * and unlockCanvasAndPost queues the result into the consumer's native window (native/nativewindow.c), which shows it as a
 * producer of native code's frames is shown. The Canvas is over one ARGB_8888 Bitmap of the window's size per Surface, kept
 * between locks (a device keeps what was drawn last outside the dirty rectangle, and the dirty rectangle is always
 * widened to the whole window here), and posting copies its pixels into a buffer of the window's queue. Macs only, and
 * not in test runs: Linux has no native windows and a test run keeps Robolectric's holder. A process whose app never
 * locks a Surface's canvas never loads this class.
 *
 * What a Surface keeps is a {@link State} that its shadow holds (ShadowSimSurface passes it to each call as an
 * {@code Object}, so that the shadow loads without this class). A Surface dropped without release has its State freed
 * once HotSpot finds the Surface unreachable, which no map keyed by the Surface could do: the map's
 * entry goes first.
 */
public final class CanvasWindows {
  private CanvasWindows() {}

  /** Its own class, so that the thread starts with the first State and not with {@link #eligible}'s class initialization. */
  private static final class Cleaners {
    static final Cleaner CLEANER = Cleaner.create(r -> {
      Thread t = new Thread(r, "apksim-surface-cleaner");
      t.setDaemon(true);
      return t;
    });
  }

  private static final class State {
    long window;
    boolean locked;
    boolean lost;
    boolean released;
    Bitmap bitmap;
    Arena arena;
    ByteBuffer pixels;
    int width, height;
    Cleaner.Cleanable cleanable;

    /** Frees the window, the Bitmap and the pixels, once: by release, or by the Cleaner when the Surface is unreachable. */
    synchronized void close() {
      released = true;
      locked = false;
      if (window != 0) NativeWindows.closeWindow(window);
      window = 0;
      if (bitmap != null) bitmap.recycle();
      bitmap = null;
      pixels = null;
      if (arena != null) arena.close();
      arena = null;
    }
  }

  /** Whether what an app draws into this Surface reaches a consumer here: on a Mac, outside a test run, with a view or reader behind it. */
  public static boolean eligible(Surface surface) {
    return dev.apksim.HostOs.MAC && System.getProperty("apksim.instrument") == null && Surfaces.consumed(surface);
  }

  /** What a Surface keeps between its locks: made once, before the first {@link #lock}; {@link #released} ends it. */
  public static Object newState(Surface surface) {
    State s = new State();
    s.cleanable = Cleaners.CLEANER.register(surface, s::close);  // s does not reach the Surface, or it would never be unreachable
    return s;
  }

  /** Whether this Surface's canvas is locked by {@link #lock}. */
  public static boolean locked(Object state) {
    State s = (State) state;
    synchronized (s) {
      return s.locked;
    }
  }

  /** Surface.lockCanvas(dirty): the Surface's Canvas, set over a Bitmap of the window's size; dirty becomes the whole window. */
  public static Canvas lock(Object state, Surface surface, Rect dirty) throws Surface.OutOfResourcesException {
    State s = (State) state;
    synchronized (s) {
      if (s.released) throw new IllegalStateException("Surface has already been released.");
      if (s.locked) throw new IllegalArgumentException("Surface was already locked");
      // The consumer is gone (its view left the window): a device's dequeue fails and lockCanvas throws.
      if (s.lost) throw new IllegalArgumentException("Surface was abandoned by its consumer");
      int[] size = new int[2];
      if (s.window == 0) {
        s.window = NativeWindows.openWindow(surface, size);
        if (s.window == 0) throw new Surface.OutOfResourcesException("apksim: no window for the Surface");
      } else if (!NativeWindows.windowSize(s.window, size)) {
        throw new IllegalArgumentException("Surface was abandoned by its consumer");
      }
      int w = Math.max(size[0], 1), h = Math.max(size[1], 1);
      if (s.bitmap == null || s.width != w || s.height != h) {
        // A window of another size has buffers of its own size: the Bitmap is new, and so is the memory a post copies from.
        Bitmap old = s.bitmap;
        Arena oldArena = s.arena;
        s.bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        s.arena = Arena.ofShared();
        s.pixels = s.arena.allocate((long) w * h * 4, 4096).asByteBuffer().order(ByteOrder.nativeOrder());
        s.width = w;
        s.height = h;
        if (old != null) old.recycle();
        if (oldArena != null) oldArena.close();
      }
      Canvas canvas = ReflectionHelpers.getField(surface, "mCanvas");
      if (canvas == null) {
        canvas = new Canvas();
        ReflectionHelpers.setField(surface, "mCanvas", canvas);
      }
      canvas.setBitmap(s.bitmap);  // clip and matrix start over at each lock, as the native lock's setBitmap does
      // A Surface's Canvas has no density, as the native lock leaves it: a Canvas over a Bitmap takes the Bitmap's, which
      // would scale every bitmap drawn with another density (one decoded unscaled, a sprite sheet).
      canvas.setDensity(Bitmap.DENSITY_NONE);
      if (dirty != null) dirty.set(0, 0, w, h);
      s.locked = true;
      return canvas;
    }
  }

  /** Surface.unlockCanvasAndPost: the Canvas's Bitmap becomes the window's next frame. */
  public static void unlockAndPost(Object state, Surface surface, Canvas canvas) {
    State s = (State) state;
    synchronized (s) {
      if (!s.locked) throw new IllegalStateException("Surface was not locked");
      if (canvas != ReflectionHelpers.getField(surface, "mCanvas")) {
        throw new IllegalArgumentException("canvas object must be the same instance that was previously returned by lockCanvas");
      }
      s.locked = false;
      canvas.setBitmap(null);
      s.bitmap.copyPixelsToBuffer(s.pixels);  // Skia's order here is the window's: B, G, R, A
      s.pixels.rewind();
      // -ENODEV: the consumer is gone. The app learns it from the surface callbacks, and its next lock throws.
      if (NativeWindows.postBitmap(s.window, s.pixels, s.width, s.height) == -19) s.lost = true;
    }
  }

  /** Surface.release: the window, the Bitmap and the pixels are freed now rather than when HotSpot gets to them. */
  public static void released(Object state) {
    ((State) state).cleanable.clean();
  }
}
