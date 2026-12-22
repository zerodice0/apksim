package dev.apksim.replacedfixture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.opengl.GLSurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TabHost;
import android.widget.VideoView;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.function.BooleanSupplier;
import org.junit.Test;

/**
 * Each class made, used and finished in a test run, where a SurfaceView's surface comes up as on a device: its callbacks
 * hear surfaceCreated once, a GLSurfaceView's renderer is called on its GL thread at no more than the display's rate, and
 * that thread ends with the activity; a VideoView is prepared.
 */
@SuppressWarnings("deprecation")
public class ReplacedClassesTest {
  private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();

  @Test
  public void aGlSurfaceViewDrawsPacedAndItsThreadEnds() throws InterruptedException {
    GlActivity activity = (GlActivity) start(GlActivity.class);
    await(() -> activity.drawn.get() > 0, "the renderer was not called");
    int before = activity.drawn.get();
    long from = System.nanoTime();
    Thread.sleep(500);
    int frames = activity.drawn.get() - before;
    double seconds = (System.nanoTime() - from) / 1e9;
    // 120 frames a second at most: a spinning thread draws thousands.
    assertTrue(frames + " frames in " + seconds + " s", frames > 0 && frames / seconds < 150);
    instrumentation.runOnMainSync(() -> {
      assertEquals("surfaceCreated", 1, activity.surfacesCreated.get());
      assertEquals("surfaceChanged", 1, activity.surfacesChanged.get());
      assertEquals("onSurfaceCreated", 1, activity.renderersCreated.get());
      GLSurfaceView view = find(activity, GLSurfaceView.class);
      view.onPause();  // waits for the GL thread
      view.onResume();
    });
    Thread gl = activity.glThread;
    finish(activity);
    gl.join(10_000);
    assertFalse("the GL thread is still running", gl.isAlive());
  }

  @Test
  public void aVideoViewIsPreparedAndGoes() {
    VideoActivity activity = (VideoActivity) start(VideoActivity.class);
    await(() -> activity.prepared.get() > 0, "the VideoView was not prepared");
    instrumentation.runOnMainSync(() -> {
      assertEquals("surfaceCreated", 1, activity.surfacesCreated.get());
      assertEquals("surfaceChanged", 1, activity.surfacesChanged.get());
      assertEquals("prepared", 1, activity.prepared.get());
      assertEquals(3000, activity.view.getDuration());
      activity.view.stopPlayback();
    });
    finish(activity);
  }

  @Test
  public void aTabActivityShowsItsTabs() {
    TabsActivity activity = (TabsActivity) start(TabsActivity.class);
    instrumentation.runOnMainSync(() -> {
      TabHost host = activity.getTabHost();
      assertTrue(host.isAttachedToWindow());
      assertEquals(3, activity.getTabWidget().getTabCount());
      host.setCurrentTabByTag("two");
      assertTrue(host.getCurrentView() instanceof android.widget.TextView);
      host.setCurrentTabByTag("child");
      assertEquals(Child.class, activity.getCurrentActivity().getClass());
    });
    finish(activity);
  }

  private Activity start(Class<? extends Activity> type) {
    Intent intent = new Intent(instrumentation.getTargetContext(), type);
    return instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("stay", true));
  }

  private void finish(Activity activity) {
    instrumentation.runOnMainSync(activity::finish);
    instrumentation.waitForIdleSync();
    assertTrue(activity.isFinishing());
    assertTrue(activity.isDestroyed());
  }

  /** Waits up to 10 s of real time for [done], letting the main thread run. */
  private void await(BooleanSupplier done, String message) {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!done.getAsBoolean() && System.nanoTime() < deadline) {
      instrumentation.waitForIdleSync();
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }
    assertTrue(message, done.getAsBoolean());
  }

  private static <T extends View> T find(Activity activity, Class<T> type) {
    T found = find(activity.getWindow().getDecorView(), type);
    assertNotNull(found);
    return found;
  }

  private static <T extends View> T find(View view, Class<T> type) {
    if (type.isInstance(view)) return type.cast(view);
    if (!(view instanceof ViewGroup)) return null;
    ViewGroup group = (ViewGroup) view;
    for (int i = 0; i < group.getChildCount(); i++) {
      T found = find(group.getChildAt(i), type);
      if (found != null) return found;
    }
    return null;
  }
}
