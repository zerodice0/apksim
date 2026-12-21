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
 * An app that draws into an ImageReader's Surface with a hardware Canvas (Flutter's platform views do) gets its
 * OnImageAvailableListener called, in a test run as on a device. Robolectric's Surface announces the frame to its reader in
 * unlockCanvasAndPost, which apksim's own Surface shadow must not shadow away. (A software lockCanvas has no native
 * implementation in a test run, so there is no frame to announce.)
 */
@RunWith(AndroidJUnit4::class)
class ImageReaderCanvasTest {
  @Test fun aCanvasFrameMakesTheReadersListenerRun() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 2)
    val heard = AtomicInteger()
    reader.setOnImageAvailableListener({ heard.incrementAndGet() }, Handler(Looper.getMainLooper()))
    try {
      val surface = reader.surface
      val canvas = surface.lockHardwareCanvas()
      canvas.drawColor(Color.RED)
      surface.unlockCanvasAndPost(canvas)
      InstrumentationRegistry.getInstrumentation().waitForIdleSync()
      assertTrue("the listener was not called for the canvas frame", heard.get() >= 1)
    } finally {
      reader.close()
    }
  }
}
