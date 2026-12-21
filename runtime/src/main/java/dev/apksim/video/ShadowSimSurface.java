package dev.apksim.video;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.HardwareBuffer;
import android.os.Parcel;
import android.view.Surface;
import java.util.concurrent.atomic.AtomicLong;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeSurface;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Static;

/**
 * A Surface made from a SurfaceTexture is valid, as on a device. Robolectric's native Surface gives it no native object
 * (0), so {@code isValid()} was false and a consumer that checks (CameraX's SurfaceRequest.provideSurface: "invalid
 * surface", so no preview and no camera session at all) refused it. Such a Surface is only a name here (pictures for it
 * go to {@link VideoSurfaces}), so it gets a handle of its own, negative, which no native code ever sees: every native
 * method taking one answers for it here (valid, no buffers, nothing to release). Every other Surface is Robolectric's,
 * except that its native runtime lacks some of SurfaceNatives' JNI methods (isValid, release: an ImageReader's Surface
 * released by CameraX threw UnsatisfiedLinkError), which answer as a live Surface with nothing to report would.
 */
@Implements(value = Surface.class, minSdk = 26, isInAndroidSdk = false, callNativeMethodsByDefault = true)
public class ShadowSimSurface extends ShadowNativeSurface {
  private static final AtomicLong NEXT = new AtomicLong();

  private static boolean ours(long handle) {
    return handle < 0;
  }

  /** Robolectric's native call, or {@code fallback} where its runtime does not have it. */
  private static <T> T or(java.util.function.Supplier<T> call, T fallback) {
    try {
      return call.get();
    } catch (UnsatisfiedLinkError e) {
      return fallback;
    }
  }

  private static void or(Runnable call) {
    try {
      call.run();
    } catch (UnsatisfiedLinkError e) {
      // nothing to do without it
    }
  }

  @RealObject private Surface real;

  // What the app's lockCanvas calls keep for this Surface: a CanvasWindows state, made by the first lock and ended by
  // release (typed Object so that this class loads without CanvasWindows, which a process whose app never locks a canvas
  // never loads). The guard orders the first lock against release: a lock that loses the race throws, as a device's does,
  // where it would otherwise open a window for a Surface that is already gone.
  private final Object canvasGuard = new Object();
  private Object canvasState;
  private boolean surfaceReleased;

  /** Whether lockCanvas on this Surface draws into its consumer's window (CanvasWindows): not when the Surface is released. */
  private boolean canvasWindow() {
    long handle = ReflectionHelpers.getField(real, "mNativeObject");
    return handle != 0 && dev.apksim.surface.CanvasWindows.eligible(real);
  }

  private Object canvasStateToLock() {
    synchronized (canvasGuard) {
      if (surfaceReleased) throw new IllegalStateException("Surface has already been released.");
      if (canvasState == null) canvasState = dev.apksim.surface.CanvasWindows.newState(real);
      return canvasState;
    }
  }

  private Object canvasStateIfAny() {
    synchronized (canvasGuard) {
      return canvasState;
    }
  }

  /**
   * A Canvas for the next frame of a consumer apksim implements (CanvasFrames). Failing that, a Surface of a view draws as
   * on a device: the Canvas is over a Bitmap that unlockCanvasAndPost queues into the consumer's native window. Any other
   * Surface is Robolectric's.
   */
  @Implementation
  public Canvas lockCanvas(Rect dirty) throws Surface.OutOfResourcesException {
    Canvas c = CanvasFrames.lock(real, dirty, false);
    if (c != null) return c;
    if (!canvasWindow()) return reflector(SurfaceCanvasReflector.class, real).lockCanvas(dirty);
    return dev.apksim.surface.CanvasWindows.lock(canvasStateToLock(), real, dirty);
  }

  @Implementation
  public Canvas lockHardwareCanvas() {
    Canvas c = CanvasFrames.lock(real, null, true);
    if (c != null) return c;
    return canvasWindow() ? lockCanvas(null) : reflector(SurfaceCanvasReflector.class, real).lockHardwareCanvas();
  }

  @Implementation
  public Canvas lockHardwareWideColorGamutCanvas() {
    return canvasWindow() ? lockCanvas(null) : reflector(SurfaceCanvasReflector.class, real).lockHardwareWideColorGamutCanvas();
  }

  /**
   * A frame CanvasFrames took is the consumer's already (its reader's listener is told then). Any other goes the
   * framework's way, and then through Robolectric's filter of the same name, which this override replaces: it tells an
   * ImageReader's listener of the frame.
   */
  @Implementation
  public void unlockCanvasAndPost(Canvas canvas) {
    if (CanvasFrames.post(real, canvas)) return;
    Object state = canvasStateIfAny();
    if (state != null && dev.apksim.surface.CanvasWindows.locked(state)) {
      dev.apksim.surface.CanvasWindows.unlockAndPost(state, real, canvas);
      return;
    }
    reflector(SurfaceCanvasReflector.class, real).unlockCanvasAndPost(canvas);
    super.unlockCanvasAndPost(canvas);
  }

  /** A Surface native code made a window for is done with once it is released (a view's stays until the view lets go). */
  @Implementation
  public void release() {
    CanvasFrames.released(real);
    Object state;
    synchronized (canvasGuard) {
      surfaceReleased = true;
      state = canvasState;
    }
    if (state != null) dev.apksim.surface.CanvasWindows.released(state);
    if (dev.apksim.WindowLayers.nativeWindows()) dev.apksim.surface.Surfaces.released(real);
    reflector(SurfaceReleaseReflector.class, real).release();
    // Robolectric's own release (an ImageReader's Surface closes its reader) is a filter that this override replaces.
    super.release();
  }

