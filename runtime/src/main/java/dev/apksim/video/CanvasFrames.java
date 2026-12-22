package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.media.ImageReader;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.view.TextureView;
import dev.apksim.camera.ShadowSimImageReader;
import dev.apksim.surface.NativeWindows;
import java.lang.foreign.Arena;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Java code drawing into a Surface with lockCanvas or lockHardwareCanvas, where apksim is the Surface's consumer: an
 * ImageReader of RGBA_8888, RGBX_8888 or PRIVATE images, whose next Image the frame becomes (as a frame native code
 * queues into it does, ShadowSimImageReader.offerWindowFrame), the SurfaceTexture of a TextureView, whose picture it
 * becomes ({@link VideoSurfaces}), or the Surface of a SurfaceView's holder: on a Mac outside a test run its native window
 * (native/nativewindow.c) it is queued into, which shows it as a producer of native code's frames is shown; elsewhere
 * (Linux, where nothing shows a window's layer, and test runs) the view's picture, as a TextureView's. Robolectric drew such frames with its
 * native HWUI into its own ImageReader, whose acquireLatestImage then never stopped handing out Images (Flutter's Texture
 * Layer platform views hung the main thread in it), and refused them for a SurfaceTexture's Surface.
 *
 * <p>The canvas is a software one over a Bitmap of the consumer's size, for lockHardwareCanvas as well, and the frame is
 * delivered on the thread that posts it: drawing it is the app's own work on that thread, and delivering it is one copy
 * into the consumer's buffer, which never waits for the consumer (a reader whose Images the app all holds drops the
 * frame, as for a native producer). The whole frame is invalid at each lock, so the dirty rectangle is the whole surface.
 * The Bitmap of a SurfaceView is kept between locks, as a device keeps what was drawn last outside the dirty
 * rectangle. A SurfaceView whose frames become its picture draws no faster than the display, as a device's lock that
 * waits for a free buffer: each picture has the main thread redraw the view. Other consumers (MediaCodec's and
 * MediaRecorder's input surfaces, HWUI's own reader) are left as they were.
 *
 * <p>Which consumer a Surface has is decided in one place ({@link #targetOf}), once, when its first lock asks.
 */
public final class CanvasFrames {
  private CanvasFrames() {}

  // ImageFormat's and PixelFormat's values (the instrumented framework's constants are not compile-time constants).
  private static final int RGBA_8888 = 1, RGBX_8888 = 2, PRIVATE = 0x22;

  /** What a Surface's frames go to (VIEW: a SurfaceView with no native window, which draws them as its picture). */
  private static final int READER = 1, TEXTURE = 2, WINDOW = 3, VIEW = 4;

  /** Its own class, so that the thread starts with the first SurfaceView target, not with this class's initialization. */
  private static final class Cleaners {
    static final Cleaner CLEANER = Cleaner.create(r -> {
      Thread t = new Thread(r, "apksim-surface-cleaner");
      t.setDaemon(true);
      return t;
    });
  }

  private static final class Target {
    final int kind;
    /** Weakly: the reader holds its Surface, the key, which a strong reference here would keep from being collected. */
    final WeakReference<ImageReader> reader;
    final SurfaceTexture texture;
    /** What the canvas draws into: the reader's frame, the SurfaceView's, or the next of the TextureView's pictures. */
    Bitmap bitmap;
    Canvas canvas;
    boolean locked;
    /** The Surface is released, or a test is over: nothing is drawn for it again. */
    boolean released;
    /** A TextureView's or SurfaceView's pictures: the one it shows is never drawn into. */
    final Bitmap[] pictures = new Bitmap[3];
    int nextPicture;
    /** A SurfaceView's pictures: the canvas that copies its Bitmap into the next one, and the System.nanoTime() from
     * which the next lock is answered. */
    Canvas copy;
    volatile long dueNanos = System.nanoTime();
    ByteBuffer rgba;
    // A SurfaceView's window: the native one, the memory a post copies the Bitmap's pixels from, and whether the consumer
    // is gone (the app learns from the surface callbacks, and its next lock throws).
    long window;
    boolean lost;
    Arena arena;
    ByteBuffer pixels;
    int windowWidth, windowHeight;
    /** Frees the window and the pixels when the Surface is dropped without release (the action does not reach the Surface). */
    Cleaner.Cleanable cleanable;

    Target(int kind, ImageReader reader, SurfaceTexture texture) {
      this.kind = kind;
      this.reader = reader == null ? null : new WeakReference<>(reader);
      this.texture = texture;
    }

    ImageReader reader() {
      return reader == null ? null : reader.get();
    }
  }

  /** Whether an ARGB_8888 Bitmap's bytes are B, G, R, A: asked of one red pixel at the first frame, not assumed of a host. */
  private static final class Order {
    static final boolean BGRA = probe();

    private static boolean probe() {
      Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
      probe.eraseColor(0xffff0000);
      ByteBuffer b = ByteBuffer.allocate(4);
      probe.copyPixelsToBuffer(b);
      probe.recycle();
      return b.get(0) == 0;
    }
  }

  /** By Surface, weakly: an app that drops a Surface without releasing it leaves nothing here. */
  private static final Map<Surface, Target> TARGETS = new WeakHashMap<>();

  /** Whether a SurfaceView's frames go to its native window here: on a Mac, outside a test run. */
  private static boolean windows() {
    return dev.apksim.HostOs.MAC && System.getProperty("apksim.instrument") == null;
  }

  /**
   * Surface.lockCanvas ({@code hardware} false) and lockHardwareCanvas: a Canvas for the consumer's next frame, or null
   * when the consumer is not one of apksim's or the Surface was released (the Surface then does what it did before,
   * which for a released one is to throw).
   */
  public static Canvas lock(Surface surface, Rect dirty, boolean hardware) {
    if (!surface.isValid()) return null;
    Target t;
    synchronized (TARGETS) {
      t = TARGETS.get(surface);
      // Asked again with the lock held: release ends the Surface before it takes the lock to drop its target, so a Surface
      // that is valid here and gets a target is released after, and the target is dropped with it.
      if (t == null && surface.isValid()) {
        t = targetOf(surface);
        if (t != null) {
          if (t.kind == WINDOW) {
            Target registered = t;
            t.cleanable = Cleaners.CLEANER.register(surface, () -> free(registered));  // the action does not reach the Surface
          }
          TARGETS.put(surface, t);
        }
      }
      if (t == null) return null;
    }
    if (t.kind == VIEW) awaitDue(t);
    synchronized (t) {
      if (t.released) throw new IllegalStateException("Surface has already been released.");
      // The framework's own words for a second lock: HwuiContext's, and the native lock's.
      if (t.locked && hardware) throw new IllegalStateException("Surface was already locked!");
      if (t.locked) throw new IllegalArgumentException("Surface was already locked");
      int[] size = sizeOf(t, surface);
      if (size == null) return null;
      Bitmap b = t.kind == TEXTURE ? nextPicture(t) : t.bitmap;
      if (b == null || b.getWidth() != size[0] || b.getHeight() != size[1]) {
        if (b != null) b.recycle();
        b = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
        if (t.kind == TEXTURE) t.pictures[t.nextPicture] = b;
        if (t.kind == WINDOW) {
          // A window of another size has buffers of its own size: so is the memory a post copies from.
          Arena old = t.arena;
          t.arena = Arena.ofShared();
          t.pixels = t.arena.allocate((long) size[0] * size[1] * 4, 4096).asByteBuffer().order(ByteOrder.nativeOrder());
          if (old != null) old.close();
        }
      }
      // A canvas of its own state each frame, as a device's lock gives (setBitmap resets the matrix, clip and saves), and
      // of no density, as a Surface's canvas is: a Bitmap drawn into it is not scaled for the screen's density.
      if (t.canvas == null) t.canvas = new Canvas(b);
      else t.canvas.setBitmap(b);
      t.canvas.setDensity(Bitmap.DENSITY_NONE);
      t.bitmap = b;
      if (dirty != null) dirty.set(0, 0, size[0], size[1]);
      t.locked = true;
      return t.canvas;
    }
  }

  /** Surface.unlockCanvasAndPost: true when [canvas] is lock's for this Surface, whose frame then goes to the consumer. */
  public static boolean post(Surface surface, Canvas canvas) {
    Target t;
    synchronized (TARGETS) {
      t = TARGETS.get(surface);
    }
    if (t == null) return false;
    synchronized (t) {
      if (!t.locked || t.canvas != canvas) return false;
      t.locked = false;
      Bitmap b = t.bitmap;
      if (t.kind == TEXTURE) {
        t.nextPicture = (t.nextPicture + 1) % t.pictures.length;
        VideoSurfaces.publish(t.texture, b);
        return true;
      }
      if (t.kind == VIEW) {
        t.dueNanos = System.nanoTime() + 1_000_000_000L / dev.apksim.Features.maxFps();
        VideoSurfaces.publish(t.texture, copyToPicture(t, b));
        return true;
      }
      if (t.kind == WINDOW) {
        b.copyPixelsToBuffer(t.pixels);  // Skia's order here is the window's: B, G, R, A
        t.pixels.rewind();
        // -ENODEV: the consumer is gone. The app learns it from the surface callbacks, and its next lock throws.
        if (NativeWindows.postBitmap(t.window, t.pixels, t.windowWidth, t.windowHeight) == -19) t.lost = true;
        return true;
      }
      int w = b.getWidth(), h = b.getHeight();
      if (t.rgba == null || t.rgba.capacity() != w * h * 4) t.rgba = ByteBuffer.allocateDirect(w * h * 4);
      ByteBuffer rgba = t.rgba.order(ByteOrder.nativeOrder()).clear();
      b.copyPixelsToBuffer(rgba);
      // The Bitmap's bytes are in Skia's native order, B, G, R, A in apksim's builds; the reader takes R, G, B, A.
      if (Order.BGRA) {
        java.nio.IntBuffer px = rgba.clear().asIntBuffer();
        for (int i = 0, n = w * h; i < n; i++) {
          int p = px.get(i);
          px.put(i, (p & 0xff00ff00) | (p >>> 16 & 0xff) | (p & 0xff) << 16);
        }
      }
      ImageReader reader = t.reader();
      if (reader != null) ShadowSimImageReader.offerWindowFrame(reader, rgba.clear(), w, h, 0);
      return true;
    }
  }

  /**
   * Surface.release, once the Surface is released: its frames are over. What it drew into is freed, but for a picture a
   * view shows and one a canvas still locked draws into (its unlock then throws, as the framework's does for a
   * released Surface), and a SurfaceView's window is closed.
   */
  public static void released(Surface surface) {
    Target t;
    synchronized (TARGETS) {
      if (TARGETS.isEmpty()) return;
      t = TARGETS.remove(surface);
    }
    if (t == null) return;
    if (t.cleanable != null) t.cleanable.clean();
    else free(t);
  }

  /** Between tests: no Surface of the last one is drawn into again. */
  public static void reset() {
    java.util.List<Target> all;
    synchronized (TARGETS) {
      all = new java.util.ArrayList<>(TARGETS.values());
      TARGETS.clear();
    }
    for (Target t : all) {
      if (t.cleanable != null) t.cleanable.clean();
      else free(t);
    }
  }

  /** Frees what a target holds, once: by release, or by the Cleaner when the Surface is unreachable. */
  private static void free(Target t) {
    synchronized (t) {
      t.released = true;
      Bitmap shown = t.kind == TEXTURE || t.kind == VIEW ? VideoSurfaces.picture(t.texture) : null;
      Bitmap drawing = t.locked ? t.bitmap : null;
      if (t.kind != TEXTURE && t.bitmap != null && t.bitmap != drawing) t.bitmap.recycle();
      for (Bitmap p : t.pictures) {
        if (p != null && p != shown && p != drawing) p.recycle();
      }
      if (t.window != 0) NativeWindows.closeWindow(t.window);
      t.window = 0;
      t.pixels = null;
      if (t.arena != null) t.arena.close();
      t.arena = null;
      t.bitmap = null;
      t.canvas = null;
      t.rgba = null;
    }
  }

  /** The consumer of a Surface that has none yet (null: not one of apksim's), the one place that decides it. */
  private static Target targetOf(Surface surface) {
    ImageReader reader = ShadowSimImageReader.readerOf(surface);
    if (reader != null) {
      int f = reader.getImageFormat();
      return f == RGBA_8888 || f == RGBX_8888 || f == PRIVATE ? new Target(READER, reader, null) : null;
    }
    SurfaceTexture texture = VideoSurfaces.textureOf(surface);
    if (texture == null) return null;
    View view = VideoSurfaces.viewOf(texture);
    if (view instanceof TextureView) return new Target(TEXTURE, null, texture);
    return view instanceof SurfaceView ? new Target(windows() ? WINDOW : VIEW, null, texture) : null;
  }

  /**
   * The consumer's buffer size: the reader's, the size set on the SurfaceTexture, else the view's, or the
   * SurfaceView's window's, which is opened by the first call. Null: none yet.
   */
  private static int[] sizeOf(Target t, Surface surface) {
    if (t.kind == READER) {
      ImageReader reader = t.reader();
      return reader == null ? null : new int[] {reader.getWidth(), reader.getHeight()};
    }
    if (t.kind == WINDOW) {
      // The consumer is gone (its view left the window): a device's dequeue fails and lockCanvas throws.
      if (t.lost) throw new IllegalArgumentException("Surface was abandoned by its consumer");
      int[] size = new int[2];
      if (t.window == 0) {
        t.window = NativeWindows.openWindow(surface, size);
        if (t.window == 0) throw new Surface.OutOfResourcesException("apksim: no window for the Surface");
      } else if (!NativeWindows.windowSize(t.window, size)) {
        throw new IllegalArgumentException("Surface was abandoned by its consumer");
      }
      t.windowWidth = Math.max(size[0], 1);
      t.windowHeight = Math.max(size[1], 1);
      return new int[] {t.windowWidth, t.windowHeight};
    }
    int[] size = VideoSurfaces.bufferSize(t.texture);
    if (size == null) size = VideoSurfaces.viewSize(t.texture);
    return size != null && size[0] > 0 && size[1] > 0 ? size : null;
  }

  /** The next of a view's pictures that it does not show. */
  private static Bitmap nextPicture(Target t) {
    Bitmap shown = VideoSurfaces.picture(t.texture);
    if (t.pictures[t.nextPicture] != null && t.pictures[t.nextPicture] == shown) t.nextPicture = (t.nextPicture + 1) % t.pictures.length;
    return t.pictures[t.nextPicture];
  }

  /**
   * A SurfaceView's frame [b] as the view's next picture; [b] stays, with what was drawn, for the next lock. A device's
   * SurfaceView shows an opaque buffer unless a translucent format was asked for: transparent pixels are black there.
   */
  private static Bitmap copyToPicture(Target t, Bitmap b) {
    Bitmap p = nextPicture(t);
    if (p == null || p.getWidth() != b.getWidth() || p.getHeight() != b.getHeight()) {
      if (p != null) p.recycle();
      p = t.pictures[t.nextPicture] = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);
    }
    p.eraseColor(VideoSurfaces.format(t.texture) == 1 /* WINDOW_FORMAT_RGBA_8888 */ ? 0 : 0xff000000);
    if (t.copy == null) t.copy = new Canvas();
    t.copy.setBitmap(p);
    t.copy.drawBitmap(b, 0, 0, null);
    t.nextPicture = (t.nextPicture + 1) % t.pictures.length;
    return p;
  }

  /** Waits until the display's next frame is due after the last post: a render loop does not spin. */
  private static void awaitDue(Target t) {
    long left;
    while ((left = t.dueNanos - System.nanoTime()) > 0 && !Thread.currentThread().isInterrupted()) {
      java.util.concurrent.locks.LockSupport.parkNanos(left);
    }
  }
}
