package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.media.ImageReader;
import android.view.Surface;
import android.view.TextureView;
import dev.apksim.camera.ShadowSimImageReader;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Java code drawing into a Surface with lockCanvas or lockHardwareCanvas, where apksim is the Surface's consumer: an
 * ImageReader of RGBA_8888, RGBX_8888 or PRIVATE images, whose next Image the frame becomes (as a frame native code
 * queues into it does, ShadowSimImageReader.offerWindowFrame), or the SurfaceTexture of a TextureView, whose picture it
 * becomes ({@link VideoSurfaces}). Robolectric drew such frames with its native HWUI into its own ImageReader, whose
 * acquireLatestImage then never stopped handing out Images (Flutter's Texture Layer platform views hung the main thread
 * in it), and refused them for a SurfaceTexture's Surface.
 *
 * <p>The canvas is a software one over a Bitmap of the consumer's size, for lockHardwareCanvas as well, and the frame is
 * delivered on the thread that posts it: drawing it is the app's own work on that thread, and delivering it is one copy
 * into the consumer's buffer, which never waits for the consumer (a reader whose Images the app all holds drops the
 * frame, as for a native producer). The whole frame is invalid at each lock, so the dirty rectangle is the whole
 * surface. Other consumers (a SurfaceView's holder, MediaCodec's and MediaRecorder's input surfaces, HWUI's own reader)
 * are left as they were.
 */
public final class CanvasFrames {
  private CanvasFrames() {}

  // ImageFormat's and PixelFormat's values (the instrumented framework's constants are not compile-time constants).
  private static final int RGBA_8888 = 1, RGBX_8888 = 2, PRIVATE = 0x22;

  private static final class Target {
    /** Weakly: the reader holds its Surface, the key, which a strong reference here would keep from being collected. */
    final WeakReference<ImageReader> reader;
    final SurfaceTexture texture;
    /** What the canvas draws into: the reader's frame, or the next of the TextureView's pictures. */
    Bitmap bitmap;
    Canvas canvas;
    boolean locked;
    /** A TextureView's pictures: the one it shows is never drawn into. */
    final Bitmap[] pictures = new Bitmap[3];
    int nextPicture;
    ByteBuffer rgba;

    Target(ImageReader reader, SurfaceTexture texture) {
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
      if (t == null) {
        t = targetOf(surface);
        if (t == null) return null;
        TARGETS.put(surface, t);
      }
    }
    synchronized (t) {
      // The framework's own words for a second lock: HwuiContext's, and the native lock's.
      if (t.locked && hardware) throw new IllegalStateException("Surface was already locked!");
      if (t.locked) throw new IllegalArgumentException("Surface was already locked");
      int[] size = sizeOf(t);
      if (size == null) return null;
      Bitmap b = t.texture == null ? t.bitmap : nextPicture(t);
      if (b == null || b.getWidth() != size[0] || b.getHeight() != size[1]) {
        if (b != null) b.recycle();
        b = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
        if (t.texture != null) t.pictures[t.nextPicture] = b;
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
      if (t.texture != null) {
        t.nextPicture = (t.nextPicture + 1) % t.pictures.length;
        VideoSurfaces.publish(t.texture, b);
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
   * Surface.release: the Surface's frames are over; what it drew into is freed, but for a picture a TextureView shows
   * and one a canvas still locked draws into (its unlock then throws, as the framework's does for a released Surface).
   */
  public static void released(Surface surface) {
    Target t;
    synchronized (TARGETS) {
      if (TARGETS.isEmpty()) return;
      t = TARGETS.remove(surface);
    }
    if (t != null) free(t);
  }

  /** Between tests: no Surface of the last one is drawn into again. */
  public static void reset() {
    java.util.List<Target> all;
    synchronized (TARGETS) {
      all = new java.util.ArrayList<>(TARGETS.values());
      TARGETS.clear();
    }
    for (Target t : all) free(t);
  }

  private static void free(Target t) {
    synchronized (t) {
      Bitmap shown = t.texture == null ? null : VideoSurfaces.picture(t.texture);
      Bitmap drawing = t.locked ? t.bitmap : null;
      if (t.texture == null && t.bitmap != null && t.bitmap != drawing) t.bitmap.recycle();
      for (Bitmap p : t.pictures) {
        if (p != null && p != shown && p != drawing) p.recycle();
      }
      t.bitmap = null;
      t.canvas = null;
      t.rgba = null;
    }
  }

  private static Target targetOf(Surface surface) {
    ImageReader reader = ShadowSimImageReader.readerOf(surface);
    if (reader != null) {
      int f = reader.getImageFormat();
      return f == RGBA_8888 || f == RGBX_8888 || f == PRIVATE ? new Target(reader, null) : null;
    }
    SurfaceTexture texture = VideoSurfaces.textureOf(surface);
    return texture != null && VideoSurfaces.viewOf(texture) instanceof TextureView ? new Target(null, texture) : null;
  }

  /** The consumer's buffer size: the reader's, the size set on the SurfaceTexture, else the TextureView's. Null: none yet. */
  private static int[] sizeOf(Target t) {
    if (t.reader != null) {
      ImageReader reader = t.reader();
      return reader == null ? null : new int[] {reader.getWidth(), reader.getHeight()};
    }
    int[] size = VideoSurfaces.bufferSize(t.texture);
    if (size == null) size = VideoSurfaces.viewSize(t.texture);
    return size != null && size[0] > 0 && size[1] > 0 ? size : null;
  }

  /** The next of a TextureView's pictures that it does not show. */
  private static Bitmap nextPicture(Target t) {
    Bitmap shown = VideoSurfaces.picture(t.texture);
    if (t.pictures[t.nextPicture] != null && t.pictures[t.nextPicture] == shown) t.nextPicture = (t.nextPicture + 1) % t.pictures.length;
    return t.pictures[t.nextPicture];
  }
}
