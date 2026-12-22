package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.locks.ReentrantLock;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowSurfaceView;

/**
 * A SurfaceView whose surface works without a compositor. On a device the view's surface is a separate layer behind
 * the window, created once the view is attached and laid out; Robolectric's holder never creates one, so a video
 * player given a SurfaceView decoded every frame and had nowhere to show it. Here the holder's Surface is named after a
 * SurfaceTexture registered with {@link VideoSurfaces}, as {@link ShadowSimTextureView}'s is, its callbacks hear
 * surfaceCreated/surfaceChanged once the view is visible and has a size, and surfaceDestroyed when it or its window
 * stops being visible or it leaves the window, and the view draws the latest picture published under that name in its
 * bounds (in the window, where the hole would be).
 * A test run has the same holder, as a device test has. In both runs the surface comes up after the first layout, from a
 * pre-draw listener: a view tree whose draw something cancels (Flutter's FlutterActivity holds every draw until the
 * engine's first frame, which needs this surface) never reaches {@link #draw}, and nor does a view that is not drawn
 * because a parent is INVISIBLE or it is outside the window (a ViewPager's off-screen page).
 */
@Implements(SurfaceView.class)
public class ShadowSimSurfaceView extends ShadowSurfaceView {
  private static final Paint FILTER = new Paint(Paint.FILTER_BITMAP_FLAG);

  @RealObject private SurfaceView real;
  private final Holder holder = new Holder();
  private SurfaceTexture texture;
  // Read by app threads (the holder's lockCanvas); set and released by the main thread, the release under surfaceLock.
  private volatile Surface surface;
  // Held from a lockCanvas that returns a Canvas to its unlockCanvasAndPost, and by the main thread while it releases the
  // surface, as the device's SurfaceView.mSurfaceLock does: a render thread that does not stop in surfaceDestroyed never
  // draws into a released Surface.
  // Fair: a drawing thread that locks again at once must not keep the main thread out of a surface's release for seconds.
  private final ReentrantLock surfaceLock = new ReentrantLock(true);
  private int width;
  private int height;
  // While surfaceDestroyed runs: a callback that hides or lays out the view makes no second surface and no second end.
  private boolean destroying;
  // The view's activity is stopped (windowStopped): no surface until it starts again.
  private boolean stopped;
  // The buffer size the app asked for (SurfaceHolder.setFixedSize), else 0: the view's size.
  private int fixedWidth;
  private int fixedHeight;
  // The pixel format the app asked for (SurfaceHolder.setFormat), as native code sees it (WINDOW_FORMAT_*), else 0.
  private int windowFormat;

  /** In a test run the window is not drawn by Host. Read each time: a standby JVM loads this class before it knows
   * whether its launch is a test run. */
  private static boolean testRun() {
    return System.getProperty("apksim.instrument") != null;
  }

  // Before each draw of the window, where the device's SurfaceView updates its surface too, whether or not another
  // pre-draw listener cancels the draw.
  private final android.view.ViewTreeObserver.OnPreDrawListener preDraw = () -> {
    update();
    return true;
  };
  private android.view.ViewTreeObserver preDrawObserver;

  @Implementation
  @Override
  protected SurfaceHolder getHolder() {
    return holder;
  }

