package dev.apksim.composeapp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Java code drawing into a Surface with lockCanvas or lockHardwareCanvas, as Flutter's Texture Layer platform views draw
 * an Android view into an ImageReader's Surface: the frame is the reader's next Image (RGBA planes, or for a PRIVATE
 * reader none, and a HardwareBuffer with the pixels), and acquireLatestImage stops when the queue is empty (it once
 * handed out Images forever). Drawn into a TextureView's SurfaceTexture, the frame is what the view shows, and in a test
 * run a frame drawn into a SurfaceView's holder is too.
 */
@RunWith(AndroidJUnit4::class)
class SurfaceCanvasTest {
  private fun halves(surface: Surface, hardware: Boolean, w: Int, h: Int) {
    val canvas = if (hardware) surface.lockHardwareCanvas() else surface.lockCanvas(null)
    halves(canvas, w, h)
    surface.unlockCanvasAndPost(canvas)
  }

  private fun halves(canvas: Canvas, w: Int, h: Int) {
    val paint = Paint()
    paint.color = Color.RED
    canvas.drawRect(0f, 0f, w.toFloat(), h / 2f, paint)
    paint.color = Color.GREEN
    canvas.drawRect(0f, h / 2f, w.toFloat(), h.toFloat(), paint)
  }

  /**
   * A SurfaceView's callback, added before the view is attached as apps do, hears surfaceCreated and surfaceChanged once;
   * its holder's canvases are what the view draws; hiding the view or stopping the activity takes the surface down, and
   * showing it again brings a new one. Reads the view's own drawing, which a device's SurfaceView does not have.
   */
  @Test
  fun aSurfaceViewsHolderCallsBackOnceAndShowsWhatItsCanvasDrew() {
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      val events = Collections.synchronizedList(mutableListOf<String>())
      lateinit var view: SurfaceView
      scenario.onActivity { activity ->
        view = SurfaceView(activity)
        view.holder.addCallback(object : SurfaceHolder.Callback {
          override fun surfaceCreated(holder: SurfaceHolder) {
            events += "created"
          }

          override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            events += "changed ${width}x$height"
          }

          override fun surfaceDestroyed(holder: SurfaceHolder) {
            events += "destroyed"
          }
        })
        activity.addContentView(view, FrameLayout.LayoutParams(200, 100))
        // The activity's onStop comes after its surfaces are gone, as on a device.
        activity.application.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
          override fun onActivityStopped(a: android.app.Activity) {
            if (a === activity) events += "onStop"
          }

          override fun onActivityCreated(a: android.app.Activity, state: android.os.Bundle?) {}
          override fun onActivityStarted(a: android.app.Activity) {}
          override fun onActivityResumed(a: android.app.Activity) {}
          override fun onActivityPaused(a: android.app.Activity) {}
          override fun onActivitySaveInstanceState(a: android.app.Activity, state: android.os.Bundle) {}
          override fun onActivityDestroyed(a: android.app.Activity) {}
        })
      }
      fun expect(step: String, vararg expected: String) {
        repeat(50) { if (events.size < expected.size) { instrumentation.waitForIdleSync(); Thread.sleep(20) } }
        instrumentation.waitForIdleSync()
        assertEquals(step, expected.toList(), events.toList())
        events.clear()
      }

      fun assertShows() = scenario.onActivity {
        val shown = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(shown))
        assertEquals("top", Color.RED, shown.getPixel(100, 10))
        assertEquals("bottom", Color.GREEN, shown.getPixel(100, 90))
      }
      expect("added", "created", "changed 200x100")
      scenario.onActivity { halves(view.holder.surface, false, 200, 100) }
      assertShows()
      scenario.onActivity {
        val canvas = view.holder.lockHardwareCanvas()
        halves(canvas, 200, 100)
        view.holder.unlockCanvasAndPost(canvas)
      }
      assertShows()

      scenario.onActivity { view.visibility = View.GONE }
      expect("GONE", "destroyed")
      scenario.onActivity {
        val start = System.nanoTime()
        assertNull(view.holder.lockCanvas())
        assertNull(view.holder.lockCanvas())
        assertTrue("null locks are not paced", System.nanoTime() - start >= 90_000_000L)
      }
      scenario.onActivity { view.visibility = View.VISIBLE }
      expect("VISIBLE", "created", "changed 200x100")

      scenario.moveToState(Lifecycle.State.CREATED)
      expect("stopped", "destroyed", "onStop")
      scenario.moveToState(Lifecycle.State.RESUMED)
      expect("resumed", "created", "changed 200x100")

      // A second view with the same callback: a parent that is INVISIBLE from the start does not keep its surface away.
      scenario.onActivity { activity ->
        val parent = FrameLayout(activity)
        parent.visibility = View.INVISIBLE
        val inside = SurfaceView(activity)
        inside.holder.addCallback(object : SurfaceHolder.Callback {
          override fun surfaceCreated(holder: SurfaceHolder) {
            events += "inside created"
          }

          override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            events += "inside changed ${width}x$height"
          }

          override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        parent.addView(inside, FrameLayout.LayoutParams(60, 40))
        activity.addContentView(parent, FrameLayout.LayoutParams(60, 40))
      }
      expect("inside an INVISIBLE parent", "inside created", "inside changed 60x40")
    }
  }

  /** A dialog's SurfaceView loses its surface before the activity's onStop too: a device stops all of its windows. */
  @Test
  fun aDialogsSurfaceGoesBeforeOnStop() {
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      val events = Collections.synchronizedList(mutableListOf<String>())
      lateinit var dialog: android.app.Dialog
      scenario.onActivity { activity ->
        val view = SurfaceView(activity)
        view.holder.addCallback(object : SurfaceHolder.Callback {
          override fun surfaceCreated(holder: SurfaceHolder) {
            events += "created"
          }

          override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

          override fun surfaceDestroyed(holder: SurfaceHolder) {
            events += "destroyed"
          }
        })
        dialog = android.app.Dialog(activity)
        dialog.setContentView(view, android.view.ViewGroup.LayoutParams(200, 100))
        dialog.show()
        activity.application.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
          override fun onActivityStopped(a: android.app.Activity) {
            if (a === activity) events += "onStop"
          }

          override fun onActivityCreated(a: android.app.Activity, state: android.os.Bundle?) {}
          override fun onActivityStarted(a: android.app.Activity) {}
          override fun onActivityResumed(a: android.app.Activity) {}
          override fun onActivityPaused(a: android.app.Activity) {}
          override fun onActivitySaveInstanceState(a: android.app.Activity, state: android.os.Bundle) {}
          override fun onActivityDestroyed(a: android.app.Activity) {}
        })
      }
      repeat(50) { if (events.isEmpty()) { instrumentation.waitForIdleSync(); Thread.sleep(20) } }
      assertEquals("shown", listOf("created"), events.toList())
      events.clear()
      scenario.moveToState(Lifecycle.State.CREATED)
      assertEquals("stopped", listOf("destroyed", "onStop"), events.toList())
      scenario.moveToState(Lifecycle.State.RESUMED)
      scenario.onActivity { dialog.dismiss() }
    }
  }

  @Test
  fun lockCanvasIntoAnImageReaderIsItsNextImage() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 3)
    try {
      halves(reader.surface, false, 64, 48)
      halves(reader.surface, false, 64, 48)
      val image = reader.acquireLatestImage()
      assertNotNull("no frame reached the ImageReader", image)
      image!!.use {
        val plane = it.planes[0]
        for ((y, color) in listOf(0 to listOf(255, 0, 0, 255), 47 to listOf(0, 255, 0, 255))) {
          val at = y * plane.rowStride + 32 * plane.pixelStride
          assertEquals("row $y, R G B A", color, (0 until 4).map { k -> plane.buffer.get(at + k).toInt() and 0xff })
        }
        assertNull("the latest of two frames leaves none queued", reader.acquireNextImage())
      }
    } finally {
      reader.close()
    }
  }

  /** As on a device: a released Surface gives no canvas, and a second lockHardwareCanvas is refused. */
  @Test
  fun aReleasedOrLockedSurfaceIsRefused() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 2)
    try {
      val surface = reader.surface
      val canvas = surface.lockHardwareCanvas()
      assertTrue(runCatching { surface.lockHardwareCanvas() }.exceptionOrNull() is IllegalStateException)
      surface.unlockCanvasAndPost(canvas)
      surface.release()
      assertTrue(runCatching { surface.lockCanvas(null) }.exceptionOrNull() is IllegalStateException)
    } finally {
      reader.close()
    }
  }

  @Test
  fun lockHardwareCanvasIntoAPrivateReaderGivesAHardwareBuffer() {
    val reader = ImageReader.newInstance(64, 48, ImageFormat.PRIVATE, 2, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
    try {
      halves(reader.surface, true, 64, 48)
      val image = reader.acquireLatestImage()
      assertNotNull("no frame reached the ImageReader", image)
      image!!.use {
        assertEquals("a PRIVATE Image has no planes", 0, it.planes.size)
        val buffer = it.hardwareBuffer!!
        val bitmap = Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB))!!.copy(Bitmap.Config.ARGB_8888, false)
        buffer.close()
        assertEquals("top", Color.RED, bitmap.getPixel(32, 4))
        assertEquals("bottom", Color.GREEN, bitmap.getPixel(32, 44))
      }
    } finally {
      reader.close()
    }
  }

  @Test
  fun lockCanvasIntoATextureViewsSurfaceIsWhatItShows() = intoATextureView({ surface -> halves(surface, false, 200, 100) }) { shown ->
    assertEquals("top", Color.RED, shown.getPixel(100, 10))
    assertEquals("bottom", Color.GREEN, shown.getPixel(100, 90))
  }

  // Native code drawing into a TextureView's SurfaceTexture through ANativeWindow_lock: the window's buffer is B, G, R, A
  // and the view's picture a Bitmap, whose byte order is Skia's (the Linux image's showed red as blue when the copy
  // assumed the host's order).
  @Test
  fun nativeCodeDrawingIntoATextureViewKeepsItsColours() = intoATextureView({ surface ->
    assertEquals("ok", NativeWindowFixture.paintSolid(surface, 255, 0, 0))
  }) { shown ->
    assertEquals(Color.RED, shown.getPixel(100, 50))
  }

  /** A 200 x 100 TextureView in the test app's activity: [draw] into its SurfaceTexture's Surface, then [check] what it shows. */
  private fun intoATextureView(draw: (Surface) -> Unit, check: (android.graphics.Bitmap) -> Unit) {
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      val available = CountDownLatch(1)
      val updated = CountDownLatch(1)
      lateinit var view: TextureView
      var texture: SurfaceTexture? = null
      scenario.onActivity { activity ->
        view = TextureView(activity)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
          override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            texture = st
            available.countDown()
          }

          override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

          override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true

          override fun onSurfaceTextureUpdated(st: SurfaceTexture) = updated.countDown()
        }
        activity.addContentView(view, FrameLayout.LayoutParams(200, 100))
      }
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      repeat(50) { if (available.count > 0) { instrumentation.waitForIdleSync(); Thread.sleep(20) } }
      assertTrue("the TextureView's SurfaceTexture", available.await(1, TimeUnit.SECONDS))
      val surface = Surface(texture)
      try {
        scenario.onActivity { draw(surface) }
        repeat(50) { if (updated.count > 0) { instrumentation.waitForIdleSync(); Thread.sleep(20) } }
        assertTrue("onSurfaceTextureUpdated", updated.await(1, TimeUnit.SECONDS))
        scenario.onActivity { check(view.getBitmap(200, 100)!!) }
      } finally {
        surface.release()
      }
    }
  }
}
