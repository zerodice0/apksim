package dev.apksim.replacedfixture;

import android.app.Activity;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.view.SurfaceHolder;
import java.util.concurrent.atomic.AtomicInteger;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * A GLSurfaceView that draws all the time, is paused and resumed as an activity does, and then removed. With the extra
 * {@code stay} it keeps drawing until it is finished, and the test APK reads what it counted.
 */
public class GlActivity extends Activity implements GLSurfaceView.Renderer, SurfaceHolder.Callback {
  final AtomicInteger surfacesCreated = new AtomicInteger();
  final AtomicInteger surfacesChanged = new AtomicInteger();
  final AtomicInteger renderersCreated = new AtomicInteger();
  final AtomicInteger drawn = new AtomicInteger();
  volatile Thread glThread;
  private GLSurfaceView view;
  private boolean resumedOnce;
  private int frames;
  private long first;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    view = new GLSurfaceView(this);
    view.setEGLContextClientVersion(2);
    view.setRenderer(this);
    view.getHolder().addCallback(this);
    setContentView(view);
    Say.line("GLSurfaceView made");
  }

  @Override
  public void surfaceCreated(SurfaceHolder holder) {
    surfacesCreated.incrementAndGet();
  }

  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    surfacesChanged.incrementAndGet();
  }

  @Override public void surfaceDestroyed(SurfaceHolder holder) {}

  @Override
  public void onSurfaceCreated(GL10 gl, EGLConfig config) {
    renderersCreated.incrementAndGet();
    glThread = Thread.currentThread();
    Say.line("onSurfaceCreated on " + (Thread.currentThread() == getMainLooper().getThread() ? "the main thread" : "a GL thread"));
    android.util.Log.i("replacedversion", String.valueOf(GLES20.glGetString(GLES20.GL_VERSION)));
    // The renderer's GL10, with a real GL behind it or the stand-in: a version and a largest texture either way.
    String version = gl.glGetString(GL10.GL_VERSION);
    int[] max = new int[1];
    gl.glGetIntegerv(GL10.GL_MAX_TEXTURE_SIZE, max, 0);
    java.nio.IntBuffer buffer = java.nio.IntBuffer.allocate(1);
    gl.glGetIntegerv(GL10.GL_MAX_TEXTURE_SIZE, buffer);
    Say.line("GL10 answers " + (version != null && version.startsWith("OpenGL ES") && max[0] > 0 && buffer.get(0) > 0
        && gl instanceof javax.microedition.khronos.opengles.GL11ExtensionPack));
  }

  @Override
  public void onSurfaceChanged(GL10 gl, int width, int height) {
    Say.line("onSurfaceChanged to the view's size " + (width == view.getWidth() && height == view.getHeight() && width > 0));
    frames = 0;
  }

  @Override
  public void onDrawFrame(GL10 gl) {
    GLES20.glClearColor(0f, 1f, 0f, 1f);
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    drawn.incrementAndGet();
    frames++;
    if (frames == 1) first = System.nanoTime();  // real time: an instance's SystemClock moves with its main loop
    if (frames != 61 || getIntent().getBooleanExtra("stay", false)) return;
    long ms = (System.nanoTime() - first) / 1_000_000;
    // eglSwapBuffers waits for the display: 60 frames are 500 ms at 120 Hz and 1000 at 60, never a spinning thread's 1 ms.
    Say.line("60 frames paced by the display " + (ms >= 400 && ms < 20000) + (ms >= 400 && ms < 20000 ? "" : ": " + ms + " ms"));
    runOnUiThread(this::next);
  }

  private void next() {
    if (!resumedOnce) {
      resumedOnce = true;
      view.onPause();  // returns once the GL thread has stopped
      Say.line("paused");  // before onResume, which lets the GL thread speak at once
      view.onResume();
      return;
    }
    setContentView(new android.view.View(this));
    Say.line("removed");
    finishAndRemoveTask();
  }
}
