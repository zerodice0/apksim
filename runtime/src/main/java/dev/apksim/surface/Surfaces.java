package dev.apksim.surface;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.media.ImageReader;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import dev.apksim.camera.ShadowSimImageReader;
import dev.apksim.video.VideoSurfaces;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.util.ReflectionHelpers;

/**
 * Which consumer each Surface has, for native code that produces frames into it (native/nativewindow.c). A Surface that
 * native code asked for with ANativeWindow_fromSurface is given an id and a kind: a SurfaceView's (whose frames the
 * window shows as a layer of its own, and captures compose over the app's frame), a TextureView's (whose frames become
 * the picture {@link VideoSurfaces} gives the view), an ImageReader's (whose frames become its next Image) or none. Nothing
 * here runs, and {@link NativeWindows} is never loaded, in a process whose native code never asks for a window.
 */
public final class Surfaces {
  public static final int NONE = 0, SURFACE_VIEW = 1, TEXTURE_VIEW = 2, IMAGE_READER = 3;
  /** WINDOW_FORMAT_RGBA_8888 and _RGB_565: a SurfaceView's buffers are RGB 565 until its holder is asked for another format. */
  private static final int RGBA_8888 = 1, RGB_565 = 4;

  private Surfaces() {}

  private static final class Entry {
    final int id;
    final int kind;
    final SurfaceTexture texture;
    final View view;
    final ImageReader reader;
    /** The native window has had a frame queued (the view punches its hole from then on). */
    volatile boolean produced;
    int x, y, w, h;
    boolean onTop;
    /** A window over the view's covers it: an on-top view's layer is then below the app's frame (stack). */
    boolean covered;
    /** An on-top view that is not on screen (a parent hidden, scrolled away): its layer is off screen (stack). */
    boolean hidden;
    /** covered or hidden changed: order places the layer again. */
    boolean restack;
    /** The view has been drawn, so the window shows the layer (read by the producer's thread). */
    volatile boolean placed;
    /** The layer's place among the placed layers, bottom first ({@link #order}). */
    int order;
    final Bitmap[] pictures = new Bitmap[3];
    int nextPicture;
    /** The picture the view shows (the one of {@code pictures} that is not written to), and whether the entry is over. */
    Bitmap shown;
    boolean retired;
    /** A frame is being copied into one of the pictures, outside the lock: retire leaves freeing them to that copy. */
    boolean copying;
    /** Native code has had this entry's size (a later change is for {@link NativeWindows#configure}). */
    boolean registered;
    int width, height, format;

    Entry(int id, SurfaceTexture texture, View view, ImageReader reader) {
      this.id = id;
      this.texture = texture;
      this.view = view;
      this.reader = reader;
      // A WebView's page frames are a layer of the window as a SurfaceView's are (dev.apksim.web).
      // (WebView is asked last: a camera or video app's TextureView never loads the class.)
      this.kind = view instanceof SurfaceView ? SURFACE_VIEW : view instanceof TextureView ? TEXTURE_VIEW
          : view instanceof android.webkit.WebView ? SURFACE_VIEW : reader != null ? IMAGE_READER : NONE;
    }
  }

  private static final Object LOCK = new Object();
  private static final Map<Surface, Entry> BY_SURFACE = new WeakHashMap<>();
  private static final Map<SurfaceTexture, Entry> BY_TEXTURE = new IdentityHashMap<>();
  private static final Map<Integer, Entry> BY_ID = new ConcurrentHashMap<>();
  /** The entries whose view has a layer (place), until they are retired. */
  private static final List<Entry> LAYERS = new ArrayList<>();
  private static int nextId;
  private static final ThreadLocal<ByteBuffer> COMPOSED = new ThreadLocal<>();

  // ---------------------------------------------------------------- native code asks

