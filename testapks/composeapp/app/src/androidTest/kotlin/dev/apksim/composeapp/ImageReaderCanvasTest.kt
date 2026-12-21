package dev.apksim.composeapp

import android.graphics.Color
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An app that draws into an ImageReader's Surface with a Canvas (Flutter's platform views do, with a hardware one) gets
 * its OnImageAvailableListener called, in a test run as on a device. A frame of an RGBA_8888 reader is apksim's own and
 * tells the reader itself (CanvasFrames); a reader of another format keeps Robolectric's Surface, which announces the
 * frame in its unlockCanvasAndPost, which apksim's own Surface shadow must not shadow away.
 */
@RunWith(AndroidJUnit4::class)
class ImageReaderCanvasTest {
  private fun listenerHearsOfAHardwareCanvasFrame(format: Int) {
    val reader = ImageReader.newInstance(64, 48, format, 2)
    val heard = AtomicInteger()
    reader.setOnImageAvailableListener({ heard.incrementAndGet() }, Handler(Looper.getMainLooper()))
    try {
      val surface = reader.surface
      val canvas = surface.lockHardwareCanvas()
      canvas.drawColor(Color.RED)
      surface.unlockCanvasAndPost(canvas)
      repeat(50) { if (heard.get() == 0) { InstrumentationRegistry.getInstrumentation().waitForIdleSync(); Thread.sleep(10) } }
      assertTrue("the listener was not called for the canvas frame", heard.get() >= 1)
    } finally {
      reader.close()
    }
  }

  @Test fun aCanvasFrameMakesTheReadersListenerRun() = listenerHearsOfAHardwareCanvasFrame(PixelFormat.RGBA_8888)

  @Test fun aReaderOfAnotherFormatHearsOfTheFrameToo() = listenerHearsOfAHardwareCanvasFrame(PixelFormat.RGB_565)
}
