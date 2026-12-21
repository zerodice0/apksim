package dev.apksim.composeapp

import android.hardware.HardwareBuffer
import android.view.Surface

/**
 * libnativewindowfixture.so (testapks/loader-fixture/nativewindowfixture.c): a Surface drawn in through ANativeWindow_lock,
 * and an AHardwareBuffer on its way to and from a Java HardwareBuffer.
 */
object NativeWindowFixture {
  init {
    System.loadLibrary("nativewindowfixture")
  }

  /** The top half red and the bottom half green into [surface]'s window; its size, or what failed. */
  external fun paint(surface: Surface): String

  /** One colour over [surface]'s whole window (ANativeWindow_lock); "ok", or what failed. */
  external fun paintSolid(surface: Surface, r: Int, g: Int, b: Int): String

  /** An 8 x 4 R8G8B8A8 AHardwareBuffer filled with (r, g, b) by AHardwareBuffer_lock, as the HardwareBuffer it converts to; null if it failed. */
  external fun hardwareBuffer(r: Int, g: Int, b: Int): HardwareBuffer?

  /** The pixel (x, y) of [buffer]'s AHardwareBuffer (AHardwareBuffer_fromHardwareBuffer, then lock) as 0xAABBGGRR; -1 if it failed. */
  external fun hardwarePixel(buffer: HardwareBuffer, x: Int, y: Int): Int
}