  /** ANativeWindow_fromSurface: the Surface's id (0 when it is not valid), and {kind, width, height, format} into out. */
  static int register(Surface surface, int[] out) {
    if (surface == null || !surface.isValid()) return 0;
    Entry e;
    synchronized (LOCK) {
      e = BY_SURFACE.get(surface);
      if (e == null) {
        SurfaceTexture texture = VideoSurfaces.textureOf(surface);
        e = texture == null ? null : BY_TEXTURE.get(texture);
        if (e == null) {
          e = new Entry(++nextId, texture, VideoSurfaces.viewOf(texture), texture == null ? ShadowSimImageReader.readerOf(surface) : null);
          if (texture != null) BY_TEXTURE.put(texture, e);
        }
        BY_SURFACE.put(surface, e);
      }
      BY_ID.put(e.id, e);  // again for a Surface whose last window was freed (windowClosed)
    }
    dev.apksim.WindowLayers.nativeWindows(true);
    if (e.reader != null) ShadowSimImageReader.windowAttached(e.reader);
    // Native code takes the size for a window it makes now. For one it already has, whatever it had is kept and a change
    // goes through configure here: a layout's own configure could otherwise be overwritten by this older size.
    synchronized (e) {
      int[] size = sizeOf(e);
      int format = formatOf(e);
      boolean changed = e.registered && (size[0] != e.width || size[1] != e.height || format != e.format);
      e.registered = true;
      e.width = out[1] = size[0];
      e.height = out[2] = size[1];
      e.format = out[3] = format;
      if (changed) NativeWindows.configure(e.id, size[0], size[1], format);
    }
    out[0] = e.kind;
    return e.id;
  }

  /** The native window of this id is freed: a Surface nothing consumes has no use for its entry until it is asked for again. */
  static void windowClosed(int id) {
    Entry e = BY_ID.get(id);
    if (e != null && e.kind == NONE) BY_ID.remove(id);
  }

  /**
   * Whether frames of a producer of Java code (GlWindows) into this Surface reach a consumer: a view's, or an ImageReader's.
   * Asks only; nothing is registered.
   */
  static boolean consumed(Surface surface) {
    SurfaceTexture texture = VideoSurfaces.textureOf(surface);
    return texture != null ? VideoSurfaces.viewOf(texture) != null : ShadowSimImageReader.readerOf(surface) != null;
  }

  /** The format of the consumer's buffers: what the view's holder asked for, else a SurfaceView's 565 and any other's RGBA. */
  private static int formatOf(Entry e) {
    if (e.reader != null) {
      int format = e.reader.getImageFormat();
      return format == 2 || format == RGB_565 ? format : RGBA_8888;  // RGBX_8888 and RGB_565 as asked; every other as RGBA
    }
    int format = VideoSurfaces.format(e.texture);
    return format != 0 ? format : e.kind == SURFACE_VIEW ? RGB_565 : RGBA_8888;
  }

  /** The size the consumer's buffers have: an ImageReader's, the size set on its SurfaceTexture, else the view's own. */
  private static int[] sizeOf(Entry e) {
    if (e.reader != null) return new int[] {e.reader.getWidth(), e.reader.getHeight()};
    int[] size = VideoSurfaces.bufferSize(e.texture);
    if (size != null) return size;
    return new int[] {e.view == null ? 0 : e.view.getWidth(), e.view == null ? 0 : e.view.getHeight()};
  }

  /** A frame was queued into a SurfaceView's window. */
  static void queued(int id) {
    Entry e = BY_ID.get(id);
    if (e == null || e.view == null) return;
    // The first frame has the view punch its hole and say where it is. Later ones leave the app alone: the window shows
    // each frame as it is queued, and a capture takes the screen again with it (the app's last frame is not redrawn).
    if (!e.produced) {
      e.produced = true;
      dev.apksim.WindowLayers.composing(true);
      e.view.postInvalidate();
    } else if (e.placed && dev.apksim.WindowLayers.capturing()) {
      // Not placed (a hidden or off-screen view), the frame is not in a capture, which would only be taken again.
      dev.apksim.WindowLayers.recapture();
    }
  }

  /** A frame was queued into a TextureView's window: BGRA pixels, tightly packed, valid only during the call. */
  static void textureFrame(int id, ByteBuffer pixels, int width, int height) {
    Entry e = BY_ID.get(id);
    if (e == null || e.texture == null) return;
    // The ring has a lock of its own, held only to pick a picture and to show it: the copy runs outside it, so neither
    // the main thread's configChanged (the entry's lock) nor retire waits for one.
    Bitmap b;
    synchronized (e.pictures) {
      if (e.retired) return;
      // The next picture of the ring that the view is not showing: what it shows is never written to.
      if (e.pictures[e.nextPicture] != null && e.pictures[e.nextPicture] == e.shown) e.nextPicture = (e.nextPicture + 1) % e.pictures.length;
      b = e.pictures[e.nextPicture];
      if (b == null || b.getWidth() != width || b.getHeight() != height) {
        if (b != null) b.recycle();
        b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        e.pictures[e.nextPicture] = b;
      }
      e.nextPicture = (e.nextPicture + 1) % e.pictures.length;
      e.copying = true;
    }
    pixels.rewind();
    // A window's buffer is B, G, R, A on both hosts; the Bitmap's order is Skia's, asked of a pixel rather than of the host
    // (the Linux image's Skia is B, G, R, A too).
    if (dev.apksim.NativeBitmaps.bgra()) {
      b.copyPixelsFromBuffer(pixels);
    } else {
      ByteBuffer swapped = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
      for (int i = 0; i + 3 < width * height * 4; i += 4) {
        swapped.put(i, pixels.get(i + 2)).put(i + 1, pixels.get(i + 1)).put(i + 2, pixels.get(i)).put(i + 3, pixels.get(i + 3));
      }
      b.copyPixelsFromBuffer(swapped);
    }
    synchronized (e.pictures) {
      e.copying = false;
      // Retired while copying: retire left the pictures to this thread, the last to touch them.
      if (e.retired) {
        recyclePictures(e);
        return;
      }
      e.shown = b;
    }
    VideoSurfaces.publish(e.texture, b);
  }

