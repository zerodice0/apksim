package dev.apksim.composeapp

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.KeyEvent
import android.view.View
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * apksim://frames: a thread of its own asks for every next frame, as a game or Flutter engine does. About half a
 * millisecond or 3 ms after a frame's callback it posts to the main thread a message that calls
 * Choreographer.postFrameCallback, and once a second the page logs "frames: N a second". Nothing is drawn, so the frames
 * must come at the display's rate, one for each of its vsyncs, and not between them (scripts/frame-request-check.py).
 * `?key=1` asks for nothing by itself: a key posts a message that asks for a frame, the page logs "frames: key answered
 * after N ms" when it runs, and draws a few frames more. `?every=1`: the thread changes the view's colour every 42 to
 * 54 ms instead, as a screen that a worker updates a few times a second, with the app still in between.
 */
class FrameRequestActivity : Activity(), Choreographer.FrameCallback {
  private val handler = Handler(Looper.getMainLooper())
  private val next = Semaphore(0)
  private var requests: Thread? = null
  private var frames = 0
  private var since = 0L
  private lateinit var view: View

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    view = View(this)
    view.setBackgroundColor(Color.DKGRAY)
    setContentView(view)
    if (intent?.data?.getQueryParameter("key") == "1") return
    if (intent?.data?.getQueryParameter("every") == "1") {
      requests = thread(name = "frame-updates") { updateNowAndThen() }
      return
    }
    requests = thread(name = "frame-requests") {
      var soon = false
      try {
        while (true) {
          next.acquire()
          soon = !soon
          LockSupport.parkNanos(if (soon) 500_000 else 3_000_000)
          handler.post { Choreographer.getInstance().postFrameCallback(this) }
        }
      } catch (e: InterruptedException) {
        // the activity is gone
      }
    }
    since = System.nanoTime()
    next.release()
  }

  private fun updateNowAndThen() {
    var n = 0
    try {
      while (true) {
        Thread.sleep(42L + n++ * 5 % 13)
        val color = if (n % 2 == 0) Color.GRAY else Color.DKGRAY
        handler.post { view.setBackgroundColor(color) }
      }
    } catch (e: InterruptedException) {
      // the activity is gone
    }
  }

  override fun doFrame(frameTimeNanos: Long) {
    frames++
    val now = System.nanoTime()
    if (now - since >= 1_000_000_000) {
      Log.i("frames", "${frames * 1_000_000_000L / (now - since)} a second")
      frames = 0
      since = now
    }
    next.release()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (requests != null || event.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
    if (event.action == KeyEvent.ACTION_DOWN) {
      val asked = System.nanoTime()
      handler.post {
        Choreographer.getInstance().postFrameCallback {
          Log.i("frames", "key answered after ${(System.nanoTime() - asked) / 1_000_000} ms")
          draw(8)
        }
      }
    }
    return true
  }

  /** [count] frames drawn, after which apksim no longer counts the key as recent input. */
  private fun draw(count: Int) {
    if (count == 0) return
    view.setBackgroundColor(if (count % 2 == 0) Color.GRAY else Color.DKGRAY)
    Choreographer.getInstance().postFrameCallback { draw(count - 1) }
  }

  override fun onDestroy() {
    requests?.interrupt()
    super.onDestroy()
  }
}