  @Implementation
  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    real.setWillNotDraw(false);  // SurfaceView skips draw(): the window has a hole there on a device
    stopped = false;  // as the device's, whatever the window it was in last heard
    preDrawObserver = real.getViewTreeObserver();
    preDrawObserver.addOnPreDrawListener(preDraw);
  }

  /** The window of [view]'s tree stopped or started again: its SurfaceViews' surfaces go, or are made again. */
  public static void windowStopped(View view, boolean stopped) {
    if (view instanceof SurfaceView) {
      if (org.robolectric.shadow.api.Shadow.extract(view) instanceof ShadowSimSurfaceView shadow) {
        shadow.stopped = stopped;
        if (stopped) shadow.destroy();
        else view.invalidate();
      }
    } else if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) windowStopped(group.getChildAt(i), stopped);
    }
  }

  /**
   * Creates the surface once the view is visible and has a size, and reports size changes, as the system does after
   * layout. Each callback hears surfaceCreated once for a surface, and surfaceChanged only after it.
   */
  private void update() {
    if (destroying || real.getWidth() <= 0 || real.getHeight() <= 0 || !real.isAttachedToWindow()) return;
    int w = fixedWidth > 0 ? fixedWidth : real.getWidth(), h = fixedHeight > 0 ? fixedHeight : real.getHeight();
    if (surface == null) {
      // The view's own visibility and its window's, as a device's SurfaceView looks at: a visible SurfaceView inside an
      // INVISIBLE parent still has its surface there.
      if (stopped || real.getVisibility() != View.VISIBLE || real.getWindowVisibility() != View.VISIBLE) return;
      texture = new SurfaceTexture(false);
      VideoSurfaces.attach(texture, real);
      surface = new Surface(texture);
      // Set before surfaceCreated: native code that asks for the surface's size there (ANativeWindow_fromSurface) gets it.
      VideoSurfaces.bufferSize(texture, w, h);
      if (windowFormat != 0) VideoSurfaces.format(texture, windowFormat);
      for (SurfaceHolder.Callback c : holder.callbacks) created(c);
      if (surface == null) return;  // a callback hid or removed the view
    }
    // The buffers' size: the fixed size, else the view's own (CameraX's PreviewView lays its SurfaceView out at the
    // camera resolution and scales it), which a camera stream opened into this surface has (FakeCamera).
    VideoSurfaces.bufferSize(texture, w, h);
    if (w != width || h != height) {
      width = w;
      height = h;
      for (SurfaceHolder.Callback c : holder.callbacks) {
        if (surface != null && holder.created.contains(c)) c.surfaceChanged(holder, PixelFormat.RGBX_8888, w, h);
      }
    }
  }

  /** surfaceCreated to [callback], unless it has heard of this surface. */
  private boolean created(SurfaceHolder.Callback callback) {
    if (surface == null || !holder.created.add(callback)) return false;
    callback.surfaceCreated(holder);
    return true;
  }

  /** The surface's end: its callbacks hear surfaceDestroyed, then it is released. */
  private void destroy() {
    if (surface == null || destroying) return;
    destroying = true;
    try {
      for (SurfaceHolder.Callback c : holder.callbacks) {
        if (holder.created.contains(c)) c.surfaceDestroyed(holder);
      }
      holder.created.clear();
      VideoSurfaces.detach(texture);
      if (dev.apksim.WindowLayers.nativeWindows()) dev.apksim.surface.Surfaces.abandonTexture(texture);
      surfaceLock.lock();
      try {
        surface.release();
        surface = null;
      } finally {
        surfaceLock.unlock();
      }
      texture = null;
      width = height = 0;
    } finally {
      destroying = false;
    }
  }

  // As the device's SurfaceView: the surface goes when the view or its window stops being visible or its activity stops
  // (windowStopped), and the next traversal of its window (the pre-draw listener) makes a new one.
  @Implementation
  protected void onWindowVisibilityChanged(int visibility) {
    org.robolectric.util.reflector.Reflector.reflector(SurfaceViewReflector.class, real).onWindowVisibilityChanged(visibility);
    visibilityChanged(visibility);
  }

  @Implementation
  protected void setVisibility(int visibility) {
    org.robolectric.util.reflector.Reflector.reflector(SurfaceViewReflector.class, real).setVisibility(visibility);
    visibilityChanged(visibility);
  }

  private void visibilityChanged(int visibility) {
    if (visibility != View.VISIBLE) destroy();
    else if (surface == null) real.invalidate();
  }

  @Implementation
  protected void onDetachedFromWindow() {
    if (preDrawObserver != null) {
      if (preDrawObserver.isAlive()) preDrawObserver.removeOnPreDrawListener(preDraw);
      preDrawObserver = null;
    }
    destroy();
    org.robolectric.util.reflector.Reflector.reflector(SurfaceViewReflector.class, real).onDetachedFromWindow();
  }

  // SurfaceView.setZOrderedOnTop (setZOrderOnTop's) and setCompositionOrder redraw the view only once it has a surface
  // control, which none has here, so a change while the surface is up waited for whatever else drew the view next.
  @Implementation
  protected boolean setZOrderedOnTop(boolean onTop, boolean allowDynamicChange) {
    boolean changed = org.robolectric.util.reflector.Reflector.reflector(SurfaceViewReflector.class, real)
        .setZOrderedOnTop(onTop, allowDynamicChange);
    if (changed) real.postInvalidate();
    return changed;
  }

  @Implementation(minSdk = 36)
  protected void setCompositionOrder(int order) {
    org.robolectric.util.reflector.Reflector.reflector(SurfaceViewReflector.class, real).setCompositionOrder(order);
    real.postInvalidate();
  }

  // The framework's own draw is not called: it ends in View.draw, which comes back here.
  @Implementation
  protected void draw(Canvas canvas) {
    // Frames a native producer queues into the surface (ANativeWindow) are the window's own layer, not this view's. In a
    // test run who draws the view (a screenshot, a recording) must not place it.
    if (!testRun() && surface != null && dev.apksim.WindowLayers.composing()) {
      dev.apksim.surface.Surfaces.drawn(surface, real, canvas);
    }
    Bitmap picture = texture == null ? null : VideoSurfaces.picture(texture);
    if (picture != null) canvas.drawBitmap(picture, null, new Rect(0, 0, real.getWidth(), real.getHeight()), FILTER);
  }

  /**
   * GLSurfaceView on this surface: its own code runs, so its GL thread makes an EGL context when the surface comes up and
   * calls the renderer, at the display's rate (ShadowSimEGL14.eglSwapBuffers). A window surface is a pbuffer, read back
   * into the view where there is a consumer (docs/internals/rendering.md "GLES"). An object has one shadow, so Robolectric's
   * ShadowGLSurfaceView, which extends its own ShadowSurfaceView, threw ClassCastException from the constructor (issue
   * 898); it makes onPause and onResume do nothing, which the GL thread here must hear.
   */
  @Implements(android.opengl.GLSurfaceView.class)
  public static class ShadowSimGLSurfaceView extends ShadowSimSurfaceView {}

  /**
   * VideoView on this surface: its own code runs over {@link ShadowSimMediaPlayer}, which plays a source for its length
   * with neither picture nor sound. Robolectric's ShadowVideoView only notes the calls, and threw as
   * ShadowGLSurfaceView did.
   */
  @Implements(android.widget.VideoView.class)
  public static class ShadowSimVideoView extends ShadowSimSurfaceView {}

  @org.robolectric.util.reflector.ForType(SurfaceView.class)
  interface SurfaceViewReflector {
    @org.robolectric.util.reflector.Direct
    void onDetachedFromWindow();

    @org.robolectric.util.reflector.Direct
    void onWindowVisibilityChanged(int visibility);

    @org.robolectric.util.reflector.Direct
    void setVisibility(int visibility);

    @org.robolectric.util.reflector.Direct
    boolean setZOrderedOnTop(boolean onTop, boolean allowDynamicChange);

    @org.robolectric.util.reflector.Direct
    void setCompositionOrder(int order);
  }

  private final class Holder implements SurfaceHolder {
    final Set<Callback> callbacks = new CopyOnWriteArraySet<>();
    // The callbacks that heard surfaceCreated of the current surface.
    final Set<Callback> created = ConcurrentHashMap.newKeySet();
    // The System.nanoTime() of the last lock, for the pace of null answers.
    private long lastLockNanos = System.nanoTime() - 100_000_000L;

    @Override public void addCallback(Callback callback) {
      if (!callbacks.add(callback)) return;
      // A callback added after the surface exists hears about it later, from the main loop, as from the system: a
      // player that adds its callback and then reads getSurface() (ExoPlayer) must not hear surfaceCreated inside
      // addCallback, or what it does after the read (no valid surface: back to its placeholder) undoes it.
      real.post(() -> {
        if (!callbacks.contains(callback)) return;
        if (surface == null) {
          update();
        } else if (created(callback) && surface != null && width > 0) {
          callback.surfaceChanged(this, PixelFormat.RGBX_8888, width, height);
        }
      });
    }
    @Override public void removeCallback(Callback callback) {
      callbacks.remove(callback);
      created.remove(callback);
    }
    @Override public boolean isCreating() { return false; }
    @Override public void setType(int type) {}
    // A fixed size is the buffers' size, which surfaceChanged reports (CameraX's PreviewView waits for its camera
    // resolution there); the view still shows them scaled to its bounds.
    @Override public void setFixedSize(int w, int h) {
      fixedWidth = w;
      fixedHeight = h;
      real.post(ShadowSimSurfaceView.this::update);
    }
    @Override public void setSizeFromLayout() {
      fixedWidth = fixedHeight = 0;
      real.post(ShadowSimSurfaceView.this::update);
    }
    // What native code sees of it: OPAQUE is RGB 565 for a SurfaceView (as on a device, whose default format it is),
    // the transparent and translucent ones RGBA.
    @Override public void setFormat(int format) {
      if (format == PixelFormat.RGBA_8888 || format == PixelFormat.TRANSLUCENT || format == PixelFormat.TRANSPARENT
          || format == PixelFormat.RGBA_F16 || format == PixelFormat.RGBA_1010102 || format == PixelFormat.RGBA_4444
          || format == PixelFormat.RGBA_5551) {
        windowFormat = 1;  // WINDOW_FORMAT_RGBA_8888
      } else if (format == PixelFormat.RGBX_8888 || format == PixelFormat.RGB_888) {
        windowFormat = 2;  // _RGBX_8888
      } else {
        windowFormat = 4;  // OPAQUE, RGB_565: _RGB_565
      }
      VideoSurfaces.format(texture, windowFormat);
    }
    @Override public void setKeepScreenOn(boolean screenOn) {}
    // Drawn with a software Canvas (CanvasFrames), lockHardwareCanvas as well.
    @Override public Canvas lockCanvas() { return lock(null, false); }
    @Override public Canvas lockCanvas(Rect dirty) { return lock(dirty, false); }
    @Override public Canvas lockHardwareCanvas() { return lock(null, true); }
    // As the device's SurfaceView holder: every exception from the Surface's lock is logged and answered with null, a
    // null comes at least 100 ms after the last lock, so that a thread that tries again does not spin, and a Canvas is
    // returned with the surface lock held until unlockCanvasAndPost.
    private Canvas lock(Rect dirty, boolean hardware) {
      surfaceLock.lock();
      Canvas canvas = null;
      try {
        Surface s = surface;
        if (s != null) canvas = hardware ? s.lockHardwareCanvas() : s.lockCanvas(dirty);
      } catch (RuntimeException e) {
        android.util.Log.e("SurfaceHolder", "Exception locking surface", e);
      }
      if (canvas != null) {
        lastLockNanos = System.nanoTime();
        return canvas;
      }
      long left = lastLockNanos + 100_000_000L - System.nanoTime();
      if (left > 0) {
        try {
          Thread.sleep(left / 1_000_000, (int) (left % 1_000_000));
        } catch (InterruptedException e) {
          // ignored, as the device's holder does
        }
      }
      lastLockNanos = System.nanoTime();
      surfaceLock.unlock();
      return null;
    }
    @Override public void unlockCanvasAndPost(Canvas canvas) {
      try {
        Surface s = surface;
        if (s == null) throw new IllegalStateException("Surface has already been released.");
        s.unlockCanvasAndPost(canvas);
      } finally {
        surfaceLock.unlock();
      }
    }
    @Override public Rect getSurfaceFrame() { return new Rect(0, 0, width, height); }
    @Override public Surface getSurface() { return surface; }
  }
}