  /** With the entry's pictures lock held. */
  private static void recyclePictures(Entry e) {
    e.shown = null;
    for (int i = 0; i < e.pictures.length; i++) {
      if (e.pictures[i] != null) e.pictures[i].recycle();
      e.pictures[i] = null;
    }
  }

  /** A frame was queued into an ImageReader's window: RGBA pixels, tightly packed, valid only during the call. */
  static void imageFrame(int id, ByteBuffer pixels, int width, int height, long timestamp) {
    Entry e = BY_ID.get(id);
    if (e == null || e.reader == null) return;
    ShadowSimImageReader.offerWindowFrame(e.reader, pixels, width, height, timestamp);
  }

  // ---------------------------------------------------------------- the views' shadows

  /**
   * A SurfaceView draws: with a native producer behind its surface it punches its hole in the window and says where it
   * is (the window shows the producer's frames there, below the app's frame, or above it for setZOrderOnTop; stack).
   */
  public static void drawn(Surface surface, View view, Canvas canvas) {
    drawn(surface, view, canvas, 0, view.getHeight());
  }

  /**
   * As {@link #drawn(Surface, View, Canvas)}, for a view of which only the slice from {@code top} down {@code height}
   * pixels has a layer (a WebView's on-screen part: height 0 means none is on screen).
   */
  public static void drawn(Surface surface, View view, Canvas canvas, int top, int height) {
    Entry e = producing(surface);
    if (e == null) return;
    boolean onTop = isOnTop(view);
    if (!onTop) canvas.drawColor(0, PorterDuff.Mode.CLEAR);
    place(e, view, top, height, onTop);
  }

  /** The layer follows its view's slice without a draw (a parent scrolled, which does not redraw the view). */
  public static void placed(Surface surface, View view, int top, int height) {
    Entry e = producing(surface);
    // Not on top: a WebView has no sub-layer to read (the reflection that finds a SurfaceView's is not for every frame).
    if (e != null) place(e, view, top, height, false);
  }

  private static Entry producing(Surface surface) {
    Entry e;
    synchronized (LOCK) {
      e = BY_SURFACE.get(surface);
    }
    return e == null || !e.produced || e.kind != SURFACE_VIEW ? null : e;
  }

  private static void place(Entry e, View view, int top, int height, boolean onTop) {
    int[] at = new int[2];
    view.getLocationOnScreen(at);
    int x = at[0], y = at[1] + top, w = view.getWidth(), h = height;
    // Nothing of the view on screen: the layer is a pixel away from it.
    if (w <= 0 || h <= 0) {
      x = y = -100000;
      w = h = 1;
    }
    if (e.placed && e.x == x && e.y == y && e.w == w && e.h == h && e.onTop == onTop) return;
    if (!e.placed) {
      synchronized (LOCK) {
        LAYERS.add(e);
      }
    }
    e.placed = true;
    e.hidden = false;  // it draws, so it is on screen
    e.x = x;
    e.y = y;
    e.w = w;
    e.h = h;
    e.onTop = onTop;
    place(e);
  }

  /**
   * The window's layer and a capture's go above all of the app's frame only while no window covers the view, and off
   * screen while the view is not on it.
   */
  private static void place(Entry e) {
    if (e.hidden) NativeWindows.place(e.id, -100000, -100000, 1, 1, false, e.order);
    else NativeWindows.place(e.id, e.x, e.y, e.w, e.h, e.onTop && !e.covered, e.order);
  }

