package dev.apksim;

import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.hardware.display.DisplayManagerGlobal;
import android.hardware.display.IVirtualDisplayCallback;
import android.hardware.display.VirtualDisplay;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import dev.apksim.video.CanvasFrames;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Windows on a virtual display (DisplayManager.createVirtualDisplay: a Presentation, or Flutter's platform views in
 * their virtual display mode) are drawn into the display's Surface, as a device's compositor draws them, and are not
 * windows of the screen. Robolectric keeps one list of windows for every display, so Host showed such a window at the top
 * left of the screen, over the app, where it also took the touches meant for the app. Now {@link Host#rootViews} leaves
 * them out (the screen's frames, input, `nodes` and the like), and the main thread draws a virtual display's windows
 * after a loop turn that changed them: in a software Canvas over the display's next frame, through {@link CanvasFrames},
 * so it reaches an ImageReader or a TextureView as Java drawing into the Surface would. A display whose Surface has
 * another consumer (a MediaCodec encoder, a SurfaceView, none) is not drawn. Nothing here runs in a process that never
 * makes a virtual display.
 */
public final class VirtualDisplays {
  private VirtualDisplays() {}

  /** The virtual displays alive, by display id. */
  private static final Map<Integer, Entry> BY_ID = new ConcurrentHashMap<>();
  /** Whether any virtual display was made: until then no window is looked at. */
  static volatile boolean any;

  private static final class Entry {
    final VirtualDisplay display;
    /** What the last frame drew: the windows, bottom to top, and the Surface it went to. */
    List<View> drawn = List.of();
    Surface surface;
    /** That Surface's consumer is not one CanvasFrames draws for: nothing is tried again until the Surface changes. */
    boolean unconsumed;

    Entry(VirtualDisplay display) {
      this.display = display;
    }
  }

  static void created(VirtualDisplay vd) {
    Display d = vd.getDisplay();
    if (d == null) return;
    BY_ID.put(d.getDisplayId(), new Entry(vd));
    any = true;
  }

  static void released(VirtualDisplay vd) {
    Display d = vd.getDisplay();
    if (d != null) BY_ID.remove(d.getDisplayId());
  }

  /** Between tests: the displays a test left unreleased are not the next one's. */
  static void reset() {
    BY_ID.clear();
    any = false;
  }

  /**
   * The display a window is on: its ViewRootImpl's, which has it from the window's adding (the view itself has a display
   * only from its first traversal on).
   */
  private static int displayOf(View root) {
    if (root.getParent() instanceof android.view.ViewRootImpl vri) return vri.getDisplayId();
    Display d = root.getDisplay();
    return d == null ? Display.DEFAULT_DISPLAY : d.getDisplayId();
  }

  /** [added] without the windows of a virtual display; the list itself when there are none. */
  static List<View> onScreen(List<View> added) {
    List<View> out = null;
    for (int i = 0; i < added.size(); i++) {
      View v = added.get(i);
      boolean virtual = BY_ID.containsKey(displayOf(v));
      if (virtual && out == null) out = new ArrayList<>(added.subList(0, i));
      else if (!virtual && out != null) out.add(v);
    }
    return out == null ? added : out;
  }

  /** Draws each virtual display whose windows changed since its last frame (main thread, between loop turns). */
  static void draw(List<View> added) {
    displays:
    for (Map.Entry<Integer, Entry> m : BY_ID.entrySet()) {
      Entry e = m.getValue();
      Surface surface = e.display.getSurface();
      if (surface == null || !surface.isValid()) continue;
      if (surface == e.surface && e.unconsumed) continue;
      List<View> windows = new ArrayList<>();
      boolean dirty = surface != e.surface;
      for (View v : added) {
        if (displayOf(v) != m.getKey() || v.getVisibility() != View.VISIBLE) continue;
        // A window not laid out yet waits: the next turn's traversal gives it its size.
        if (v.getWidth() == 0 || v.isLayoutRequested()) continue displays;
        windows.add(v);
        dirty |= v.isDirty();
      }
      if (!dirty && windows.equals(e.drawn)) continue;
      Canvas canvas = CanvasFrames.lock(surface, null, false);
      e.surface = surface;
      e.unconsumed = canvas == null;
      if (canvas == null) continue;
      canvas.drawColor(0, PorterDuff.Mode.CLEAR);
      for (View v : windows) {
        int save = canvas.save();
        int[] at = new int[2];
        v.getLocationOnScreen(at);  // on its own display
        canvas.translate(at[0], at[1]);
        v.draw(canvas);
        canvas.restoreToCount(save);
      }
      CanvasFrames.post(surface, canvas);
      e.drawn = windows;
    }
  }

  /** Keeps the virtual displays an app makes, by display id. */
  @Implements(value = VirtualDisplay.class, isInAndroidSdk = false)
  public static class ShadowSimVirtualDisplay {
    @RealObject private VirtualDisplay real;

    @Implementation
    protected void __constructor__(DisplayManagerGlobal global, Display display, IVirtualDisplayCallback token, Surface surface) {
      Shadow.invokeConstructor(VirtualDisplay.class, real, ClassParameter.from(DisplayManagerGlobal.class, global),
          ClassParameter.from(Display.class, display), ClassParameter.from(IVirtualDisplayCallback.class, token),
          ClassParameter.from(Surface.class, surface));
      created(real);
    }

    @Implementation
    protected void release() {
      released(real);
      org.robolectric.util.reflector.Reflector.reflector(VirtualDisplayReflector.class, real).release();
    }
  }

  @org.robolectric.util.reflector.ForType(VirtualDisplay.class)
  interface VirtualDisplayReflector {
    @org.robolectric.util.reflector.Direct
    void release();
  }
}
