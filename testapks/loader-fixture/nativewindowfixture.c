// libnativewindowfixture.so: what issue 899's app does. A SurfaceView's surface is drawn in from native code through
// ANativeWindow_lock: the top half red, the bottom half green, as a screenshot shows where the frame was composed. The
// window is set to RGBX_8888 as that app sets it, and released after each frame as a library that keeps no window does.
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>

static char result[256];

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_NativeWindowFixture_paint(JNIEnv *env, jobject self, jobject surface) {
  (void)self;
  ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
  if (!window) return (*env)->NewStringUTF(env, "ANativeWindow_fromSurface returned NULL");
  int width = ANativeWindow_getWidth(window), height = ANativeWindow_getHeight(window);
  int geometry = ANativeWindow_setBuffersGeometry(window, 0, 0, WINDOW_FORMAT_RGBX_8888);
  ANativeWindow_Buffer buffer;
  int locked = ANativeWindow_lock(window, &buffer, NULL);
  int posted = -1;
  int bad = 0;
  if (locked == 0) {
    uint32_t red = 0xff0000ff, green = 0xff00ff00;  // R, G, B, A in memory order
    for (int y = 0; y < buffer.height; y++) {
      uint32_t *row = (uint32_t *)buffer.bits + (size_t)y * buffer.stride;
      for (int x = 0; x < buffer.width; x++) row[x] = y < buffer.height / 2 ? red : green;
    }
    bad = buffer.format != WINDOW_FORMAT_RGBX_8888 && buffer.format != WINDOW_FORMAT_RGBA_8888;
    snprintf(result, sizeof result, "%dx%d buffer %dx%d stride %d format %d", width, height, buffer.width, buffer.height, buffer.stride, buffer.format);
    posted = ANativeWindow_unlockAndPost(window);
  }
  ANativeWindow_release(window);
  if (locked != 0 || posted != 0 || geometry != 0 || bad) {
    char error[256];
    snprintf(error, sizeof error, "failed: setBuffersGeometry %d lock %d unlockAndPost %d format %d", geometry, locked, posted, bad);
    return (*env)->NewStringUTF(env, error);
  }
  return (*env)->NewStringUTF(env, result);
}
