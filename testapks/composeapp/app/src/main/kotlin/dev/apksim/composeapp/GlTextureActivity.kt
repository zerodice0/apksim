package dev.apksim.composeapp

import android.app.Activity
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import javax.microedition.khronos.egl.EGLConfig as EGLConfig10
import javax.microedition.khronos.opengles.GL10

/**
 * apksim://gltexture: a TextureView that a thread of the app's own draws into with EGL14 and OpenGL ES 2: a window surface
 * over the view's SurfaceTexture, cleared to (0, 0.8, 0) and swapped; after 60 frames the view's getBitmap() centre pixel
 * goes to the log ("gltexture: center #ff00cc00"). Issue 900's app, which showed nothing. `?view=surface` draws the same
 * green into a GLSurfaceView, whose window surface comes from its SurfaceHolder (EGL10 underneath). Needs `--gles on`:
 * scripts/nativewindow-check.py checks both in `shot`.
 */
class GlTextureActivity : Activity() {
  @Volatile private var running = false
  private var renderer: Thread? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = FrameLayout(this)
    root.setBackgroundColor(Color.BLACK)
    val shown: View
    if (intent?.data?.getQueryParameter("view") == "surface") {
      val view = GLSurfaceView(this)
      view.setEGLContextClientVersion(2)
      view.setRenderer(object : GLSurfaceView.Renderer {
        private var frames = 0

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig10?) {
          Log.i("gltexture", "surfaceCreated")
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
          Log.i("gltexture", "surfaceChanged ${width}x$height")
        }

        override fun onDrawFrame(gl: GL10?) {
          GLES20.glClearColor(0f, 0.8f, 0f, 1f)
          GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
          if (++frames == 60) Log.i("gltexture", "surface 60 frames drawn")
        }
      })
      shown = view
    } else {
      val texture = TextureView(this)
      texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
          Log.i("gltexture", "textureAvailable ${width}x$height")
          running = true
          renderer = Thread({ render(texture, st) }, "gltexture-render").also { it.start() }
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
          running = false
          renderer?.join(2000)
          Log.i("gltexture", "textureDestroyed")
          return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
      }
      shown = texture
    }
    root.addView(shown, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    setContentView(root)
  }

  private fun render(view: TextureView, st: SurfaceTexture) {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val version = IntArray(2)
    EGL14.eglInitialize(display, version, 0, version, 1)
    val configs = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    val attributes = intArrayOf(
      EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
      EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE,
    )
    EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
    val context: EGLContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
    val surface: EGLSurface = EGL14.eglCreateWindowSurface(display, configs[0], st, intArrayOf(EGL14.EGL_NONE), 0)
    EGL14.eglMakeCurrent(display, surface, surface, context)
    var frames = 0
    while (running) {
      GLES20.glClearColor(0f, 0.8f, 0f, 1f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
      EGL14.eglSwapBuffers(display, surface)
      if (++frames == 60) {
        view.post {
          val bitmap = view.bitmap
          Log.i("gltexture", "center " + if (bitmap == null) "no bitmap" else "#%08x".format(bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)))
        }
      }
      Thread.sleep(8)
    }
    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    EGL14.eglDestroySurface(display, surface)
    EGL14.eglDestroyContext(display, context)
    EGL14.eglTerminate(display)
  }
}
