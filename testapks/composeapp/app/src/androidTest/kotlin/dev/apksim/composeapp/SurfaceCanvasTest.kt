package dev.apksim.composeapp

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Java code drawing into a Surface with lockCanvas or lockHardwareCanvas, as Flutter's Texture Layer platform views draw
 * an Android view into an ImageReader's Surface: the frame is the reader's next Image (RGBA planes, or for a PRIVATE
 * reader none, and a HardwareBuffer with the pixels), and acquireLatestImage stops when the queue is empty (it once
 * handed out Images forever). Drawn into a TextureView's SurfaceTexture, the frame is what the view shows.
 */
@RunWith(AndroidJUnit4::class)
class SurfaceCanvasTest {
  private fun halves(surface: Surface, hardware: Boolean, w: Int, h: Int) {
    val canvas = if (hardware) surface.lockHardwareCanvas() else surface.lockCanvas(null)
    val paint = Paint()
    paint.color = Color.RED
    canvas.drawRect(0f, 0f, w.toFloat(), h / 2f, paint)
    paint.color = Color.GREEN
    canvas.drawRect(0f, h / 2f, w.toFloat(), h.toFloat(), paint)
    surface.unlockCanvasAndPost(canvas)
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

  /**
   * A reader of a format apksim leaves to Robolectric still hears of each frame drawn into it (through Robolectric's HWUI:
   * its runtime has no software lockCanvas).
   */
  @Test
  fun aReaderOfAnotherFormatHearsOfTheFrame() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGB_565, 2)
    val heard = CountDownLatch(1)
    reader.setOnImageAvailableListener({ heard.countDown() }, android.os.Handler(android.os.Looper.getMainLooper()))
    try {
      halves(reader.surface, true, 64, 48)
      repeat(50) { if (heard.count > 0) { InstrumentationRegistry.getInstrumentation().waitForIdleSync(); Thread.sleep(10) } }
      assertTrue("onImageAvailable", heard.await(1, TimeUnit.SECONDS))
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

  /** The Mac only: apksim on Linux has no hardware buffers with pixels (no native windows). */
  @Test
  fun lockHardwareCanvasIntoAPrivateReaderGivesAHardwareBuffer() {
    assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Mac"))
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
  fun lockCanvasIntoATextureViewsSurfaceIsWhatItShows() {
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
        scenario.onActivity { halves(surface, false, 200, 100) }
        repeat(50) { if (updated.count > 0) { instrumentation.waitForIdleSync(); Thread.sleep(20) } }
        assertTrue("onSurfaceTextureUpdated", updated.await(1, TimeUnit.SECONDS))
        scenario.onActivity {
          val shown = view.getBitmap(200, 100)!!
          assertEquals("top", Color.RED, shown.getPixel(100, 10))
          assertEquals("bottom", Color.GREEN, shown.getPixel(100, 90))
        }
      } finally {
        surface.release()
      }
    }
  }
}
