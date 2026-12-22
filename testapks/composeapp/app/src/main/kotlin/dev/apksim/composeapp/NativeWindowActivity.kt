package dev.apksim.composeapp

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.PopupWindow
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
 * `&parent=invisible` puts the SurfaceView inside an INVISIBLE FrameLayout, which a tap on the blue square shows.
 * `&ontop=1` asks for the SurfaceView above the window (setZOrderOnTop), where it covers the blue square; a tap there
 * then shows a Dialog with a yellow square in the middle of the screen, and with `&ontop=popup` a PopupWindow of the
 * same, which dims nothing; with `&ontop=hide` the SurfaceView is inside a FrameLayout, over a second SurfaceView (below
 * the window, all yellow), and a tap hides the FrameLayout (GONE) and shows it again.
 * `&toggle=1` starts below the window and a tap on the blue square switches setZOrderOnTop on
 * and off while the surface is up; `&toggle=order` does the same with setCompositionOrder(0) and (-2).
 * `?view=imagereader` has the native code draw into an ImageReader's Surface instead (no view), and logs what the reader
 * hands out: "imagereader halves ...", "imagereader latest ...", "imagereader held ...", "imagereader hardwarebuffer ...",
 * "hardwarebuffer wrap ...", and "imagereader done".
 * `&draw=canvas` has the app draw with Java instead (SurfaceHolder.lockCanvas for the SurfaceView, Surface.lockCanvas for the
 * TextureView's and the ImageReader's Surface): the same red top and green bottom, and a line "canvas <event> ..." with the
 * canvas size, the dirty rectangle after the lock, its density (0, as a Surface's) and what a second lock of the same Surface does ("canvas imagereader ..."
 * has the first Image's pixels). `&draw=hardware` with `?view=imagereader` draws into the reader with a hardware Canvas
 * (Surface.lockHardwareCanvas, which Flutter's platform views use) and logs whether it worked and what the reader heard.
 */
class NativeWindowActivity : android.app.Activity(), SurfaceHolder.Callback {
  private var canvasDraw = false
  private var hardwareDraw = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    canvasDraw = intent?.data?.getQueryParameter("draw") == "canvas"
    hardwareDraw = intent?.data?.getQueryParameter("draw") == "hardware"
    val root = FrameLayout(this)
    root.setBackgroundColor(Color.BLACK)
    val shown: View
    if (intent?.data?.getQueryParameter("view") == "imagereader") {
      shown = TextView(this).apply { text = "ImageReader" }
      if (canvasDraw) imageReaderCanvas() else if (hardwareDraw) imageReaderHardware() else imageReaderChecks()
    } else if (intent?.data?.getQueryParameter("view") == "texture") {
      val texture = TextureView(this)
      texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) = paintTexture("textureAvailable", st)
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = paintTexture("textureSizeChanged", st)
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
      if (intent?.data?.getQueryParameter("ontop") != null) surface.setZOrderOnTop(true)
      shown = surface
    }
    val marker = View(this)
    marker.setBackgroundColor(Color.BLUE)
    switchesOnTap(marker, shown)
    if (intent?.data?.getQueryParameter("ontop") == "hide") {
      val below = SurfaceView(this)
      below.holder.addCallback(object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {}
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
          Log.i("nativewindow", "below ${NativeWindowFixture.paintSolid(holder.surface, 255, 255, 0)}")
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {}
      })
      root.addView(below)
      val parent = FrameLayout(this)
      parent.addView(shown)
      root.addView(parent)
      marker.setOnClickListener { parent.visibility = if (parent.visibility == View.GONE) View.VISIBLE else View.GONE }
    } else if (intent?.data?.getQueryParameter("parent") == "invisible") {
      val parent = FrameLayout(this)
      parent.visibility = View.INVISIBLE
      parent.addView(shown)
      root.addView(parent)
      marker.setOnClickListener { parent.visibility = View.VISIBLE }
    } else {
      root.addView(shown, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }
    root.addView(marker, FrameLayout.LayoutParams(120, 120))
    setContentView(root)
  }

  /** What a tap on the blue square does under `&ontop` and `&toggle`. */
  private fun switchesOnTap(marker: View, shown: View) {
    val ontop = intent?.data?.getQueryParameter("ontop")
    val toggle = intent?.data?.getQueryParameter("toggle")
    val yellow = { View(this).apply { setBackgroundColor(Color.YELLOW) } }
    if (ontop == "1") {
      marker.setOnClickListener {
        Dialog(this).apply { setContentView(yellow(), ViewGroup.LayoutParams(400, 400)) }.show()
      }
    } else if (ontop == "popup") {
      marker.setOnClickListener { PopupWindow(yellow(), 400, 400, true).showAtLocation(marker, Gravity.CENTER, 0, 0) }
    } else if (toggle != null) {
      var above = false
      marker.setOnClickListener {
        above = !above
        val surface = shown as SurfaceView
        if (toggle != "order") surface.setZOrderOnTop(above)
        else if (Build.VERSION.SDK_INT >= 36) surface.compositionOrder = if (above) 0 else -2
      }
    }
  }

  override fun surfaceCreated(holder: SurfaceHolder) = paint("surfaceCreated", holder.surface, holder)

  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = paint("surfaceChanged", holder.surface, holder)

  override fun surfaceDestroyed(holder: SurfaceHolder) {
    Log.i("nativewindow", "surfaceDestroyed")
  }

  private fun paint(event: String, surface: Surface, holder: SurfaceHolder? = null) {
    if (canvasDraw) Log.i("nativewindow", "canvas $event ${canvasPaint(surface, holder)}")
    else Log.i("nativewindow", "$event ${NativeWindowFixture.paint(surface)}")
  }

  private fun paintTexture(event: String, st: SurfaceTexture) {
    val surface = Surface(st)
    paint(event, surface)
    if (canvasDraw) surface.release()  // what the Canvas path keeps for the Surface is freed with it
  }

  /** Red above and green below, drawn with a Canvas; what the lock gave, and what a second lock of the Surface did. */
  private fun canvasPaint(surface: Surface, holder: SurfaceHolder?): String {
    val dirty = Rect(10, 10, 20, 20)
    val canvas = (if (holder != null) holder.lockCanvas(dirty) else surface.lockCanvas(dirty)) ?: return "no canvas"
    val w = canvas.width.toFloat()
    val h = canvas.height.toFloat()
    canvas.drawRect(0f, 0f, w, h / 2, Paint().apply { color = Color.RED })
    canvas.drawRect(0f, h / 2, w, h, Paint().apply { color = Color.GREEN })
    val second = try {
      surface.lockCanvas(null)
      "no exception"
    } catch (e: IllegalArgumentException) {
      "IllegalArgumentException"
    }
    if (holder != null) holder.unlockCanvasAndPost(canvas) else surface.unlockCanvasAndPost(canvas)
    return "${w.toInt()}x${h.toInt()} dirty=${dirty.toShortString()} density=${canvas.density} second=$second"
  }

  /** The Image an ImageReader hands out after a Canvas drew into its Surface (no view): red above and green below. */
  private fun imageReaderCanvas() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 2)
    thread(name = "imagereader-canvas-fixture") {
      try {
        val drawn = canvasPaint(reader.surface, null)
        val image = reader.acquireLatestImage()
        Log.i("nativewindow", "canvas imagereader $drawn top=${image?.let { pixel(it, 32, 12) }} bottom=${image?.let { pixel(it, 32, 36) }}")
        image?.close()
        reader.close()
        Log.i("nativewindow", "canvas imagereader done")
      } catch (t: Throwable) {
        Log.i("nativewindow", "canvas imagereader failed: $t")
      }
    }
  }

  /** A hardware Canvas into an ImageReader's Surface: whether the lock, the draw and the post work, and what the reader heard. */
  private fun imageReaderHardware() {
    val reader = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 2)
    val heard = AtomicInteger()
    reader.setOnImageAvailableListener({ heard.incrementAndGet() }, Handler(Looper.getMainLooper()))
    thread(name = "imagereader-hardware-fixture") {
      try {
        val canvas = reader.surface.lockHardwareCanvas()
        canvas.drawColor(Color.RED)
        reader.surface.unlockCanvasAndPost(canvas)
        for (i in 0 until 50) { if (heard.get() >= 1) break; Thread.sleep(20) }
        Log.i("nativewindow", "hardware imagereader drew listener=${heard.get()}")
        reader.close()
      } catch (t: Throwable) {
        Log.i("nativewindow", "hardware imagereader failed: $t")
      }
    }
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
