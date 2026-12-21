// The window contract: what an ANativeWindow is to the code in this process that produces frames into one (native EGL,
// the NDK's ANativeWindow_lock, the runtime's own producers) and what it hands them to draw into.
//
// An ANativeWindow here is a struct of nativewindow.c's, made by ANativeWindow_fromSurface (apksim_window_from_surface)
// for a Java Surface. It holds a global reference to the Surface, the Surface's consumer (a SurfaceView, a TextureView,
// an ImageReader, a video encoder, or nothing), its size and format, and a queue of up to three buffers. A producer
// takes a buffer with apksim_window_dequeue, draws into it, and gives it to the consumer with apksim_window_queue (or
// back unused with apksim_window_cancel). The queue keeps only the latest: a queued buffer that the consumer has not
// taken yet is dropped back to the free ones when a newer one is queued, so a producer never waits on a slow consumer.
//
// A buffer is an IOSurface on the Mac and a plain block of memory on Linux. On the Mac, `iosurface` is set and `bits`
// is NULL: a producer that writes with the CPU locks the IOSurface itself (IOSurfaceLock), and one that renders with
// ANGLE wraps it as a pbuffer (EGL_ANGLE_iosurface_client_buffer). On Linux, `bits` is set and `iosurface` is NULL.
//
// Every function may be called from any thread. The window owns its buffers: a producer must not touch a buffer after
// queueing or cancelling it, and must not keep one across a dequeue that answers with a buffer of another `id`.
#ifndef APKSIM_NATIVEWINDOW_H
#define APKSIM_NATIVEWINDOW_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct ANativeWindow ANativeWindow;

// Buffer formats: Android's AHARDWAREBUFFER_FORMAT_* (and WINDOW_FORMAT_*) values. A SurfaceView's window starts in
// RGB_565 (or what its holder's setFormat asked for) and every other in RGBA_8888, as on a device;
// apksim_window_set_geometry changes it for the next dequeue. A buffer's own `format` is what its memory holds, which
// on the Mac is BGRA_8888 whatever the window's format: ANativeWindow_lock converts on unlockAndPost.
enum {
  APKSIM_FORMAT_RGBA_8888 = 1,  // bytes R, G, B, A
  APKSIM_FORMAT_RGBX_8888 = 2,  // bytes R, G, B, then one ignored
  APKSIM_FORMAT_RGB_565 = 4,    // 16 bits, red in the top 5
  APKSIM_FORMAT_BGRA_8888 = 5,  // bytes B, G, R, A: an IOSurface's 'BGRA', what Core Animation and ANGLE take as is
};

// A timestamp for apksim_window_queue meaning "now", as Android's NATIVE_WINDOW_TIMESTAMP_AUTO.
#define APKSIM_TIMESTAMP_AUTO INT64_MIN

typedef struct apksim_buffer {
  // Unique in the process for the buffer's life. A dequeue that answers another size or format answers a new id, so a
  // producer can keep what it made over a buffer (an EGL pbuffer, a framebuffer) keyed by id.
  uint64_t id;
  void *iosurface;  // the Mac: an IOSurfaceRef the window owns; Linux: NULL
  void *bits;       // Linux: the pixels, stride * height * bytes per pixel; the Mac: NULL
  int32_t width;
  int32_t height;
  int32_t stride;  // in pixels
  int32_t format;  // APKSIM_FORMAT_*
} apksim_buffer;

// ANativeWindow_fromSurface: the window of a Java Surface (`env` a JNIEnv *, `surface` a jobject), with one reference
// the caller owns; NULL when the Surface is not valid. Every call for one Surface answers the same window.
ANativeWindow *apksim_window_from_surface(void *env, void *surface);

// Nonzero when `p` is a live window of ours: what eglCreateWindowSurface checks the pointer it is given against.
int apksim_window_is(const void *p);

// ANativeWindow_acquire and ANativeWindow_release: the window and its buffers are freed with the last reference.
void apksim_window_acquire(ANativeWindow *win);
void apksim_window_release(ANativeWindow *win);

// The size and format the next dequeue answers: those set with apksim_window_set_geometry, else the consumer's (the
// view's size, a SurfaceTexture's default buffer size, an ImageReader's).
int32_t apksim_window_width(ANativeWindow *win);
int32_t apksim_window_height(ANativeWindow *win);
int32_t apksim_window_format(ANativeWindow *win);

// ANativeWindow_setBuffersGeometry: width and height both 0 go back to the consumer's size; format 0 keeps the format.
// 0, or a negative errno.
int apksim_window_set_geometry(ANativeWindow *win, int32_t width, int32_t height, int32_t format);

// The format alone, for the next dequeue, leaving the size the app set (setBuffersGeometry) as it is: what EGL sets
// from its config when it makes a window surface, as a device's does. Format 0 goes back to the consumer's. 0, or a
// negative errno.
int apksim_window_set_format(ANativeWindow *win, int32_t format);

// A free buffer of the window's current size and format, or a negative errno: -ENODEV once the Surface is gone (its
// view left the window, the app released it), which a producer reports as a lost surface (EGL_BAD_NATIVE_WINDOW);
// -EBUSY when no buffer came free within 100 ms (every one is dequeued by producers, or on the Mac still read by the
// window server), which a producer may retry or report as a failed swap. The contents are whatever was last drawn into
// that buffer.
int apksim_window_dequeue(ANativeWindow *win, apksim_buffer **out);

// Hands a dequeued buffer to the consumer. `timestamp_ns` is when it should be shown, in the CLOCK_MONOTONIC that the
// loader's clock_gettime answers (eglPresentationTimeANDROID's), or APKSIM_TIMESTAMP_AUTO. 0, or a negative errno
// (-ENODEV once the Surface is gone; the buffer is taken back either way).
int apksim_window_queue(ANativeWindow *win, apksim_buffer *buf, int64_t timestamp_ns);

// Gives a dequeued buffer back without showing it. 0, or a negative errno.
int apksim_window_cancel(ANativeWindow *win, apksim_buffer *buf);

// An AHardwareBuffer of ours (`ahb`, an AHardwareBuffer *) as a texture source: on the Mac its IOSurface (`iosurface`
// an IOSurfaceRef the buffer owns, valid while the buffer lives; take a CFRetain to keep it longer), whose `format` is
// APKSIM_FORMAT_BGRA_8888 whatever the buffer's own format, kept up to date with what the CPU writes on each unlock.
// Built for Linux (where the image does not link this file yet), `iosurface` is NULL and `format` the buffer's own.
// 0, or a negative errno: -EINVAL for a pointer that is not a live buffer of ours, or a BLOB (no pixels).
int apksim_hardware_buffer_describe(const void *ahb, void **iosurface, int32_t *width, int32_t *height, int32_t *format);

#ifdef __cplusplus
}
#endif

#endif
