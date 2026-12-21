package dev.apksim.composeapp

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout

/**
 * apksim://nativewindow: one SurfaceView that native code draws into with ANativeWindow_lock, the top half red and the
 * bottom half green, as issue 899's app does, and a blue square of ordinary Views above it at the top left (the app's
 * frame is composed over the surface's, which scripts/nativewindow-check.py checks in `shot`). The native part runs in
 * surfaceCreated and again in surfaceChanged, and logs one line each time: "nativewindow: surfaceChanged 822x1782 buffer
 * 822x1782 stride 822 format 2". `?view=texture` draws into a TextureView's SurfaceTexture instead, from
 * onSurfaceTextureAvailable and onSurfaceTextureSizeChanged ("textureAvailable ...").
 */
class NativeWindowActivity : android.app.Activity(), SurfaceHolder.Callback {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = FrameLayout(this)
    root.setBackgroundColor(Color.BLACK)
    val shown: View
    if (intent?.data?.getQueryParameter("view") == "texture") {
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
}
