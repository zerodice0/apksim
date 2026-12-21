// libnativewindowfixture.so: what issue 899's app does. A SurfaceView's surface is drawn in from native code through
// ANativeWindow_lock: the top half red, the bottom half green, as a screenshot shows where the frame was composed. The
// window is set to RGBX_8888 as that app sets it, and released after each frame as a library that keeps no window does.
// The same functions draw into an ImageReader's Surface (a solid colour too, for a test of which frame the reader hands
// out), and two more go between an AHardwareBuffer and the Java HardwareBuffer of an Image.
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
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

// Fills the Surface's window with one colour (r, g, b, opaque) through ANativeWindow_lock: how long it took, or what failed.
JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_NativeWindowFixture_paintSolid(JNIEnv *env, jobject self, jobject surface, jint r, jint g, jint b) {
  (void)self;
  ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
  if (!window) return (*env)->NewStringUTF(env, "ANativeWindow_fromSurface returned NULL");
  int geometry = ANativeWindow_setBuffersGeometry(window, 0, 0, WINDOW_FORMAT_RGBX_8888);
  ANativeWindow_Buffer buffer;
  int locked = ANativeWindow_lock(window, &buffer, NULL);
  int posted = -1;
  if (locked == 0) {
    uint32_t color = 0xff000000u | (uint32_t)(b & 255) << 16 | (uint32_t)(g & 255) << 8 | (uint32_t)(r & 255);  // R, G, B, A in memory order
    for (int y = 0; y < buffer.height; y++) {
      uint32_t *row = (uint32_t *)buffer.bits + (size_t)y * buffer.stride;
      for (int x = 0; x < buffer.width; x++) row[x] = color;
    }
    posted = ANativeWindow_unlockAndPost(window);
  }
  ANativeWindow_release(window);
  if (locked != 0 || posted != 0 || geometry != 0) {
    snprintf(result, sizeof result, "failed: setBuffersGeometry %d lock %d unlockAndPost %d", geometry, locked, posted);
    return (*env)->NewStringUTF(env, result);
  }
  return (*env)->NewStringUTF(env, "ok");
}

// An AHardwareBuffer of 8 x 4 pixels, R8G8B8A8, written through AHardwareBuffer_lock with the colour (r, g, b), as the Java
// HardwareBuffer of AHardwareBuffer_toHardwareBuffer; null when something failed. The buffer's own reference is let go:
// the Java object holds the one that is left.
JNIEXPORT jobject JNICALL Java_dev_apksim_composeapp_NativeWindowFixture_hardwareBuffer(JNIEnv *env, jobject self, jint r, jint g, jint b) {
  (void)self;
  AHardwareBuffer_Desc desc = {.width = 8, .height = 4, .layers = 1, .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
                               .usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE};
  AHardwareBuffer *buffer = NULL;
  if (AHardwareBuffer_allocate(&desc, &buffer) != 0 || !buffer) return NULL;
  AHardwareBuffer_describe(buffer, &desc);
  uint8_t *bits = NULL;
  if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, (void **)&bits) != 0) {
    AHardwareBuffer_release(buffer);
    return NULL;
  }
  for (uint32_t y = 0; y < desc.height; y++) {
    for (uint32_t x = 0; x < desc.width; x++) {
      uint8_t *p = bits + ((size_t)y * desc.stride + x) * 4;
      p[0] = (uint8_t)r;
      p[1] = (uint8_t)g;
      p[2] = (uint8_t)b;
      p[3] = 255;
    }
  }
  AHardwareBuffer_unlock(buffer, NULL);
  jobject java = AHardwareBuffer_toHardwareBuffer(env, buffer);
  AHardwareBuffer_release(buffer);
  return java;
}

// The pixel (x, y) of a Java HardwareBuffer's AHardwareBuffer (AHardwareBuffer_fromHardwareBuffer), read through
// AHardwareBuffer_lock, as 0xAABBGGRR; -1 when something failed.
JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_NativeWindowFixture_hardwarePixel(JNIEnv *env, jobject self, jobject hardware, jint x, jint y) {
  (void)self;
  AHardwareBuffer *buffer = AHardwareBuffer_fromHardwareBuffer(env, hardware);
  if (!buffer) return -1;
  AHardwareBuffer_Desc desc;
  AHardwareBuffer_describe(buffer, &desc);
  uint8_t *bits = NULL;
  if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, (void **)&bits) != 0 || !bits) return -1;
  const uint8_t *p = bits + ((size_t)y * desc.stride + x) * 4;
  jint pixel = (jint)((uint32_t)p[3] << 24 | (uint32_t)p[2] << 16 | (uint32_t)p[1] << 8 | p[0]);
  AHardwareBuffer_unlock(buffer, NULL);
  return pixel;
}
