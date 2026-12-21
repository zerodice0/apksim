package dev.apksim.composeapp

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * apksim://nativewindow: one SurfaceView that native code draws into with ANativeWindow_lock, the top half red and the
 * bottom half green, as issue 899's app does, and a blue square of ordinary Views above it at the top left (the app's
 * frame is composed over the surface's, which scripts/nativewindow-check.py checks in `shot`). The native part runs in
 * surfaceCreated and again in surfaceChanged, and logs one line each time: "nativewindow: surfaceChanged 822x1782 buffer
 * 822x1782 stride 822 format 2". `?view=texture` draws into a TextureView's SurfaceTexture instead, from
 * onSurfaceTextureAvailable and onSurfaceTextureSizeChanged ("textureAvailable ...").
 * `?view=imagereader` has the native code draw into an ImageReader's Surface instead (no view), and logs what the reader
 * hands out: "imagereader halves ...", "imagereader latest ...", "imagereader held ...", "imagereader hardwarebuffer ...",
 * "hardwarebuffer wrap ...", and "imagereader done".
 */
class NativeWindowActivity : android.app.Activity(), SurfaceHolder.Callback {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = FrameLayout(this)
    root.setBackgroundColor(Color.BLACK)
    val shown: View
    if (intent?.data?.getQueryParameter("view") == "imagereader") {
      shown = TextView(this).apply { text = "ImageReader" }
      imageReaderChecks()
    } else if (intent?.data?.getQueryParameter("view") == "texture") {
      val texture = TextureView(this)
      texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) = paint("textureAvailable", Surface(st))
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = paint("textureSizeChanged", Surface(st))
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
          Log.i("nativewindow", "textureDestroyed")
          return true
        }
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
      }
      shown = texture
    } else {
      val surface = SurfaceView(this)
      surface.holder.addCallback(this)
      shown = surface
    }
    root.addView(shown, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    val marker = View(this)
    marker.setBackgroundColor(Color.BLUE)
    root.addView(marker, FrameLayout.LayoutParams(120, 120))
    setContentView(root)
  }

  override fun surfaceCreated(holder: SurfaceHolder) = paint("surfaceCreated", holder.surface)

  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = paint("surfaceChanged", holder.surface)

  override fun surfaceDestroyed(holder: SurfaceHolder) {
    Log.i("nativewindow", "surfaceDestroyed")
  }

  private fun paint(event: String, surface: Surface) {
    Log.i("nativewindow", "$event ${NativeWindowFixture.paint(surface)}")
  }

  private fun pixel(image: Image, x: Int, y: Int): String {
    val plane = image.planes[0]
    val at = y * plane.rowStride + x * plane.pixelStride
    return (0..3).joinToString(",") { (plane.buffer.get(at + it).toInt() and 255).toString() }
  }

  private fun hex(argb: Int) = "#%08x".format(argb)

  /**
   * The native code draws into an ImageReader's Surface and Java reads what the reader hands out. Four checks, one line each:
   * the halves (the pixels of the first Image), the latest of three solid frames (and the listener's calls), a producer that
   * is not held up by an app that keeps both of its Images (maxImages is 2), and the Image's HardwareBuffer both ways.
   */
  private fun imageReaderChecks() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 2)
    val heard = AtomicInteger()
    reader.setOnImageAvailableListener({ heard.incrementAndGet() }, Handler(Looper.getMainLooper()))
    thread(name = "imagereader-fixture") {
      try {
        val surface = reader.surface
        val drawn = NativeWindowFixture.paint(surface)
        val first = reader.acquireLatestImage()
        if (first == null) {
          Log.i("nativewindow", "imagereader halves: no image ($drawn)")
        } else {
          val plane = first.planes[0]
          Log.i("nativewindow", "imagereader halves ${first.width}x${first.height} format ${first.format} planes ${first.planes.size} " +
            "rowStride ${plane.rowStride} pixelStride ${plane.pixelStride} top=${pixel(first, 32, 12)} bottom=${pixel(first, 32, 36)} ($drawn)")
          first.close()
        }
        NativeWindowFixture.paintSolid(surface, 255, 0, 0)
        NativeWindowFixture.paintSolid(surface, 0, 0, 255)
        NativeWindowFixture.paintSolid(surface, 0, 255, 0)
        val latest = reader.acquireLatestImage()
        for (i in 0 until 100) { if (heard.get() >= 4) break; Thread.sleep(20) }
        Log.i("nativewindow", "imagereader latest ${latest?.let { pixel(it, 0, 0) }} listener=${heard.get()} again=${reader.acquireLatestImage()}")
        latest?.close()
        // The app keeps both Images: more frames must not wait for it, nor replace what it holds.
        NativeWindowFixture.paintSolid(surface, 1, 1, 1)
        val a = reader.acquireNextImage()
        NativeWindowFixture.paintSolid(surface, 2, 2, 2)
        val b = reader.acquireNextImage()
        val t0 = System.nanoTime()
        val posts = (0 until 5).map { NativeWindowFixture.paintSolid(surface, 9, 9, 9) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.i("nativewindow", "imagereader held ${a?.let { pixel(it, 0, 0) }} ${b?.let { pixel(it, 0, 0) }}: ${posts.count { it == "ok" }} of 5 posts ok in $ms ms")
        a?.close()
        b?.close()
        NativeWindowFixture.paintSolid(surface, 1, 2, 3)
        val last = reader.acquireLatestImage()
        val hardware = last?.hardwareBuffer
        Log.i("nativewindow", "imagereader hardwarebuffer ${hardware?.width}x${hardware?.height} image=${last?.let { pixel(it, 5, 5) }} " +
          "native=${hardware?.let { hex(NativeWindowFixture.hardwarePixel(it, 3, 2)) }}")
        hardware?.close()
        last?.close()
        val made = NativeWindowFixture.hardwareBuffer(10, 20, 30)
        val wrapped = made?.let { Bitmap.wrapHardwareBuffer(it, null) }
        val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
        Log.i("nativewindow", "hardwarebuffer wrap ${wrapped?.width}x${wrapped?.height} pixel=${copy?.let { hex(it.getPixel(3, 2)) }}")
        reader.close()
        Log.i("nativewindow", "imagereader done")
      } catch (t: Throwable) {
        Log.i("nativewindow", "imagereader failed: $t")
      }
    }
  }
}