  /**
   * Stacks the layers as the view tree draws their views: by window ({@code windows}, bottom to top), then by the drawing
   * order inside it, so that a view drawn later has its layer over an earlier one's (both under the app's frame, or both
   * above it for setZOrderOnTop), whichever surface or window was made first. Host calls it on the main thread after each
   * frame's recording: a view moved in its tree (brought to the front, raised) redraws its parent and need not draw again.
   * Not looked at: setZOrderMediaOverlay, which on a device puts a SurfaceView over the other ones below the window.
   */
  public static void order(List<View> windows) {
    Entry[] layers;
    synchronized (LOCK) {
      if (LAYERS.size() < 2) {
        // One layer has no order to keep, only the place stack gave it.
        for (Entry e : LAYERS) {
          if (e.restack) {
            e.restack = false;
            place(e);
          }
        }
        return;
      }
      layers = LAYERS.toArray(new Entry[0]);
    }
    Arrays.sort(layers, (a, b) -> {
      // A view on top of its window stays over the window's other views also while it is under the app's frame (stack).
      if (a.onTop != b.onTop && a.view.getRootView() == b.view.getRootView()) return a.onTop ? 1 : -1;
      return compareDrawn(windows, a.view, b.view);
    });
    for (int i = 0; i < layers.length; i++) {
      Entry e = layers[i];
      if (e.order == i && !e.restack) continue;
      e.order = i;
      e.restack = false;
      place(e);
    }
  }

  /** Positive when [a] is drawn after [b]: a later window, a later child of their common parent (by Z first), or inside it. */
  private static int compareDrawn(List<View> windows, View a, View b) {
    if (a == b) return 0;
    int da = depth(a), db = depth(b);
    View x = a, y = b;
    for (int i = da; i > db; i--) x = (View) x.getParent();
    for (int i = db; i > da; i--) y = (View) y.getParent();
    if (x == y) return Integer.compare(da, db);  // one is inside the other, which is drawn first
    while (x.getParent() instanceof ViewGroup p && y.getParent() instanceof ViewGroup q) {
      if (p == q) {
        int z = Float.compare(x.getZ(), y.getZ());
        return z != 0 ? z : Integer.compare(drawingPosition(p, x), drawingPosition(p, y));
      }
      x = p;
      y = q;
    }
    // Two roots: by their windows' order. Roots that are no window of the screen (-1) keep a fixed order among themselves.
    int window = Integer.compare(indexOf(windows, x), indexOf(windows, y));
    return window != 0 ? window : Integer.compare(System.identityHashCode(x), System.identityHashCode(y));
  }

  private static int depth(View view) {
    int depth = 0;
    while (view.getParent() instanceof View parent) {
      view = parent;
      depth++;
    }
    return depth;
  }

  /** When the child is drawn among its siblings: its index, or what the group's getChildDrawingOrder says if it asked for that. */
  private static int drawingPosition(ViewGroup group, View child) {
    int index = group.indexOfChild(child);
    try {
      if (!(boolean) CUSTOM_ORDER.invoke(group)) return index;
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException(e);
    }
    for (int i = 0, n = group.getChildCount(); i < n; i++) {
      if (group.getChildDrawingOrder(i) == index) return i;
    }
    return index;
  }

  private static final Method CUSTOM_ORDER;

