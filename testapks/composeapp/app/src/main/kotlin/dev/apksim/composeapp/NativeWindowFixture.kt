package dev.apksim.composeapp

import android.view.Surface

/** libnativewindowfixture.so (testapks/loader-fixture/nativewindowfixture.c): a Surface drawn in through ANativeWindow_lock. */
object NativeWindowFixture {
  init {
    System.loadLibrary("nativewindowfixture")
  }

  /** The top half red and the bottom half green into [surface]'s window; its size, or what failed. */
  external fun paint(surface: Surface): String
}
