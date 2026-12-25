package dev.apksim.composeapp

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig as EGLConfig10
import javax.microedition.khronos.egl.EGLContext as EGLContext10
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Offscreen GLES 2, as a 3D viewer's device test renders: a pbuffer, a shader program, one triangle, read back with
 * glReadPixels. On apksim this reaches a real GLES (ANGLE on a Mac, Mesa on Linux), not Robolectric's stand-ins.
 */
@RunWith(AndroidJUnit4::class)
class GlesTest {
  @Test
  fun drawsATriangleIntoAPbuffer() {
    val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    assertNotEquals(EGL14.EGL_NO_DISPLAY, dpy)
    val version = IntArray(2)
    assertTrue("eglInitialize: ${EGL14.eglGetError()}", EGL14.eglInitialize(dpy, version, 0, version, 1))
    try {
      val configs = arrayOfNulls<EGLConfig>(1)
      val count = IntArray(1)
      val attribs = intArrayOf(
        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE)
      assertTrue(EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, count, 0))
      assertEquals("configs", 1, count[0])
      val ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT,
        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
      assertNotEquals("eglCreateContext: ${EGL14.eglGetError()}", EGL14.EGL_NO_CONTEXT, ctx)
      val surface = EGL14.eglCreatePbufferSurface(dpy, configs[0],
        intArrayOf(EGL14.EGL_WIDTH, SIZE, EGL14.EGL_HEIGHT, SIZE, EGL14.EGL_NONE), 0)
      assertNotEquals("eglCreatePbufferSurface: ${EGL14.eglGetError()}", EGL14.EGL_NO_SURFACE, surface)
      assertTrue(EGL14.eglMakeCurrent(dpy, surface, surface, ctx))
      try {
        android.util.Log.i("GlesTest", "EGL ${version[0]}.${version[1]}, ${GLES20.glGetString(GLES20.GL_RENDERER)}")
        val nativeVersion = LoaderFixture.glVersion()
        assertTrue("native GL version: $nativeVersion", nativeVersion?.startsWith("OpenGL ES") == true)
        assertEquals(GLES20.glGetString(GLES20.GL_VERSION), nativeVersion)
        drawAndCheck()
      } finally {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        assertEquals(null, LoaderFixture.glVersion())
        EGL14.eglDestroySurface(dpy, surface)
        EGL14.eglDestroyContext(dpy, ctx)
      }
    } finally {
      EGL14.eglTerminate(dpy)
    }
  }

  /**
   * A pbuffer from one short-lived thread after another, each leaving its context current, as a video player's
   * placeholder surface does per player. On a Mac ANGLE's desktop OpenGL display crashed the process here: it knew a
   * thread by an address the next thread got again.
   */
  @Test
  fun threadsThatComeAndGoEachGetAPbuffer() {
    val failed = java.util.Collections.synchronizedList(mutableListOf<String>())
    repeat(60) { n ->
      (0 until 3).map {
        Thread {
          try {
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(dpy, version, 0, version, 1)) { "eglInitialize" }
            val configs = arrayOfNulls<EGLConfig>(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE,
              EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, configs, 0, 1, IntArray(1), 0)
            val ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT,
              intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            val surface = EGL14.eglCreatePbufferSurface(dpy, configs[0],
              intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface: ${EGL14.eglGetError()}" }
            check(EGL14.eglMakeCurrent(dpy, surface, surface, ctx)) { "eglMakeCurrent: ${EGL14.eglGetError()}" }
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glFinish()
            EGL14.eglDestroySurface(dpy, surface)
            EGL14.eglDestroyContext(dpy, ctx)
          } catch (e: IllegalStateException) {
            failed += "thread $n: ${e.message}"
          }
        }.apply { start() }
      }.forEach { it.join() }
    }
    assertEquals(emptyList<String>(), failed.toList())
  }

  /**
   * WebRTC's EglBase asks for a config without a surface type, which EGL takes to mean window surfaces (on apksim a window
   * surface is a pbuffer of its size). Mesa's surfaceless EGL has no window configs, so apksim must still find one.
   */
  @Test
  fun aConfigWithoutASurfaceTypeIsFound() {
    val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val version = IntArray(2)
    assertTrue(EGL14.eglInitialize(dpy, version, 0, version, 1))
    try {
      val configs = arrayOfNulls<EGLConfig>(1)
      val count = IntArray(1)
      val plain = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE)
      assertTrue(EGL14.eglChooseConfig(dpy, plain, 0, configs, 0, 1, count, 0))
      assertEquals("configs", 1, count[0])
    } finally {
      EGL14.eglTerminate(dpy)
    }
  }

  /**
   * The legacy EGL10 API, as an older camera preview renders into a SurfaceTexture (issue 574): its implementation class
   * initialised through an unshadowed native and ended the app. A window surface made from a SurfaceTexture, a context
   * (version 2), clear, read back, swap.
   */
  @Test
  fun egl10RendersIntoAWindowSurfaceOfASurfaceTexture() {
    val egl = EGLContext10.getEGL() as EGL10
    val dpy = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
    assertNotEquals(EGL10.EGL_NO_DISPLAY, dpy)
    val version = IntArray(2)
    assertTrue("eglInitialize: ${egl.eglGetError()}", egl.eglInitialize(dpy, version))
    val texture = android.graphics.SurfaceTexture(0)
    texture.setDefaultBufferSize(64, 64)
    try {
      val configs = arrayOfNulls<EGLConfig10>(1)
      val count = IntArray(1)
      val attribs = intArrayOf(EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
        EGL10.EGL_ALPHA_SIZE, 8, 0x3040 /* EGL_RENDERABLE_TYPE */, 4 /* ES2 */, EGL10.EGL_NONE)
      assertTrue(egl.eglChooseConfig(dpy, attribs, configs, 1, count))
      assertEquals("configs", 1, count[0])
      val ctx = egl.eglCreateContext(dpy, configs[0], EGL10.EGL_NO_CONTEXT,
        intArrayOf(0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, 2, EGL10.EGL_NONE))
      assertNotEquals("eglCreateContext: ${egl.eglGetError()}", EGL10.EGL_NO_CONTEXT, ctx)
      val surface = egl.eglCreateWindowSurface(dpy, configs[0], texture, null)
      assertNotEquals("eglCreateWindowSurface: ${egl.eglGetError()}", EGL10.EGL_NO_SURFACE, surface)
      assertTrue(egl.eglMakeCurrent(dpy, surface, surface, ctx))
      try {
        assertEquals(ctx, egl.eglGetCurrentContext())
        GLES20.glClearColor(0f, 1f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val px = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
        assertEquals("green", 255, px.get(1).toInt() and 0xff)
        assertEquals("red", 0, px.get(0).toInt() and 0xff)
        // The context's GL10, which a GLSurfaceView hands its renderer: what GLES20 has too works, and a
        // fixed-function call does nothing, as on a device's ES 2 context.
        val gl = ctx.gl as javax.microedition.khronos.opengles.GL10
        assertEquals(GLES20.glGetString(GLES20.GL_VERSION), gl.glGetString(GLES20.GL_VERSION))
        gl.glClearColor(0f, 0f, 1f, 1f)
        gl.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        gl.glMatrixMode(javax.microedition.khronos.opengles.GL10.GL_PROJECTION)
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
        assertEquals("blue", 255, px.get(2).toInt() and 0xff)
        assertTrue(egl.eglSwapBuffers(dpy, surface))
      } finally {
        egl.eglMakeCurrent(dpy, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT)
        egl.eglDestroySurface(dpy, surface)
        egl.eglDestroyContext(dpy, ctx)
      }
    } finally {
      texture.release()
      egl.eglTerminate(dpy)
    }
  }

  /**
   * Native EGL as an engine's renderer uses it (Flutter's Impeller): libloaderfixture.so makes a window surface over an
   * ImageReader's surface, clears it to green with the top quarter blue and swaps, and the frame comes out of the reader
   * so, blue in its first row (a window's buffer starts at the top of the screen). Where ANativeWindow_fromSurface has
   * no window for the surface, the fixture draws into a pbuffer of the same size and reads it back itself ("ok pbuffer").
   */
  @Test
  fun nativeEglDrawsIntoAWindow() {
    val reader = android.media.ImageReader.newInstance(64, 48, android.graphics.PixelFormat.RGBA_8888, 2)
    try {
      val result = LoaderFixture.eglWindow(reader.surface, 64, 48)
      assertTrue(result, result == "ok window" || result == "ok pbuffer")
      if (result == "ok window") {
        val until = System.nanoTime() + 2_000_000_000L
        var image = reader.acquireLatestImage()
        while (image == null && System.nanoTime() < until) {
          Thread.sleep(10)
          image = reader.acquireLatestImage()
        }
        assertNotNull("no frame reached the ImageReader", image)
        image!!.use {
          val plane = it.planes[0]
          for ((y, color) in listOf(0 to listOf(0, 0, 255, 255), 24 to listOf(0, 255, 0, 255), 47 to listOf(0, 255, 0, 255))) {
            val at = y * plane.rowStride + 32 * plane.pixelStride
            assertEquals("row $y", color, (0 until 4).map { k -> plane.buffer.get(at + k).toInt() and 0xff })
          }
        }
      }
    } finally {
      reader.close()
    }
  }

  /** GLES calls with stack or 8-bit arguments (blit, 3D sub-image, colour mask) made from ELF code reach the driver intact. */
  @Test
  fun nativeGlStackArgumentsArrive() = assertEquals("ok", LoaderFixture.check("glStackArgs"))

  /**
   * From ELF code, ESSL shaders using samplerExternalOES compile and link, a new external texture has the extension's
   * defaults, and it samples a GL texture's EGLImage where the display can make one (ANGLE's Metal display cannot).
   */
  @Test
  fun externalTexturesCompileAndSample() = assertEquals("ok", LoaderFixture.check("externalOes"))

  /**
   * An AHardwareBuffer the CPU filled red imports as an EGLImage and samples red through a GL_TEXTURE_EXTERNAL_OES
   * texture. The Mac only: the Linux image has hardware buffers, but Mesa's EGL cannot import them.
   */
  @Test
  fun hardwareBufferImportsAsAnExternalTexture() {
    assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Mac"))
    assertEquals("ok", LoaderFixture.check("ahbImport"))
  }

  /**
   * The same calls through android.opengl in an ES 3 context: glBlitFramebuffer, glTexSubImage3D and glColorMask take
   * stack arguments or booleans, which Java's downcalls pass by the Mac's convention rather than Android's.
   */
  @Test
  fun javaGlStackArgumentsArrive() {
    val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    assertNotEquals(EGL14.EGL_NO_DISPLAY, dpy)
    val version = IntArray(2)
    assertTrue("eglInitialize: ${EGL14.eglGetError()}", EGL14.eglInitialize(dpy, version, 0, version, 1))
    try {
      val configs = arrayOfNulls<EGLConfig>(1)
      val count = IntArray(1)
      val attribs = intArrayOf(
        EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE)
      assertTrue(EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, count, 0))
      assertEquals("configs", 1, count[0])
      val ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT,
        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
      assertNotEquals("eglCreateContext: ${EGL14.eglGetError()}", EGL14.EGL_NO_CONTEXT, ctx)
      val surface = EGL14.eglCreatePbufferSurface(dpy, configs[0],
        intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
      assertNotEquals("eglCreatePbufferSurface: ${EGL14.eglGetError()}", EGL14.EGL_NO_SURFACE, surface)
      assertTrue(EGL14.eglMakeCurrent(dpy, surface, surface, ctx))
      try {
        stackArguments()
      } finally {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(dpy, surface)
        EGL14.eglDestroyContext(dpy, ctx)
      }
    } finally {
      EGL14.eglTerminate(dpy)
    }
  }

  private fun stackArguments() {
    val tex = IntArray(2)
    val fbo = IntArray(2)
    GLES20.glGenTextures(2, tex, 0)
    GLES30.glGenFramebuffers(2, fbo, 0)
    for (i in 0..1) {
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
      GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 16, 16, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
      GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[i], 0)
    }
    assertEquals(GLES20.GL_FRAMEBUFFER_COMPLETE, GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER))
    val pixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    fun readPixel(x: Int, y: Int): List<Int> {
      GLES20.glReadPixels(x, y, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel)
      return (0 until 4).map { pixel.get(it).toInt() and 0xff }
    }

    // glBlitFramebuffer: the last two of its ten arguments are on the stack.
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
    GLES20.glClearColor(0f, 1f, 0f, 1f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    GLES20.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fbo[0])
    GLES20.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, fbo[1])
    GLES30.glBlitFramebuffer(0, 0, 16, 16, 0, 0, 16, 16, GLES20.GL_COLOR_BUFFER_BIT, GLES20.GL_LINEAR)
    assertEquals("glBlitFramebuffer", GLES20.GL_NO_ERROR, GLES20.glGetError())
    GLES20.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fbo[1])
    assertEquals("blitted pixel", listOf(0, 255, 0, 255), readPixel(8, 8))

    // glTexSubImage3D: one 4x4 layer written at depth 1 of a 4x4x2 texture.
    val layer = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
    repeat(16) { layer.put(byteArrayOf(200.toByte(), 100, 50, 255.toByte())) }
    layer.position(0)
    val tex3d = IntArray(1)
    GLES20.glGenTextures(1, tex3d, 0)
    GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, tex3d[0])
    GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 4, 4, 2, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
    GLES30.glTexSubImage3D(GLES30.GL_TEXTURE_3D, 0, 0, 0, 1, 4, 4, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, layer)
    assertEquals("glTexSubImage3D", GLES20.GL_NO_ERROR, GLES20.glGetError())
    val layerFbo = IntArray(1)
    GLES30.glGenFramebuffers(1, layerFbo, 0)
    GLES20.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, layerFbo[0])
    GLES30.glFramebufferTextureLayer(GLES30.GL_READ_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, tex3d[0], 0, 1)
    assertEquals("layer 1", listOf(200, 100, 50, 255), readPixel(2, 2))
    assertEquals("reading layer 1", GLES20.GL_NO_ERROR, GLES20.glGetError())

    // glColorMask: four booleans.
    GLES20.glColorMask(true, false, true, true)
    val mask = BooleanArray(4)
    GLES20.glGetBooleanv(GLES20.GL_COLOR_WRITEMASK, mask, 0)
    GLES20.glColorMask(true, true, true, true)
    assertEquals("color write mask", listOf(true, false, true, true), mask.toList())
    assertEquals("glColorMask", GLES20.GL_NO_ERROR, GLES20.glGetError())
  }

  private fun drawAndCheck() {
    GLES20.glViewport(0, 0, SIZE, SIZE)
    GLES20.glClearColor(0f, 0f, 1f, 1f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    val program = GLES20.glCreateProgram()
    GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
      "attribute vec2 pos; void main() { gl_Position = vec4(pos, 0.0, 1.0); }"))
    GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
      "precision mediump float; uniform vec4 color; void main() { gl_FragColor = color; }"))
    GLES20.glBindAttribLocation(program, 0, "pos")
    GLES20.glLinkProgram(program)
    val linked = IntArray(1)
    GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
    assertEquals(GLES20.glGetProgramInfoLog(program), GLES20.GL_TRUE, linked[0])
    GLES20.glUseProgram(program)
    GLES20.glUniform4f(GLES20.glGetUniformLocation(program, "color"), 1f, 0f, 0f, 1f)
    // A triangle over the lower left half of the pbuffer (below the diagonal from top left to bottom right).
    val vertices = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    vertices.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f)).position(0)
    GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, vertices)
    GLES20.glEnableVertexAttribArray(0)
    GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
    GLES20.glFinish()
    assertEquals("glGetError", GLES20.GL_NO_ERROR, GLES20.glGetError())

    val pixels = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
    GLES20.glReadPixels(0, 0, SIZE, SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
    // glReadPixels rows start at the bottom: (8, 8) is inside the triangle, (SIZE - 8, SIZE - 8) outside it.
    assertEquals("inside the triangle", 0xffff0000.toInt(), rgba(pixels, 8, 8))
    assertEquals("outside the triangle", 0xff0000ff.toInt(), rgba(pixels, SIZE - 8, SIZE - 8))
    GLES20.glDeleteProgram(program)
  }

  private fun shader(type: Int, source: String): Int {
    val s = GLES20.glCreateShader(type)
    GLES20.glShaderSource(s, source)
    GLES20.glCompileShader(s)
    val ok = IntArray(1)
    GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
    assertEquals(GLES20.glGetShaderInfoLog(s), GLES20.GL_TRUE, ok[0])
    return s
  }

  /** The pixel as 0xAARRGGBB. */
  private fun rgba(pixels: ByteBuffer, x: Int, y: Int): Int {
    val i = (y * SIZE + x) * 4
    fun b(k: Int) = pixels.get(i + k).toInt() and 0xff
    return (b(3) shl 24) or (b(0) shl 16) or (b(1) shl 8) or b(2)
  }

  private companion object {
    const val SIZE = 64
  }
}