  static {
    try {
      CUSTOM_ORDER = ViewGroup.class.getDeclaredMethod("isChildrenDrawingOrderEnabled");
      CUSTOM_ORDER.setAccessible(true);
    } catch (NoSuchMethodException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static int indexOf(List<View> windows, View root) {
    for (int i = 0; i < windows.size(); i++) {
      if (windows.get(i) == root) return i;
    }
    return -1;
  }

  /**
   * The screen's renderer has drawn the window {@code root} into {@code canvas} (translated to the window's place), and
   * windows come after it: {@code covered} says whether one of them covers a part of the screen (it overlaps it, or dims
   * everything). An on-top view of the window is above its own window and below the ones over it, as on a device. The
   * layers have one place above the whole app, so while a window covers the view its layer is below the app's frame
   * instead, with a hole punched through everything drawn so far: its own window, whose views it still covers, and the
   * windows under that.
   */
  public static void stack(View root, Canvas canvas, java.util.function.Predicate<Rect> covered) {
    for (Entry e : BY_ID.values()) {
      if (e.kind != SURFACE_VIEW || !e.placed || !e.onTop || e.view.getRootView() != root) continue;
      // A view not on screen (a parent hidden, scrolled away) does not draw, so nothing would move its layer: a device
      // hides its surface then. Here the layer goes off screen, as a hidden WebView's does, until the view is shown again.
      boolean shown = e.view.isShown() && e.view.getGlobalVisibleRect(new Rect());
      boolean under = shown && covered.test(new Rect(e.x, e.y, e.x + e.w, e.y + e.h));
      if (under != e.covered || shown == e.hidden) {
        e.covered = under;
        e.hidden = !shown;
        e.restack = true;  // placed by order, once the frame before this one is on screen
      }
      if (!under) continue;
      int[] screen = new int[2], window = new int[2];
      e.view.getLocationOnScreen(screen);
      e.view.getLocationInWindow(window);
      int left = e.x - screen[0] + window[0], top = e.y - screen[1] + window[1];
      int save = canvas.save();
      canvas.clipRect(left, top, left + e.w, top + e.h);
      canvas.drawColor(0, PorterDuff.Mode.CLEAR);
      canvas.restoreToCount(save);
    }
  }

  /**
   * Above its window: a sub-layer of 0 or more (setZOrderOnTop, setCompositionOrder), as SurfaceView.isAboveParent. The
   * sub-layer the app asked for, since mSubLayer follows it only where the framework makes a surface of its own;
   * setZOrderMediaOverlay's is negative, below the window as the default is.
   */
  private static boolean isOnTop(View view) {
    try {
      return (int) ReflectionHelpers.getField(view, "mRequestedSubLayer") >= 0;
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** The buffer size or format of a surface's consumer changed (VideoSurfaces.bufferSize, SurfaceHolder.setFormat). */
  public static void configChanged(SurfaceTexture texture) {
    Entry e;
    synchronized (LOCK) {
      e = BY_TEXTURE.get(texture);
    }
    if (e == null) return;
    synchronized (e) {
      int[] size = sizeOf(e);
      int format = formatOf(e);
      if (size[0] == e.width && size[1] == e.height && format == e.format) return;
      e.width = size[0];
      e.height = size[1];
      e.format = format;
      NativeWindows.configure(e.id, size[0], size[1], format);
    }
  }

  /** The view that owned this SurfaceTexture let it go (a SurfaceView left its window, a TextureView released it). */
  public static void abandonTexture(SurfaceTexture texture) {
    if (texture == null) return;
    Entry e;
    synchronized (LOCK) {
      e = BY_TEXTURE.remove(texture);
    }
    if (e != null) retire(e);
  }

  /**
   * Surface.release: a Surface with no view behind it is done (an ImageReader's is released when the reader is closed); a
   * view's stays registered until the view lets go.
   */
  public static void released(Surface surface) {
    Entry e;
    synchronized (LOCK) {
      e = BY_SURFACE.remove(surface);
    }
    if (e != null && (e.kind == NONE || e.kind == IMAGE_READER) && e.texture == null) retire(e);
  }

  private static void retire(Entry e) {
    synchronized (LOCK) {
      BY_ID.remove(e.id);
      BY_SURFACE.values().removeIf(v -> v == e);
      LAYERS.remove(e);
    }
    NativeWindows.abandon(e.id);
    // The pictures are native memory: freed with the view, not when HotSpot gets to them. A frame queued meanwhile is
    // dropped; one being copied now frees them itself when its copy is done.
    synchronized (e.pictures) {
      e.retired = true;
      if (!e.copying) recyclePictures(e);
    }
  }

  // ---------------------------------------------------------------- captures

  /**
   * The screen a capture shows: the app's frame (direct BGRA pixels of w x h) over the SurfaceViews' latest frames, in a
   * buffer of this thread's, or {@code frame} itself when no SurfaceView has produced one.
   */
  public static ByteBuffer compose(ByteBuffer frame, int w, int h) {
    if (frame == null || !frame.isDirect() || frame.capacity() < w * h * 4) return frame;
    ByteBuffer out = COMPOSED.get();
    if (out == null || out.capacity() != w * h * 4) {
      out = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
      COMPOSED.set(out);
    }
    out.clear();
    return NativeWindows.compose(frame, out, w, h) > 0 ? out : frame;
  }

  /**
   * For `fps` (which 0) and `frames` (1): what producers queued for the screen since the same command last ran. HWUI draws
   * none of a SurfaceView's or a TextureView's native frames, so its own counters do not see them. Counting adds no frame.
   */
  public static String pacing(int which) {
    return NativeWindows.pacing(which);
  }

  /** For the `video` report: what the native windows hold, or nothing in a process that never made one. */
  public static String report() {
    return " | nativewindows " + NativeWindows.report();
  }
}