  @Implementation
  protected static long nativeCreateFromSurfaceTexture(SurfaceTexture texture) {
    return -NEXT.incrementAndGet();
  }

  @Implementation
  protected static boolean nativeIsValid(long handle) {
    return ours(handle) || or(() -> ShadowNativeSurface.nativeIsValid(handle), handle != 0);
  }

  @Implementation
  protected static void nativeRelease(long handle) {
    if (ours(handle) || handle == 0) return;
    try {
      ShadowNativeSurface.nativeRelease(handle);
    } catch (UnsatisfiedLinkError e) {
      dev.apksim.HeapTrim.releaseRefBase(handle);
    }
  }

  @Implementation
  protected static void nativeDestroy(long handle) {
    if (!ours(handle)) or(() -> reflector(SurfaceReflector.class).nativeDestroy(handle));
  }

  @Implementation
  protected static long nativeLockCanvas(long handle, Canvas canvas, Rect dirty) throws Surface.OutOfResourcesException {
    if (ours(handle)) throw new IllegalArgumentException("apksim: lockCanvas on a SurfaceTexture's Surface needs a view or an ImageReader behind it, on a Mac outside a test run");
    return ShadowNativeSurface.nativeLockCanvas(handle, canvas, dirty);
  }

  @Implementation
  protected static void nativeUnlockCanvasAndPost(long handle, Canvas canvas) {
    if (!ours(handle)) ShadowNativeSurface.nativeUnlockCanvasAndPost(handle, canvas);
  }

  @Implementation
  protected static boolean nativeIsConsumerRunningBehind(long handle) {
    return !ours(handle) && or(() -> ShadowNativeSurface.nativeIsConsumerRunningBehind(handle), false);
  }

  @Implementation
  protected static long nativeReadFromParcel(long handle, Parcel parcel) {
    return ShadowNativeSurface.nativeReadFromParcel(ours(handle) ? 0 : handle, parcel);
  }

  @Implementation
  protected static void nativeWriteToParcel(long handle, Parcel parcel) {
    ShadowNativeSurface.nativeWriteToParcel(ours(handle) ? 0 : handle, parcel);
  }

  @Implementation
  protected static void nativeAllocateBuffers(long handle) {
    if (!ours(handle)) or(() -> ShadowNativeSurface.nativeAllocateBuffers(handle));
  }

  @Implementation
  protected static int nativeGetWidth(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeGetWidth(handle), 0);
  }

  @Implementation
  protected static int nativeGetHeight(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeGetHeight(handle), 0);
  }

  @Implementation
  protected static long nativeGetNextFrameNumber(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeGetNextFrameNumber(handle), 0L);
  }

  @Implementation
  protected static int nativeSetScalingMode(long handle, int mode) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetScalingMode(handle, mode), 0);
  }

  @Implementation
  protected static int nativeForceScopedDisconnect(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeForceScopedDisconnect(handle), 0);
  }

  @Implementation
  protected static int nativeAttachAndQueueBufferWithColorSpace(long handle, HardwareBuffer buffer, int colorSpaceId) {
    return ours(handle) ? 0 : ShadowNativeSurface.nativeAttachAndQueueBufferWithColorSpace(handle, buffer, colorSpaceId);
  }

  @Implementation
  protected static int nativeSetSharedBufferModeEnabled(long handle, boolean enabled) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetSharedBufferModeEnabled(handle, enabled), 0);
  }

  @Implementation
  protected static int nativeSetAutoRefreshEnabled(long handle, boolean enabled) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetAutoRefreshEnabled(handle, enabled), 0);
  }

  @Implementation
  protected static int nativeSetFrameRate(long handle, float frameRate, int compatibility, int strategy) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetFrameRate(handle, frameRate, compatibility, strategy), 0);
  }

  @Implementation
  protected static long nHwuiCreate(long rootNode, long surface, boolean isWideColorGamut) {
    if (ours(surface)) throw new IllegalArgumentException("apksim: lockHardwareCanvas on a SurfaceTexture's Surface needs a view or an ImageReader behind it, on a Mac outside a test run");
    return ShadowNativeSurface.nHwuiCreate(rootNode, surface, isWideColorGamut);
  }

  @Implementation
  protected static void nHwuiSetSurface(long renderer, long surface) {
    if (ours(surface)) throw new IllegalArgumentException("apksim: lockHardwareCanvas on a SurfaceTexture's Surface needs a view or an ImageReader behind it, on a Mac outside a test run");
    ShadowNativeSurface.nHwuiSetSurface(renderer, surface);
  }

  @ForType(Surface.class)
  interface SurfaceReleaseReflector {
    @Direct
    void release();
  }

  @ForType(Surface.class)
  interface SurfaceCanvasReflector {
    @Direct
    Canvas lockCanvas(Rect dirty);

    @Direct
    void unlockCanvasAndPost(Canvas canvas);

    @Direct
    Canvas lockHardwareCanvas();

    @Direct
    Canvas lockHardwareWideColorGamutCanvas();
  }

  @ForType(Surface.class)
  interface SurfaceReflector {
    @Static
    @Direct
    void nativeDestroy(long handle);
  }
}
