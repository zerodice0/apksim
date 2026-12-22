// ANativeWindow for loaded ELF code, and the buffer queue behind it (native/nativewindow.h is the contract).
//
// A window is made for a Java Surface by ANativeWindow_fromSurface and lives as long as the Surface's consumer does: the
// registry keeps one reference for a SurfaceView's or TextureView's Surface until the view lets it go (abandon), so the
// last frame stays on screen when the app drops its own reference after each frame. What a window knows about its
// consumer (kind, default size and format) comes from dev.apksim.surface.NativeWindows, which is loaded on the first
// fromSurface call: a process that never asks for a window never loads it, and never calls into Java from here.
//
// Buffers are IOSurfaces on the Mac and malloc'd memory elsewhere, always 32 bits per pixel in the order Core Animation
// and ANGLE take as they are (B, G, R, A, premultiplied). A producer that locks the window (ANativeWindow_lock) gets
// memory in the window's own format (RGBA, RGBX or 565, as on a device) and unlockAndPost converts it into a buffer.
// A SurfaceView's latest buffer is what the window shows (simwindow.m, through the presenter below) and what captures
// compose over the app's frame (nativewindow_compose); a TextureView's goes to Java as a picture on each queue, and an
// ImageReader's as the next Image (RGBA pixels).
//
// AHardwareBuffer_* (below the NDK's window names) is over the same kind of buffer: an IOSurface that CPU writes are
// converted into at unlock, so that a consumer that wants the GPU's copy has one, and the memory the app locks.
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifdef __APPLE__
#include <CoreFoundation/CoreFoundation.h>
#include <IOSurface/IOSurfaceRef.h>
#endif

// Waits are measured on the monotonic clock: a change of the wall clock must not stretch or cut a dequeue's wait.
static int64_t mono_ms(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int64_t mono_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void cond_init(pthread_cond_t *cv) {
#ifdef __APPLE__
  pthread_cond_init(cv, NULL);
#else
  pthread_condattr_t attr;
  pthread_condattr_init(&attr);
  pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
  pthread_cond_init(cv, &attr);
  pthread_condattr_destroy(&attr);
#endif
}

// Waits on cv (with mu held) for at most `ms` milliseconds.
static void cond_wait_ms(pthread_cond_t *cv, pthread_mutex_t *mu, long ms) {
#ifdef __APPLE__
  struct timespec rel = {.tv_sec = 0, .tv_nsec = ms * 1000000L};
  pthread_cond_timedwait_relative_np(cv, mu, &rel);
#else
  struct timespec at;
  clock_gettime(CLOCK_MONOTONIC, &at);
  at.tv_nsec += ms * 1000000L;
  at.tv_sec += at.tv_nsec / 1000000000L;
  at.tv_nsec %= 1000000000L;
  pthread_cond_timedwait(cv, mu, &at);
#endif
}

#include "elfloader.h"
#include "nativewindow.h"

enum { SLOTS = 3 };
enum { FREE, DEQUEUED, QUEUED, FRONT };
// The consumer of a window (dev.apksim.surface.Surfaces.NONE, SURFACE_VIEW, TEXTURE_VIEW, IMAGE_READER).
enum { KIND_NONE, KIND_SURFACE_VIEW, KIND_TEXTURE_VIEW, KIND_IMAGE_READER };
// The NDK's WINDOW_FORMAT_*, which are AHARDWAREBUFFER_FORMAT_*, as nativewindow.h's APKSIM_FORMAT_*.
// How long a dequeue waits for a free buffer, and for the window server to let go of one.
enum { DEQUEUE_WAIT_MS = 100 };
// What simwindow.m's presenter is asked to do (the same numbers there). RECORD is a window recording taking the screen
// after a frame was presented: slow (it copies and encodes a frame), so asked with no lock of a window held.
enum { PRESENT = 1, PLACE = 2, REMOVE = 3, RECORD = 4 };
enum { FLAG_ON_TOP = 1, FLAG_OPAQUE = 2 };

typedef struct {
  apksim_buffer pub;
  int state;
} Slot;

struct ANativeWindow {
  uint32_t magic;
  int refs;  // under g_lock
  struct ANativeWindow *next;
  int id;  // the registry's, from Java
  int kind;
  jobject surface;  // global reference
  int registry_ref;  // the registry's own reference is still held (a view's Surface)
  pthread_mutex_t mu;
  pthread_cond_t cv;
  int def_w, def_h, def_format;  // the consumer's
  int set_w, set_h, set_format;  // ANativeWindow_setBuffersGeometry's
  Slot slots[SLOTS];
  int abandoned;
  uint64_t frames;
  // The lock path: memory the app draws in, kept between locks so a partial redraw sees the last frame.
  Slot *locked;
  int64_t locked_at_ns;  // when ANativeWindow_lock returned, for the pacing report's drawing time
  uint8_t *scratch;
  size_t scratch_size;
  int scratch_w, scratch_h, scratch_format;
  // Where the consumer shows the window, in display pixels, and its view's place among the others' (higher is over lower).
  int placed, px, py, pw, ph, on_top, order;
  // A TextureView's picture of the latest frame, tightly packed, and the lock that keeps one copy at a time.
  pthread_mutex_t tex_mu;
  uint8_t *tex;
  size_t tex_size;
};

#define MAGIC 0x57614e41u
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_windows;
static _Atomic uint64_t g_next_buffer = 1;
static _Atomic long g_buffers;
static _Atomic(void *) g_presenter;

// ---------------------------------------------------------------- pacing

// What producers queue for the screen (the frames of a SurfaceView or a TextureView), counted for the `fps` and `frames`
// control commands: HWUI draws none of them, so its own counters see nothing of an app whose engine draws the screen. A
// frame is counted when it is queued, with the time since the one before it and what its producer spent in dequeue,
// drawing (between ANativeWindow_lock and unlockAndPost) and in unlockAndPost's conversion. Counting changes nothing
// the app can see: no frame is requested and nothing is invalidated.
enum { PACE_RING = 8192, PACE_IDLE_NS = 500000000 };  // a gap this long is the producer stopping, not a slow frame
static pthread_mutex_t g_pace_mu = PTHREAD_MUTEX_INITIALIZER;
static uint32_t g_pace_us[PACE_RING];  // the interval before each counted frame that had one
static uint64_t g_pace_frames, g_pace_intervals;
static int64_t g_pace_last_ns;
static uint64_t g_pace_wait_ns, g_pace_draw_ns, g_pace_convert_ns, g_pace_draws;
// Each report command's own start: `fps` and `frames` each cover the time since their previous call.
static struct {
  uint64_t frames, intervals, wait_ns, draw_ns, convert_ns, draws;
  int64_t ns;
} g_pace_cursor[2];

static int pace_counted(const ANativeWindow *win) { return win->kind == KIND_SURFACE_VIEW || win->kind == KIND_TEXTURE_VIEW; }

static void pace_frame(void) {
  int64_t now = mono_ns();
  pthread_mutex_lock(&g_pace_mu);
  if (g_pace_frames && now - g_pace_last_ns < PACE_IDLE_NS) {
    int64_t us = (now - g_pace_last_ns) / 1000;
    g_pace_us[g_pace_intervals++ % PACE_RING] = us > UINT32_MAX ? UINT32_MAX : (uint32_t)us;
  }
  g_pace_frames++;
  g_pace_last_ns = now;
  pthread_mutex_unlock(&g_pace_mu);
}

static void pace_cost(uint64_t *total, int64_t ns) {
  pthread_mutex_lock(&g_pace_mu);
  *total += (uint64_t)ns;
  pthread_mutex_unlock(&g_pace_mu);
}

static int cmp_u32(const void *a, const void *b) {
  uint32_t x = *(const uint32_t *)a, y = *(const uint32_t *)b;
  return x < y ? -1 : x > y;
}

// ---------------------------------------------------------------- Java

static JavaVM *vm;
static jclass nw_class;
static jmethodID m_register, m_queued, m_texture_frame, m_image_frame, m_closed;
static pthread_once_t key_once = PTHREAD_ONCE_INIT;
static pthread_key_t attached_key;

static void detach_thread(void *unused) {
  (void)unused;
  (*vm)->DetachCurrentThread(vm);
}
static void make_key(void) { pthread_key_create(&attached_key, detach_thread); }

// A thread the JVM never saw is attached at its first call and detached when it ends, not per call: a producer queues
// a frame after frame from one thread.
static JNIEnv *env_here(void) {
  JNIEnv *env = NULL;
  if (!vm) return NULL;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
  pthread_once(&key_once, make_key);
  if ((*vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) return NULL;
  pthread_setspecific(attached_key, (void *)1);
  return env;
}

// A Java exception from a call of ours is reported and cleared: native code calling the NDK does not expect one.
static int threw(JNIEnv *env, const char *fn) {
  if (!(*env)->ExceptionCheck(env)) return 0;
  fprintf(stderr, "[apksim] %s: ", fn);
  (*env)->ExceptionDescribe(env);
  (*env)->ExceptionClear(env);
  return 1;
}

// A class of the runtime or the framework by name (dotted), through the loader of the runtime's own classes: the calling
// thread's may be one the app made, or none. A local reference, or NULL with no exception pending.
static jclass runtime_class(JNIEnv *env, const char *dotted) {
  jclass elf = elf_loader_class();
  jclass cls = elf ? (*env)->FindClass(env, "java/lang/Class") : NULL;
  jclass cl = cls ? (*env)->FindClass(env, "java/lang/ClassLoader") : NULL;
  jmethodID get_loader = cls ? (*env)->GetMethodID(env, cls, "getClassLoader", "()Ljava/lang/ClassLoader;") : NULL;
  jmethodID load = cl ? (*env)->GetMethodID(env, cl, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : NULL;
  jobject loader = get_loader ? (*env)->CallObjectMethodA(env, elf, get_loader, NULL) : NULL;
  jstring name = loader ? (*env)->NewStringUTF(env, dotted) : NULL;
  jvalue by_name[1] = {{.l = name}};
  jclass found = name && load ? (jclass)(*env)->CallObjectMethodA(env, loader, load, by_name) : NULL;
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    return NULL;
  }
  return found;
}

// Binds NativeWindows' methods that native code calls into Java by: once, from whichever comes first, the class's own
// natives (Java code asking for a window) or the first ANativeWindow_fromSurface.
static int nativewindows_bind(JNIEnv *env, jclass nw) {
  static pthread_mutex_t once = PTHREAD_MUTEX_INITIALIZER;
  pthread_mutex_lock(&once);
  if (!nw_class && nw) {
    (*env)->GetJavaVM(env, &vm);
    m_register = (*env)->GetStaticMethodID(env, nw, "register", "(Landroid/view/Surface;[I)I");
    m_queued = (*env)->GetStaticMethodID(env, nw, "queued", "(I)V");
    m_texture_frame = (*env)->GetStaticMethodID(env, nw, "textureFrame", "(ILjava/nio/ByteBuffer;II)V");
    m_image_frame = (*env)->GetStaticMethodID(env, nw, "imageFrame", "(ILjava/nio/ByteBuffer;IIJ)V");
    m_closed = (*env)->GetStaticMethodID(env, nw, "closed", "(I)V");
    if (!(*env)->ExceptionCheck(env)) nw_class = (*env)->NewGlobalRef(env, nw);
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionDescribe(env);
      (*env)->ExceptionClear(env);
    }
  }
  pthread_mutex_unlock(&once);
  return nw_class != NULL;
}

// Loads dev.apksim.surface.NativeWindows (the runtime's own, through the loader of the classes of the loader), on the
// first window asked for by native code.
static int java_ready(JNIEnv *env) {
  if (!nw_class) {
    jclass nw = runtime_class(env, "dev.apksim.surface.NativeWindows");
    if (!nativewindows_bind(env, nw)) fprintf(stderr, "[apksim] no dev.apksim.surface.NativeWindows: ANativeWindow_fromSurface will fail\n");
  }
  return nw_class != NULL;
}

// ---------------------------------------------------------------- buffers

// Whether `p` is a live window; with g_lock held.
static int is_window_locked(const void *p) {
  for (ANativeWindow *w = g_windows; w; w = w->next) {
    if (w == p) return w->magic == MAGIC;
  }
  return 0;
}

static void buffer_free(Slot *s) {
  if (!s->pub.id) return;
#ifdef __APPLE__
  if (s->pub.iosurface) CFRelease((IOSurfaceRef)s->pub.iosurface);
#endif
  free(s->pub.bits);
  memset(&s->pub, 0, sizeof s->pub);
  atomic_fetch_sub(&g_buffers, 1);
}

static int buffer_alloc(Slot *s, int w, int h) {
  buffer_free(s);
  s->pub.width = w;
  s->pub.height = h;
  s->pub.format = APKSIM_FORMAT_BGRA_8888;
#ifdef __APPLE__
  int32_t bytes = 4;
  uint32_t fourcc = 'BGRA';
  CFNumberRef nw = CFNumberCreate(NULL, kCFNumberSInt32Type, &w), nh = CFNumberCreate(NULL, kCFNumberSInt32Type, &h);
  CFNumberRef nb = CFNumberCreate(NULL, kCFNumberSInt32Type, &bytes), nf = CFNumberCreate(NULL, kCFNumberSInt32Type, &fourcc);
  const void *keys[] = {kIOSurfaceWidth, kIOSurfaceHeight, kIOSurfaceBytesPerElement, kIOSurfacePixelFormat};
  const void *values[] = {nw, nh, nb, nf};
  CFDictionaryRef props = CFDictionaryCreate(NULL, keys, values, 4, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
  IOSurfaceRef surf = props ? IOSurfaceCreate(props) : NULL;
  if (props) CFRelease(props);
  CFRelease(nw);
  CFRelease(nh);
  CFRelease(nb);
  CFRelease(nf);
  if (!surf) return -ENOMEM;
  s->pub.iosurface = surf;
  s->pub.stride = (int32_t)(IOSurfaceGetBytesPerRow(surf) / 4);
#else
  s->pub.bits = calloc((size_t)w * h, 4);
  if (!s->pub.bits) return -ENOMEM;
  s->pub.stride = w;
#endif
  s->pub.id = atomic_fetch_add(&g_next_buffer, 1);
  atomic_fetch_add(&g_buffers, 1);
  return 0;
}

// The buffer's pixels to read or write with the CPU, until buffer_unmap.
static uint8_t *buffer_map(const Slot *s, size_t *row_bytes, int write) {
#ifdef __APPLE__
  IOSurfaceRef surf = s->pub.iosurface;
  if (IOSurfaceLock(surf, write ? 0 : kIOSurfaceLockReadOnly, NULL)) return NULL;
  *row_bytes = IOSurfaceGetBytesPerRow(surf);
  return IOSurfaceGetBaseAddress(surf);
#else
  (void)write;
  *row_bytes = (size_t)s->pub.stride * 4;
  return s->pub.bits;
#endif
}

static void buffer_unmap(const Slot *s, int write) {
#ifdef __APPLE__
  IOSurfaceUnlock((IOSurfaceRef)s->pub.iosurface, write ? 0 : kIOSurfaceLockReadOnly, NULL);
#else
  (void)s;
  (void)write;
#endif
}

static int buffer_in_use(const Slot *s) {
#ifdef __APPLE__
  return s->pub.iosurface && IOSurfaceIsInUse((IOSurfaceRef)s->pub.iosurface);
#else
  (void)s;
  return 0;
#endif
}

// The formats with no alpha: what a window of one shows as opaque, whatever alpha its buffers hold.
static int opaque_format(int format) { return format == APKSIM_FORMAT_RGBX_8888 || format == APKSIM_FORMAT_RGB_565; }

static void presenter_call(int op, ANativeWindow *win, void *surface) {
  void (*present)(int, int, void *, int, int, int, int, int, int) = atomic_load(&g_presenter);
  if (!present) return;
  int flags = (win->on_top ? FLAG_ON_TOP : 0) | (opaque_format(win->set_format ? win->set_format : win->def_format) ? FLAG_OPAQUE : 0);
  present(op, win->id, surface, win->px, win->py, win->pw, win->ph, flags, win->order);
}

// A window recording takes the screen, which has a view's new frame in it (nothing of a window is read).
static void presenter_record(int id) {
  void (*present)(int, int, void *, int, int, int, int, int, int) = atomic_load(&g_presenter);
  if (present) present(RECORD, id, NULL, 0, 0, 0, 0, 0, 0);
}

// ---------------------------------------------------------------- windows

static int effective(const ANativeWindow *win, int *w, int *h, int *format) {
  *w = win->set_w > 0 ? win->set_w : win->def_w;
  *h = win->set_h > 0 ? win->set_h : win->def_h;
  *format = win->set_format ? win->set_format : win->def_format;
  if (*w < 1) *w = 1;
  if (*h < 1) *h = 1;
  return 0;
}

static ANativeWindow *window_find(int id) {
  for (ANativeWindow *w = g_windows; w; w = w->next) {
    if (w->id == id) return w;
  }
  return NULL;
}

static void window_free(ANativeWindow *win) {
  for (int i = 0; i < SLOTS; i++) buffer_free(&win->slots[i]);
  free(win->scratch);
  free(win->tex);
  JNIEnv *env = env_here();
  if (env && win->kind == KIND_NONE && nw_class && m_closed) {
    // A Surface no view or reader consumes has nothing in the registry once its window is gone.
    jvalue arg = {.i = win->id};
    (*env)->CallStaticVoidMethodA(env, nw_class, m_closed, &arg);
    threw(env, "a window's end");
  }
  if (env && win->surface) (*env)->DeleteGlobalRef(env, win->surface);
  pthread_mutex_destroy(&win->mu);
  pthread_cond_destroy(&win->cv);
  pthread_mutex_destroy(&win->tex_mu);
  win->magic = 0;
  free(win);
}

void apksim_window_acquire(ANativeWindow *win) {
  pthread_mutex_lock(&g_lock);
  if (is_window_locked(win)) win->refs++;
  pthread_mutex_unlock(&g_lock);
}

// Drops one reference; the last one frees the window and its buffers.
static void drop_ref(ANativeWindow *win) {
  pthread_mutex_lock(&g_lock);
  if (!is_window_locked(win) || --win->refs > 0) {
    pthread_mutex_unlock(&g_lock);
    return;
  }
  for (ANativeWindow **p = &g_windows; *p; p = &(*p)->next) {
    if (*p == win) {
      *p = win->next;
      break;
    }
  }
  pthread_mutex_unlock(&g_lock);
  window_free(win);
}

void apksim_window_release(ANativeWindow *win) { drop_ref(win); }

int apksim_window_is(const void *p) {
  if (!p) return 0;
  pthread_mutex_lock(&g_lock);
  int is = is_window_locked(p);
  pthread_mutex_unlock(&g_lock);
  return is;
}

ANativeWindow *apksim_window_from_surface(void *venv, void *surface) {
  JNIEnv *env = venv;
  if (!env || !surface) return NULL;
  (*env)->GetJavaVM(env, &vm);
  if (!java_ready(env)) return NULL;
  jintArray info = (*env)->NewIntArray(env, 4);
  if (!info) return NULL;
  jvalue args[2] = {{.l = surface}, {.l = info}};
  jint id = (*env)->CallStaticIntMethodA(env, nw_class, m_register, args);
  jint v[4] = {0, 0, 0, 0};
  if (!threw(env, "ANativeWindow_fromSurface") && id) (*env)->GetIntArrayRegion(env, info, 0, 4, v);
  (*env)->DeleteLocalRef(env, info);
  if (!id) return NULL;
  pthread_mutex_lock(&g_lock);
  ANativeWindow *win = window_find(id);
  if (win) {
    // The size and format the registry answered are for a window made now. A window that exists has the ones the
    // consumer's own changes gave it (configure): this call's may be older than those.
    win->refs++;
  } else {
    win = calloc(1, sizeof *win);
    jobject ref = win ? (*env)->NewGlobalRef(env, surface) : NULL;
    if (!win || !ref) {
      free(win);
      pthread_mutex_unlock(&g_lock);
      return NULL;
    }
    win->magic = MAGIC;
    win->id = id;
    win->surface = ref;
    win->kind = v[0];
    win->def_w = v[1];
    win->def_h = v[2];
    win->def_format = v[3];
    pthread_mutex_init(&win->mu, NULL);
    cond_init(&win->cv);
    pthread_mutex_init(&win->tex_mu, NULL);
    // A view's Surface stays registered (and its last frame shown) until the view lets it go; any other is the
    // app's alone, and ends with its last reference.
    win->registry_ref = win->kind != KIND_NONE;
    win->refs = 1 + win->registry_ref;
    win->next = g_windows;
    g_windows = win;
  }
  pthread_mutex_unlock(&g_lock);
  return win;
}

int32_t apksim_window_width(ANativeWindow *win) {
  int w, h, f;
  pthread_mutex_lock(&win->mu);
  effective(win, &w, &h, &f);
  pthread_mutex_unlock(&win->mu);
  return w;
}

int32_t apksim_window_height(ANativeWindow *win) {
  int w, h, f;
  pthread_mutex_lock(&win->mu);
  effective(win, &w, &h, &f);
  pthread_mutex_unlock(&win->mu);
  return h;
}

int32_t apksim_window_format(ANativeWindow *win) {
  int w, h, f;
  pthread_mutex_lock(&win->mu);
  effective(win, &w, &h, &f);
  pthread_mutex_unlock(&win->mu);
  return f;
}

int apksim_window_set_geometry(ANativeWindow *win, int32_t width, int32_t height, int32_t format) {
  if (width < 0 || height < 0) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  win->set_w = width;
  win->set_h = height;
  if (format) win->set_format = format;
  pthread_mutex_unlock(&win->mu);
  return 0;
}

int apksim_window_set_format(ANativeWindow *win, int32_t format) {
  if (format < 0) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  win->set_format = format;
  pthread_mutex_unlock(&win->mu);
  return 0;
}

// A free buffer is one the window server has let go of; a producer that lets go of buffers faster than that waits for
// one, a few milliseconds at a time.
static Slot *take_free(ANativeWindow *win, int w, int h) {
  Slot *pick = NULL;
  for (int pass = 0; pass < 2 && !pick; pass++) {
    for (int i = 0; i < SLOTS; i++) {
      Slot *s = &win->slots[i];
      if (s->state != FREE) continue;
      int fits = s->pub.id && s->pub.width == w && s->pub.height == h;
      if (pass == 0 && !fits) continue;  // first the ones that need no new buffer
      if (s->pub.id && buffer_in_use(s)) continue;
      pick = s;
      break;
    }
  }
  return pick;
}

int apksim_window_dequeue(ANativeWindow *win, apksim_buffer **out) {
  if (!win || !out) return -EINVAL;
  int64_t deadline = mono_ms() + DEQUEUE_WAIT_MS;
  int64_t started = pace_counted(win) ? mono_ns() : 0;
  pthread_mutex_lock(&win->mu);
  for (;;) {
    if (win->abandoned) {
      pthread_mutex_unlock(&win->mu);
      return -ENODEV;
    }
    int w, h, f;
    effective(win, &w, &h, &f);
    Slot *s = take_free(win, w, h);
    if (s) {
      if (!s->pub.id || s->pub.width != w || s->pub.height != h) {
        int r = buffer_alloc(s, w, h);
        if (r) {
          pthread_mutex_unlock(&win->mu);
          return r;
        }
      }
      s->state = DEQUEUED;
      *out = &s->pub;
      pthread_mutex_unlock(&win->mu);
      if (started) pace_cost(&g_pace_wait_ns, mono_ns() - started);
      return 0;
    }
    // Nothing free: all three are held (one shown, the others with producers) or the window server still reads them.
    // Woken by a queue or a cancel; polled for the server, which tells nobody.
    if (mono_ms() >= deadline) {
      pthread_mutex_unlock(&win->mu);
      return -EBUSY;
    }
    cond_wait_ms(&win->cv, &win->mu, 2);
  }
}

static Slot *slot_of(ANativeWindow *win, apksim_buffer *buf) {
  for (int i = 0; i < SLOTS; i++) {
    if (&win->slots[i].pub == buf) return &win->slots[i];
  }
  return NULL;
}

int apksim_window_cancel(ANativeWindow *win, apksim_buffer *buf) {
  if (!win || !buf) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  Slot *s = slot_of(win, buf);
  if (!s || s->state != DEQUEUED) {
    pthread_mutex_unlock(&win->mu);
    return -EINVAL;
  }
  s->state = FREE;
  if (win->abandoned) buffer_free(s);
  pthread_cond_broadcast(&win->cv);
  pthread_mutex_unlock(&win->mu);
  return 0;
}

// Copies the frame a TextureView shows into memory of ours, tightly packed, so Java reads it after the window's lock is
// let go (the frame's buffer may go back to the producer, or be freed with the view). With tex_mu held; the buffer is
// the producer's until it is queued, so nothing of the window's is locked.
static int texture_copy(ANativeWindow *win, const Slot *front) {
  int w = front->pub.width, h = front->pub.height;
  size_t need = (size_t)w * h * 4, row;
  if (win->tex_size < need) {
    free(win->tex);
    win->tex = malloc(need);
    win->tex_size = win->tex ? need : 0;
  }
  if (!win->tex) return 0;
  const uint8_t *src = buffer_map(front, &row, 0);
  if (!src) return 0;
  for (int y = 0; y < h; y++) memcpy(win->tex + (size_t)y * w * 4, src + y * row, (size_t)w * 4);
  buffer_unmap(front, 0);
  return 1;
}

// Hands the copy to Java as the view's next picture. With tex_mu held.
static void texture_frame(ANativeWindow *win, int w, int h) {
  JNIEnv *env = env_here();
  if (!env) return;
  jobject buf = (*env)->NewDirectByteBuffer(env, win->tex, (jlong)w * h * 4);
  if (buf) {
    jvalue args[4] = {{.i = win->id}, {.l = buf}, {.i = w}, {.i = h}};
    (*env)->CallStaticVoidMethodA(env, nw_class, m_texture_frame, args);
    threw(env, "a TextureView's frame");
    (*env)->DeleteLocalRef(env, buf);
  }
}

// Copies the frame an ImageReader gets into memory of ours as RGBA, tightly packed, the order of an Image's plane. With
// tex_mu held, as texture_copy.
static int image_copy(ANativeWindow *win, const Slot *front) {
  int w = front->pub.width, h = front->pub.height;
  size_t need = (size_t)w * h * 4, row;
  if (win->tex_size < need) {
    free(win->tex);
    win->tex = malloc(need);
    win->tex_size = win->tex ? need : 0;
  }
  if (!win->tex) return 0;
  const uint8_t *src = buffer_map(front, &row, 0);
  if (!src) return 0;
  for (int y = 0; y < h; y++) {
    const uint32_t *s = (const uint32_t *)(src + y * row);
    uint32_t *d = (uint32_t *)(win->tex + (size_t)y * w * 4);
    for (int x = 0; x < w; x++) {
      uint32_t p = s[x];
      d[x] = (p & 0xff00ff00u) | (p & 0xff) << 16 | (p >> 16 & 0xff);
    }
  }
  buffer_unmap(front, 0);
  return 1;
}

// Hands the copy to Java as the reader's next Image. With tex_mu held.
static void image_frame(ANativeWindow *win, int w, int h, int64_t timestamp_ns) {
  JNIEnv *env = env_here();
  jobject buf = env ? (*env)->NewDirectByteBuffer(env, win->tex, (jlong)w * h * 4) : NULL;
  if (!buf) return;
  jvalue args[5] = {{.i = win->id}, {.l = buf}, {.i = w}, {.i = h}, {.j = timestamp_ns == APKSIM_TIMESTAMP_AUTO ? 0 : timestamp_ns}};
  (*env)->CallStaticVoidMethodA(env, nw_class, m_image_frame, args);
  threw(env, "an ImageReader's frame");
  (*env)->DeleteLocalRef(env, buf);
}

// A queued frame of a TextureView's or an ImageReader's window is copied out, one frame at a time (tex_mu: the copy is
// shared). A view shows the newest; a reader's buffer goes straight back to the free ones (the reader keeps its own
// copy, as many as its maxImages), so a producer never waits on an app that holds its Images. Called with tex_mu and mu
// held, which it releases. The copy is made with mu let go: the buffer is the producer's (DEQUEUED, which abandon leaves
// alone) until it is settled below, so a main thread laying the view out never waits for a frame to be copied.
static int queue_copied(ANativeWindow *win, Slot *s, int64_t timestamp_ns) {
  int w = s->pub.width, h = s->pub.height, image = win->kind == KIND_IMAGE_READER;
  pthread_mutex_unlock(&win->mu);
  int copied = image ? image_copy(win, s) : texture_copy(win, s);
  pthread_mutex_lock(&win->mu);
  int gone = win->abandoned;
  if (gone) {
    s->state = FREE;
    buffer_free(s);
  } else if (image) {
    s->state = FREE;
  } else {
    for (int i = 0; i < SLOTS; i++) {
      if (&win->slots[i] != s && win->slots[i].state == FRONT) win->slots[i].state = FREE;
    }
    s->state = FRONT;
  }
  pthread_cond_broadcast(&win->cv);
  pthread_mutex_unlock(&win->mu);
  if (copied && !gone) {
    if (image) image_frame(win, w, h, timestamp_ns);
    else texture_frame(win, w, h);
  }
  pthread_mutex_unlock(&win->tex_mu);
  return 0;
}

int apksim_window_queue(ANativeWindow *win, apksim_buffer *buf, int64_t timestamp_ns) {
  // Frames are shown as they come: a view's timestamp is not waited for. An ImageReader's Image carries it.
  if (!win || !buf) return -EINVAL;
  // tex_mu is taken before mu, always (the kind never changes).
  int copies = win->kind == KIND_TEXTURE_VIEW || win->kind == KIND_IMAGE_READER;
  if (copies) pthread_mutex_lock(&win->tex_mu);
  pthread_mutex_lock(&win->mu);
  Slot *s = slot_of(win, buf);
  if (!s || s->state != DEQUEUED) {
    pthread_mutex_unlock(&win->mu);
    if (copies) pthread_mutex_unlock(&win->tex_mu);
    return -EINVAL;
  }
  if (win->abandoned) {
    s->state = FREE;
    buffer_free(s);
    pthread_cond_broadcast(&win->cv);
    pthread_mutex_unlock(&win->mu);
    if (copies) pthread_mutex_unlock(&win->tex_mu);
    return -ENODEV;
  }
  win->frames++;
  if (pace_counted(win)) pace_frame();
  if (copies) return queue_copied(win, s, timestamp_ns);
  // Only the latest is kept: a buffer nobody took yet goes back to the free ones, and a view shows the newest at once.
  int keep = win->kind == KIND_NONE ? QUEUED : FRONT;
  for (int i = 0; i < SLOTS; i++) {
    if (&win->slots[i] != s && win->slots[i].state == keep) win->slots[i].state = FREE;
  }
  s->state = keep;
  int kind = win->kind, id = win->id;
  // The presenter takes its own reference to the buffer, and its work here is a few assignments and a message to the
  // window's thread: the ones that take time (a window recording's) come after mu is let go.
  if (kind == KIND_SURFACE_VIEW) presenter_call(PRESENT, win, s->pub.iosurface);
  pthread_cond_broadcast(&win->cv);
  pthread_mutex_unlock(&win->mu);
  if (kind == KIND_SURFACE_VIEW) {
    presenter_record(id);
    JNIEnv *env = env_here();
    if (env) {
      jvalue arg = {.i = id};
      (*env)->CallStaticVoidMethodA(env, nw_class, m_queued, &arg);
      threw(env, "a SurfaceView's frame");
    }
  }
  return 0;
}

// ---------------------------------------------------------------- the NDK's names

typedef struct {
  int32_t width, height, stride, format;
  void *bits;
  uint32_t reserved[6];
} WindowBuffer;  // ANativeWindow_Buffer
typedef struct {
  int32_t left, top, right, bottom;
} NativeRect;  // ARect

static ANativeWindow *a_from_surface(JNIEnv *env, jobject surface) { return apksim_window_from_surface(env, surface); }

static jobject a_to_surface(JNIEnv *env, ANativeWindow *win) {
  if (!env || !apksim_window_is(win)) return NULL;
  return (*env)->NewLocalRef(env, win->surface);
}

static void a_acquire(ANativeWindow *win) { apksim_window_acquire(win); }
static void a_release(ANativeWindow *win) {
  if (win) apksim_window_release(win);
}
static int32_t a_get_width(ANativeWindow *win) { return apksim_window_is(win) ? apksim_window_width(win) : -EINVAL; }
static int32_t a_get_height(ANativeWindow *win) { return apksim_window_is(win) ? apksim_window_height(win) : -EINVAL; }
static int32_t a_get_format(ANativeWindow *win) { return apksim_window_is(win) ? apksim_window_format(win) : -EINVAL; }
static int32_t a_set_geometry(ANativeWindow *win, int32_t w, int32_t h, int32_t format) {
  return apksim_window_is(win) ? apksim_window_set_geometry(win, w, h, format) : -EINVAL;
}
static int32_t a_accepted(ANativeWindow *win) { return apksim_window_is(win) ? 0 : -EINVAL; }  // transform, data space, frame rate
static int32_t a_data_space(ANativeWindow *win) { return apksim_window_is(win) ? 0 : -EINVAL; }  // HAL_DATASPACE_UNKNOWN
static void a_try_allocate(ANativeWindow *win) { (void)win; }

// RGBA, RGBX, RGB 888 or 565 into a BGRA buffer's rows.
static void convert_rows(const uint8_t *src, size_t src_row, int format, uint8_t *dst, size_t dst_row, int w, int h) {
  for (int y = 0; y < h; y++) {
    uint32_t *d = (uint32_t *)(dst + y * dst_row);
    if (format == 3 /* AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM */) {
      const uint8_t *s = src + y * src_row;
      for (int x = 0; x < w; x++) d[x] = 0xff000000u | (uint32_t)s[x * 3] << 16 | (uint32_t)s[x * 3 + 1] << 8 | s[x * 3 + 2];
    } else if (format == APKSIM_FORMAT_RGB_565) {
      const uint16_t *s = (const uint16_t *)(src + y * src_row);
      for (int x = 0; x < w; x++) {
        uint32_t p = s[x], r = (p >> 11) & 31, g = (p >> 5) & 63, b = p & 31;
        d[x] = 0xff000000u | (r << 3 | r >> 2) << 16 | (g << 2 | g >> 4) << 8 | (b << 3 | b >> 2);
      }
    } else {
      const uint32_t *s = (const uint32_t *)(src + y * src_row);
      uint32_t force = format == APKSIM_FORMAT_RGBX_8888 ? 0xff000000u : 0;
      for (int x = 0; x < w; x++) {
        uint32_t p = s[x];
        d[x] = (p & 0xff00ff00u) | (p & 0xff) << 16 | (p >> 16 & 0xff) | force;
      }
    }
  }
}

static int a_lock(ANativeWindow *win, WindowBuffer *out, NativeRect *dirty) {
  if (!apksim_window_is(win) || !out) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  int busy = win->locked != NULL;
  pthread_mutex_unlock(&win->mu);
  if (busy) return -EINVAL;
  apksim_buffer *buf;
  int r = apksim_window_dequeue(win, &buf);
  if (r < 0) return r;
  pthread_mutex_lock(&win->mu);
  int w, h, format;
  effective(win, &w, &h, &format);
  if (format != APKSIM_FORMAT_RGB_565 && format != APKSIM_FORMAT_RGBX_8888) format = APKSIM_FORMAT_RGBA_8888;
  w = buf->width;
  h = buf->height;
  size_t need = (size_t)w * h * (format == APKSIM_FORMAT_RGB_565 ? 2 : 4);
  if (win->scratch_w != w || win->scratch_h != h || win->scratch_format != format || !win->scratch) {
    free(win->scratch);
    win->scratch = calloc(1, need);
    win->scratch_size = win->scratch ? need : 0;
    win->scratch_w = w;
    win->scratch_h = h;
    win->scratch_format = format;
  }
  if (!win->scratch) {
    pthread_mutex_unlock(&win->mu);
    apksim_window_cancel(win, buf);
    return -ENOMEM;
  }
  win->locked = slot_of(win, buf);
  memset(out, 0, sizeof *out);
  out->width = w;
  out->height = h;
  out->stride = w;
  out->format = format;
  out->bits = win->scratch;
  if (dirty) *dirty = (NativeRect){0, 0, w, h};  // the whole window: what was drawn before is kept in the memory
  win->locked_at_ns = pace_counted(win) ? mono_ns() : 0;
  pthread_mutex_unlock(&win->mu);
  return 0;
}

static int a_unlock_and_post(ANativeWindow *win) {
  if (!apksim_window_is(win)) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  Slot *s = win->locked;
  if (!s) {
    pthread_mutex_unlock(&win->mu);
    return -EINVAL;
  }
  int w = win->scratch_w, h = win->scratch_h, format = win->scratch_format;
  int64_t locked_at = win->locked_at_ns, converting = locked_at ? mono_ns() : 0;
  pthread_mutex_unlock(&win->mu);
  // The whole frame is converted with no lock held: the buffer is the producer's (DEQUEUED), and the memory it is
  // converted from is not touched while `locked` is set (a lock in the meantime is refused).
  size_t row;
  uint8_t *dst = buffer_map(s, &row, 1);
  if (dst) {
    convert_rows(win->scratch, (size_t)w * (format == APKSIM_FORMAT_RGB_565 ? 2 : 4), format, dst, row, w, h);
    buffer_unmap(s, 1);
  }
  if (locked_at) {
    pthread_mutex_lock(&g_pace_mu);
    g_pace_draw_ns += (uint64_t)(converting - locked_at);
    g_pace_convert_ns += (uint64_t)(mono_ns() - converting);
    g_pace_draws++;
    pthread_mutex_unlock(&g_pace_mu);
  }
  pthread_mutex_lock(&win->mu);
  win->locked = NULL;
  pthread_mutex_unlock(&win->mu);
  return apksim_window_queue(win, &s->pub, APKSIM_TIMESTAMP_AUTO);
}

static void *ahb_lookup(const char *name);

void *nativewindow_lookup(const char *name) {
  if (strncmp(name, "ANativeWindow_", 14)) return ahb_lookup(name);
  static const struct {
    const char *name;
    void *fn;
  } table[] = {
      {"fromSurface", (void *)a_from_surface}, {"toSurface", (void *)a_to_surface}, {"acquire", (void *)a_acquire},
      {"release", (void *)a_release}, {"getWidth", (void *)a_get_width}, {"getHeight", (void *)a_get_height},
      {"getFormat", (void *)a_get_format}, {"setBuffersGeometry", (void *)a_set_geometry}, {"lock", (void *)a_lock},
      {"unlockAndPost", (void *)a_unlock_and_post}, {"setBuffersTransform", (void *)a_accepted},
      {"setBuffersDataSpace", (void *)a_accepted}, {"getBuffersDataSpace", (void *)a_data_space},
      {"setFrameRate", (void *)a_accepted}, {"setFrameRateWithChangeStrategy", (void *)a_accepted},
      {"tryAllocateBuffers", (void *)a_try_allocate},
  };
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++) {
    if (!strcmp(name + 14, table[i].name)) return table[i].fn;
  }
  return NULL;
}

// ---------------------------------------------------------------- AHardwareBuffer

typedef struct {
  uint32_t width, height, layers, format;
  uint64_t usage;
  uint32_t stride, rfu0;
  uint64_t rfu1;
} HardwareBufferDesc;  // AHardwareBuffer_Desc
typedef struct {
  void *data;
  uint32_t pixelStride, rowStride;
} HardwarePlane;
typedef struct {
  uint32_t planeCount;
  HardwarePlane planes[4];
} HardwarePlanes;  // AHardwareBuffer_Planes

// AHARDWAREBUFFER_FORMAT_*: the ones with a layout of one plane that an app writes with the CPU.
enum { AHB_RGBA_8888 = 1, AHB_RGBX_8888 = 2, AHB_RGB_888 = 3, AHB_RGB_565 = 4, AHB_BLOB = 0x21 };
// AHARDWAREBUFFER_USAGE_CPU_READ_MASK and _CPU_WRITE_MASK.
#define AHB_CPU_READ 0xfull
#define AHB_CPU_WRITE 0xf0ull

// A buffer an app allocates for itself or gets from a Java HardwareBuffer. `mem` is what the app locks: the buffer's
// own format, rows of `stride` pixels, the only copy of the CPU's contents. `store` is the same size in the order the
// window server and ANGLE take (B, G, R, A), which unlock brings up to date after a write: what a consumer that wants
// an IOSurface of the buffer is given. A BLOB has no store.
struct AHardwareBuffer {
  uint32_t magic;
  int refs;  // under g_lock
  struct AHardwareBuffer *next;
  uint64_t id;
  HardwareBufferDesc desc;  // stride in pixels
  size_t bytes_per_pixel;
  Slot store;
  uint8_t *mem;
  size_t mem_size;
  int locked;  // 0, 1 for reading, 2 for writing
  pthread_mutex_t mu;
  // The Java HardwareBuffer of this buffer (its mNativeObject, and the object itself, weakly), when there is one.
  jlong java_key;
  jweak java_ref;
  int java_owned;  // a reference of the buffer's is held for that object
};
typedef struct AHardwareBuffer AHardwareBuffer;

#define AHB_MAGIC 0x42684841u
static AHardwareBuffer *g_ahbs;
static _Atomic uint64_t g_next_ahb = 1;

static int ahb_format_ok(uint32_t format) {
  return format == AHB_RGBA_8888 || format == AHB_RGBX_8888 || format == AHB_RGB_888 || format == AHB_RGB_565 || format == AHB_BLOB;
}

static size_t ahb_bytes_per_pixel(uint32_t format) {
  return format == AHB_RGBA_8888 || format == AHB_RGBX_8888 ? 4 : format == AHB_RGB_888 ? 3 : format == AHB_RGB_565 ? 2 : 1;
}

// Whether the description can be allocated: sizes a bitmap can have, one layer, a format above.
static int ahb_desc_ok(const HardwareBufferDesc *d) {
  if (!d || !d->width || !d->height || d->width > 16384 || d->height > 16384 || d->layers > 1 || !ahb_format_ok(d->format)) return 0;
  return d->format != AHB_BLOB || d->height == 1;
}

// Whether `p` is a live buffer; with g_lock held.
static int ahb_is_locked(const void *p) {
  for (AHardwareBuffer *b = g_ahbs; b; b = b->next) {
    if (b == p) return b->magic == AHB_MAGIC;
  }
  return 0;
}

static AHardwareBuffer *ahb_new(const HardwareBufferDesc *d) {
  if (!ahb_desc_ok(d)) return NULL;
  AHardwareBuffer *b = calloc(1, sizeof *b);
  if (!b) return NULL;
  b->magic = AHB_MAGIC;
  b->refs = 1;
  b->desc = *d;
  b->desc.layers = 1;
  b->desc.rfu0 = 0;
  b->desc.rfu1 = 0;
  // Rows end on 16 pixels, as a device's usually end on a larger boundary: an app that takes the stride to be the width
  // is wrong there, and wrong here.
  b->desc.stride = d->format == AHB_BLOB ? d->width : (d->width + 15) & ~15u;
  b->bytes_per_pixel = ahb_bytes_per_pixel(d->format);
  b->mem_size = (size_t)b->desc.stride * d->height * b->bytes_per_pixel;
  b->mem = calloc(1, b->mem_size);
  pthread_mutex_init(&b->mu, NULL);
  if (!b->mem || (d->format != AHB_BLOB && buffer_alloc(&b->store, (int)d->width, (int)d->height))) {
    free(b->mem);
    pthread_mutex_destroy(&b->mu);
    free(b);
    return NULL;
  }
  if (b->store.pub.id) atomic_fetch_sub(&g_buffers, 1);  // a hardware buffer's store is not one of a window's buffers

  b->id = atomic_fetch_add(&g_next_ahb, 1);
  pthread_mutex_lock(&g_lock);
  b->next = g_ahbs;
  g_ahbs = b;
  pthread_mutex_unlock(&g_lock);
  return b;
}

static void ahb_free(AHardwareBuffer *b) {
  JNIEnv *env = b->java_ref ? env_here() : NULL;
  if (env) (*env)->DeleteWeakGlobalRef(env, b->java_ref);
  if (b->store.pub.id) atomic_fetch_add(&g_buffers, 1);  // buffer_free counts it as a window's
  buffer_free(&b->store);
  free(b->mem);
  pthread_mutex_destroy(&b->mu);
  b->magic = 0;
  free(b);
}

static void ahb_acquire(AHardwareBuffer *b) {
  pthread_mutex_lock(&g_lock);
  if (ahb_is_locked(b)) b->refs++;
  pthread_mutex_unlock(&g_lock);
}

static void ahb_release(AHardwareBuffer *b) {
  pthread_mutex_lock(&g_lock);
  if (!ahb_is_locked(b) || --b->refs > 0) {
    pthread_mutex_unlock(&g_lock);
    return;
  }
  for (AHardwareBuffer **p = &g_ahbs; *p; p = &(*p)->next) {
    if (*p == b) {
      *p = b->next;
      break;
    }
  }
  pthread_mutex_unlock(&g_lock);
  ahb_free(b);
}

static int ahb_is(const void *p) {
  if (!p) return 0;
  pthread_mutex_lock(&g_lock);
  int is = ahb_is_locked(p);
  pthread_mutex_unlock(&g_lock);
  return is;
}

static int ahb_allocate(const HardwareBufferDesc *desc, AHardwareBuffer **out) {
  AHardwareBuffer *b = out ? ahb_new(desc) : NULL;
  if (!b) return -EINVAL;
  *out = b;
  return 0;
}

static void ahb_describe(const AHardwareBuffer *b, HardwareBufferDesc *out) {
  if (ahb_is(b) && out) *out = b->desc;
}

int apksim_hardware_buffer_describe(const void *ahb, void **iosurface, int32_t *width, int32_t *height, int32_t *format) {
  if (!ahb_is(ahb)) return -EINVAL;
  const AHardwareBuffer *b = ahb;
  if (b->desc.format == AHB_BLOB || !b->store.pub.id) return -EINVAL;
  if (iosurface) *iosurface = b->store.pub.iosurface;
  if (width) *width = (int32_t)b->desc.width;
  if (height) *height = (int32_t)b->desc.height;
#ifdef __APPLE__
  if (format) *format = b->store.pub.format;
#else
  if (format) *format = (int32_t)b->desc.format;
#endif
  return 0;
}

static int ahb_get_id(const AHardwareBuffer *b, uint64_t *out) {
  if (!ahb_is(b) || !out) return -EINVAL;
  *out = b->id;
  return 0;
}

static int ahb_is_supported(const HardwareBufferDesc *d) { return ahb_desc_ok(d); }

// What lock hands out: the buffer's memory, for the usage's CPU access. A usage the buffer was not allocated for, or a
// buffer that is locked already, is an error, as on a device.
static int ahb_lock_mem(AHardwareBuffer *b, uint64_t usage, void **out) {
  if (!ahb_is(b) || !out) return -EINVAL;
  int read = (usage & AHB_CPU_READ) != 0, write = (usage & AHB_CPU_WRITE) != 0;
  if ((!read && !write) || (read && !(b->desc.usage & AHB_CPU_READ)) || (write && !(b->desc.usage & AHB_CPU_WRITE))) return -EINVAL;
  pthread_mutex_lock(&b->mu);
  if (b->locked) {
    pthread_mutex_unlock(&b->mu);
    return -EBUSY;
  }
  b->locked = write ? 2 : 1;
  pthread_mutex_unlock(&b->mu);
  *out = b->mem;
  return 0;
}

// The store follows the memory: with the rows converted into B, G, R, A.
static void ahb_sync_store(AHardwareBuffer *b) {
  if (b->desc.format == AHB_BLOB || !b->store.pub.id) return;
  size_t row;
  uint8_t *dst = buffer_map(&b->store, &row, 1);
  if (!dst) return;
  convert_rows(b->mem, (size_t)b->desc.stride * b->bytes_per_pixel, (int)b->desc.format, dst, row, (int)b->desc.width, (int)b->desc.height);
  buffer_unmap(&b->store, 1);
}

static int ahb_unlock(AHardwareBuffer *b, int32_t *fence) {
  if (!ahb_is(b)) return -EINVAL;
  pthread_mutex_lock(&b->mu);
  int was = b->locked;
  b->locked = 0;
  if (was == 2) ahb_sync_store(b);
  pthread_mutex_unlock(&b->mu);
  if (fence) *fence = -1;  // the write is complete
  return was ? 0 : -EINVAL;
}

static int ahb_lock(AHardwareBuffer *b, uint64_t usage, int32_t fence, const NativeRect *rect, void **out) {
  (void)fence;
  (void)rect;  // the whole buffer is mapped
  return ahb_lock_mem(b, usage, out);
}

static int ahb_lock_and_get_info(AHardwareBuffer *b, uint64_t usage, int32_t fence, const NativeRect *rect, void **out, int32_t *bytes_per_pixel,
                                 int32_t *bytes_per_stride) {
  int r = ahb_lock(b, usage, fence, rect, out);
  if (r) return r;
  if (bytes_per_pixel) *bytes_per_pixel = (int32_t)b->bytes_per_pixel;
  if (bytes_per_stride) *bytes_per_stride = (int32_t)(b->desc.stride * b->bytes_per_pixel);
  return 0;
}

static int ahb_lock_planes(AHardwareBuffer *b, uint64_t usage, int32_t fence, const NativeRect *rect, HardwarePlanes *out) {
  void *data;
  if (!out) return -EINVAL;
  int r = ahb_lock(b, usage, fence, rect, &data);
  if (r) return r;
  memset(out, 0, sizeof *out);
  out->planeCount = 1;
  out->planes[0].data = data;
  out->planes[0].pixelStride = (uint32_t)b->bytes_per_pixel;
  out->planes[0].rowStride = (uint32_t)(b->desc.stride * b->bytes_per_pixel);
  return 0;
}

// ---- the Java HardwareBuffer of a buffer

static jclass hb_class;
static jfieldID hb_native;
static jmethodID hb_create, hb_width, hb_height, hb_format, hb_layers, hb_usage;

// android.hardware.HardwareBuffer's members, once. Robolectric's HardwareBuffer has no pixels or address of its own, only
// the size, format and usage, so the two are tied here (mNativeObject, which names it) and the pixels follow the buffer.
static int hb_ready(JNIEnv *env, jobject sample) {
  static pthread_mutex_t once = PTHREAD_MUTEX_INITIALIZER;
  static int tried;
  pthread_mutex_lock(&once);
  if (!tried) {
    tried = 1;
    (*env)->GetJavaVM(env, &vm);
    jclass c = sample ? (*env)->GetObjectClass(env, sample) : runtime_class(env, "android.hardware.HardwareBuffer");
    if (c) {
      hb_native = (*env)->GetFieldID(env, c, "mNativeObject", "J");
      hb_create = (*env)->GetStaticMethodID(env, c, "create", "(IIIIJ)Landroid/hardware/HardwareBuffer;");
      hb_width = (*env)->GetMethodID(env, c, "getWidth", "()I");
      hb_height = (*env)->GetMethodID(env, c, "getHeight", "()I");
      hb_format = (*env)->GetMethodID(env, c, "getFormat", "()I");
      hb_layers = (*env)->GetMethodID(env, c, "getLayers", "()I");
      hb_usage = (*env)->GetMethodID(env, c, "getUsage", "()J");
      if (!(*env)->ExceptionCheck(env)) hb_class = (*env)->NewGlobalRef(env, c);
    }
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionDescribe(env);
      (*env)->ExceptionClear(env);
    }
    // Closing a HardwareBuffer lets go of its AHardwareBuffer only once the shadows know there can be one.
    jclass layers = hb_class ? runtime_class(env, "dev.apksim.WindowLayers") : NULL;
    jmethodID on = layers ? (*env)->GetStaticMethodID(env, layers, "nativeWindows", "(Z)V") : NULL;
    if (on) (*env)->CallStaticVoidMethod(env, layers, on, JNI_TRUE);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  }
  pthread_mutex_unlock(&once);
  return hb_class != NULL;
}

// A buffer whose Java object is gone no longer holds the reference it took for it.
static void ahb_sweep(JNIEnv *env) {
  for (;;) {
    AHardwareBuffer *dead = NULL;
    jweak ref = NULL;
    int owned = 0;
    pthread_mutex_lock(&g_lock);
    for (AHardwareBuffer *b = g_ahbs; b && !dead; b = b->next) {
      if (b->java_ref && (*env)->IsSameObject(env, b->java_ref, NULL)) dead = b;
    }
    if (dead) {
      ref = dead->java_ref;
      owned = dead->java_owned;
      dead->java_ref = NULL;
      dead->java_key = 0;
      dead->java_owned = 0;
    }
    pthread_mutex_unlock(&g_lock);
    if (!dead) return;
    (*env)->DeleteWeakGlobalRef(env, ref);
    if (owned) ahb_release(dead);
  }
}

static void ahb_bind_java(JNIEnv *env, AHardwareBuffer *b, jobject jbuf, int owned) {
  jlong key = (*env)->GetLongField(env, jbuf, hb_native);
  jweak ref = (*env)->NewWeakGlobalRef(env, jbuf);
  pthread_mutex_lock(&g_lock);
  jweak old = b->java_ref;
  b->java_ref = ref;
  b->java_key = key;
  if (owned && !b->java_owned) {
    b->java_owned = 1;
    b->refs++;
  }
  pthread_mutex_unlock(&g_lock);
  if (old) (*env)->DeleteWeakGlobalRef(env, old);
}

// The buffer a Java HardwareBuffer stands for: the one tied to it, or a new one of its size, format and usage (its
// pixels zero) that lives as long as the Java object does. NULL for a description that cannot be allocated.
// The buffer of ours a Java HardwareBuffer is bound to, or NULL: none is made for it here.
static AHardwareBuffer *ahb_bound(JNIEnv *env, jobject jbuf) {
  if (!env || !jbuf || !hb_ready(env, jbuf)) return NULL;
  (*env)->GetJavaVM(env, &vm);
  ahb_sweep(env);
  jlong key = (*env)->GetLongField(env, jbuf, hb_native);
  pthread_mutex_lock(&g_lock);
  for (AHardwareBuffer *b = g_ahbs; b; b = b->next) {
    if (b->java_ref && b->java_key == key) {
      pthread_mutex_unlock(&g_lock);
      return b;
    }
  }
  pthread_mutex_unlock(&g_lock);
  return NULL;
}

static AHardwareBuffer *ahb_of_java(JNIEnv *env, jobject jbuf) {
  AHardwareBuffer *bound = ahb_bound(env, jbuf);
  if (bound || !env || !jbuf || !hb_ready(env, jbuf)) return bound;
  HardwareBufferDesc d = {0};
  d.width = (uint32_t)(*env)->CallIntMethod(env, jbuf, hb_width);
  d.height = (uint32_t)(*env)->CallIntMethod(env, jbuf, hb_height);
  d.format = (uint32_t)(*env)->CallIntMethod(env, jbuf, hb_format);
  d.layers = (uint32_t)(*env)->CallIntMethod(env, jbuf, hb_layers);
  d.usage = (uint64_t)(*env)->CallLongMethod(env, jbuf, hb_usage);
  if (threw(env, "AHardwareBuffer_fromHardwareBuffer")) return NULL;
  AHardwareBuffer *b = ahb_new(&d);
  if (b) {
    ahb_bind_java(env, b, jbuf, 1);
    ahb_release(b);  // the one ahb_new made is the caller's, who has none: the Java object's is the one that is left
  }
  return b;
}

// AHardwareBuffer_fromHardwareBuffer: no reference of the caller's, valid while the Java object is.
static AHardwareBuffer *ahb_from_hardware_buffer(JNIEnv *env, jobject jbuf) { return ahb_of_java(env, jbuf); }

// AHardwareBuffer_toHardwareBuffer: the Java object of the buffer, made on the first call and the same while it lives.
static jobject ahb_to_hardware_buffer(JNIEnv *env, AHardwareBuffer *b) {
  if (!env || !ahb_is(b) || !hb_ready(env, NULL)) return NULL;
  (*env)->GetJavaVM(env, &vm);
  ahb_sweep(env);
  pthread_mutex_lock(&g_lock);
  jweak existing = b->java_ref;
  pthread_mutex_unlock(&g_lock);
  if (existing) {
    jobject live = (*env)->NewLocalRef(env, existing);
    if (live) return live;
  }
  jobject jbuf = (*env)->CallStaticObjectMethod(env, hb_class, hb_create, (jint)b->desc.width, (jint)b->desc.height, (jint)b->desc.format,
                                                (jint)b->desc.layers, (jlong)b->desc.usage);
  if (threw(env, "AHardwareBuffer_toHardwareBuffer") || !jbuf) return NULL;
  ahb_bind_java(env, b, jbuf, 1);
  return jbuf;
}

// ---- the table

static void *ahb_lookup(const char *name) {
  if (strncmp(name, "AHardwareBuffer_", 16)) return NULL;
  static const struct {
    const char *name;
    void *fn;
  } table[] = {
      {"allocate", (void *)ahb_allocate}, {"acquire", (void *)ahb_acquire}, {"release", (void *)ahb_release},
      {"describe", (void *)ahb_describe}, {"getId", (void *)ahb_get_id}, {"isSupported", (void *)ahb_is_supported},
      {"lock", (void *)ahb_lock}, {"lockAndGetInfo", (void *)ahb_lock_and_get_info}, {"lockPlanes", (void *)ahb_lock_planes},
      {"unlock", (void *)ahb_unlock}, {"fromHardwareBuffer", (void *)ahb_from_hardware_buffer},
      {"toHardwareBuffer", (void *)ahb_to_hardware_buffer},
  };
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++) {
    if (!strcmp(name + 16, table[i].name)) return table[i].fn;
  }
  return NULL;
}

// ---------------------------------------------------------------- composing a capture

// The source's pixel at a destination pixel's place, over the destination's (premultiplied B, G, R, A).
static inline uint32_t over(uint32_t s, uint32_t d) {
  uint32_t a = s >> 24;
  if (a == 255) return s;
  if (a == 0) return d;
  uint32_t ia = 255 - a, out = 0;
  for (int shift = 0; shift < 32; shift += 8) {
    uint32_t v = ((s >> shift) & 0xff) + (((d >> shift) & 0xff) * ia + 127) / 255;
    out |= (v > 255 ? 255 : v) << shift;
  }
  return out;
}

// What of a window a capture draws: its latest frame, and where its view is.
typedef struct {
  Slot front;  // a copy of the slot; on the Mac the buffer is retained
  int px, py, pw, ph;
  uint32_t force;
} Shown;

// The window's latest frame and place, or 0 when it has none to show. With mu held.
static int shown_take(const ANativeWindow *win, Shown *out) {
  const Slot *front = NULL;
  for (int i = 0; i < SLOTS; i++) {
    if (win->slots[i].state == FRONT) front = &win->slots[i];
  }
  if (!front || !front->pub.id || !win->placed || win->pw <= 0 || win->ph <= 0) return 0;
  out->front = *front;
  out->px = win->px;
  out->py = win->py;
  out->pw = win->pw;
  out->ph = win->ph;
  out->force = opaque_format(win->set_format ? win->set_format : win->def_format) ? 0xff000000u : 0;
#ifdef __APPLE__
  CFRetain((IOSurfaceRef)out->front.pub.iosurface);
#endif
  return 1;
}

static void shown_drop(Shown *sh) {
#ifdef __APPLE__
  CFRelease((IOSurfaceRef)sh->front.pub.iosurface);
#else
  (void)sh;
#endif
}

// Draws a window's latest frame, scaled to where its view is, over `out` (w x h, tightly packed).
static void blit_over(uint8_t *out, int w, int h, const Shown *v) {
  size_t row;
  const uint8_t *src = buffer_map(&v->front, &row, 0);
  if (!src) return;
  int src_w = v->front.pub.width, src_h = v->front.pub.height;
  int x0 = v->px < 0 ? 0 : v->px, y0 = v->py < 0 ? 0 : v->py;
  int x1 = v->px + v->pw > w ? w : v->px + v->pw, y1 = v->py + v->ph > h ? h : v->py + v->ph;
  for (int y = y0; y < y1; y++) {
    const uint32_t *s = (const uint32_t *)(src + (size_t)((int64_t)(y - v->py) * src_h / v->ph) * row);
    uint32_t *d = (uint32_t *)out + (size_t)y * w;
    if (src_w == v->pw) {
      for (int x = x0; x < x1; x++) d[x] = over(s[x - v->px] | v->force, d[x]);
    } else {
      for (int x = x0; x < x1; x++) d[x] = over(s[(int64_t)(x - v->px) * src_w / v->pw] | v->force, d[x]);
    }
  }
  buffer_unmap(&v->front, 0);
}

// Draws the window, if its view is below (on_top 0) or above the app's frame. On the Mac the frame is copied from a
// retained buffer with no lock of the window held: a producer queueing, or a view being laid out, waits for none of it.
static void compose_layer(ANativeWindow *win, uint8_t *out, int w, int h, int on_top) {
  Shown sh;
  pthread_mutex_lock(&win->mu);
  int take = !win->abandoned && win->on_top == on_top && shown_take(win, &sh);
#ifdef __APPLE__
  pthread_mutex_unlock(&win->mu);
  if (!take) return;
  blit_over(out, w, h, &sh);
  shown_drop(&sh);
#else
  if (take) blit_over(out, w, h, &sh);  // the memory may be freed by a window's end: read with mu held
  pthread_mutex_unlock(&win->mu);
#endif
}

// The screen a SurfaceView's frames and the app's frame make together: the views below the app's frame (its pixels over
// theirs, which shows through the holes the views punch), then the ones above. Each side is stacked as the window's
// layers are (simwindow.m): by the views' places in the drawing order (NativeWindows.place), a newer window over an older
// one of the same place. `frame` and `out` are w x h of B, G, R, A.
// Answers how many views it drew, 0 (and `out` untouched) when no view has a frame to show.
int nativewindow_compose(const uint8_t *frame, uint8_t *out, int w, int h) {
  ANativeWindow *list[64];  // bottom first
  int order[64];
  int n = 0;
  pthread_mutex_lock(&g_lock);
  for (ANativeWindow *win = g_windows; win && n < 64; win = win->next) {  // newest first
    pthread_mutex_lock(&win->mu);
    int shown = win->kind == KIND_SURFACE_VIEW && win->placed && !win->abandoned && win->frames;
    int at = win->order;
    pthread_mutex_unlock(&win->mu);
    if (!shown) continue;
    win->refs++;
    int i = 0;
    while (i < n && order[i] < at) i++;
    memmove(list + i + 1, list + i, (size_t)(n - i) * sizeof *list);
    memmove(order + i + 1, order + i, (size_t)(n - i) * sizeof *order);
    list[i] = win;
    order[i] = at;
    n++;
  }
  pthread_mutex_unlock(&g_lock);
  if (!n) return 0;
  memset(out, 0, (size_t)w * h * 4);
  for (int i = 0; i < n; i++) compose_layer(list[i], out, w, h, 0);
  const uint32_t *f = (const uint32_t *)frame;
  uint32_t *o = (uint32_t *)out;
  for (size_t i = 0, count = (size_t)w * h; i < count; i++) o[i] = over(f[i], o[i]);
  for (int i = 0; i < n; i++) {
    compose_layer(list[i], out, w, h, 1);
    drop_ref(list[i]);
  }
  return n;
}

// ---------------------------------------------------------------- dev.apksim.surface.NativeWindows

// The consumer is gone: its buffers go, and the registry's reference with them.
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_abandon(JNIEnv *env, jclass c, jint id) {
  (void)env;
  (void)c;
  pthread_mutex_lock(&g_lock);
  ANativeWindow *win = window_find(id);
  int drop = 0;
  if (win) {
    win->refs++;  // while this runs
    drop = win->registry_ref;
    win->registry_ref = 0;
  }
  pthread_mutex_unlock(&g_lock);
  if (!win) return;
  pthread_mutex_lock(&win->mu);
  win->abandoned = 1;
  // A buffer a producer holds is freed when it comes back (queue, cancel, unlockAndPost).
  for (int i = 0; i < SLOTS; i++) {
    if (win->slots[i].state != DEQUEUED) {
      win->slots[i].state = FREE;
      buffer_free(&win->slots[i]);
    }
  }
  if (win->kind == KIND_SURFACE_VIEW) presenter_call(REMOVE, win, NULL);
  pthread_cond_broadcast(&win->cv);
  pthread_mutex_unlock(&win->mu);
  if (drop) drop_ref(win);
  drop_ref(win);
}

// The consumer's size or format changed (a SurfaceView's fixed size, a layout, SurfaceHolder.setFormat): the next dequeue
// gets the new one.
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_configure(JNIEnv *env, jclass c, jint id, jint width, jint height,
                                                                       jint format) {
  (void)env;
  (void)c;
  // The window's lock is taken with g_lock let go: the producers' calls look windows up under g_lock.
  pthread_mutex_lock(&g_lock);
  ANativeWindow *win = window_find(id);
  if (win) win->refs++;
  pthread_mutex_unlock(&g_lock);
  if (!win) return;
  pthread_mutex_lock(&win->mu);
  win->def_w = width;
  win->def_h = height;
  win->def_format = format;
  pthread_mutex_unlock(&win->mu);
  drop_ref(win);
}

// Where the view is in the display, whether its window is above the app's, and its place among the other views: the
// presenter lays the frame out there, and captures compose it there.
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_place(JNIEnv *env, jclass c, jint id, jint x, jint y, jint w, jint h,
                                                                   jboolean on_top, jint order) {
  (void)env;
  (void)c;
  pthread_mutex_lock(&g_lock);
  ANativeWindow *win = window_find(id);
  if (win) win->refs++;
  pthread_mutex_unlock(&g_lock);
  if (!win) return;
  pthread_mutex_lock(&win->mu);
  win->placed = 1;
  win->px = x;
  win->py = y;
  win->pw = w;
  win->ph = h;
  win->on_top = on_top;
  win->order = order;
  if (!win->abandoned && win->kind == KIND_SURFACE_VIEW) presenter_call(PLACE, win, NULL);
  pthread_mutex_unlock(&win->mu);
  drop_ref(win);
}

// simwindow.m's function for the window's layers (SimWindow.nativeSurfacePresenter), or 0: a run with no window.
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_bind(JNIEnv *env, jclass c, jlong presenter) {
  (void)env;
  (void)c;
  atomic_store(&g_presenter, (void *)(intptr_t)presenter);
}

// What nativewindow holds, for the `video` report.
JNIEXPORT jstring JNICALL Java_dev_apksim_surface_NativeWindows_report(JNIEnv *env, jclass c) {
  (void)c;
  char text[2048];
  size_t at = 0;
  int count = 0;
  pthread_mutex_lock(&g_lock);
  for (ANativeWindow *w = g_windows; w; w = w->next) count++;
  at += (size_t)snprintf(text, sizeof text, "windows=%d buffers=%ld", count, atomic_load(&g_buffers));
  for (ANativeWindow *w = g_windows; w && at < sizeof text - 160; w = w->next) {
    pthread_mutex_lock(&w->mu);
    int held = 0, ew, eh, ef;
    for (int i = 0; i < SLOTS; i++) held += w->slots[i].pub.id != 0;
    effective(w, &ew, &eh, &ef);
    at += (size_t)snprintf(text + at, sizeof text - at, " [id=%d kind=%s %dx%d format=%d buffers=%d refs=%d frames=%llu%s%s]", w->id,
                           w->kind == KIND_SURFACE_VIEW ? "SurfaceView" : w->kind == KIND_TEXTURE_VIEW ? "TextureView" : w->kind == KIND_IMAGE_READER ? "ImageReader" : "none", ew, eh,
                           ef, held, w->refs, (unsigned long long)w->frames, w->abandoned ? " abandoned" : "",
                           w->placed ? (w->on_top ? " placed above" : " placed below") : " not placed");
    pthread_mutex_unlock(&w->mu);
  }
  int ahbs = 0;
  for (AHardwareBuffer *b = g_ahbs; b; b = b->next) ahbs++;
  if (ahbs && at < sizeof text - 40) snprintf(text + at, sizeof text - at, " hardwarebuffers=%d", ahbs);
  pthread_mutex_unlock(&g_lock);
  return (*env)->NewStringUTF(env, text);
}

// The frames producers queued for the screen since the last call with the same `which` (0: `fps`, 1: `frames`): the rate,
// the spread of the intervals between them, the ones that missed a 120 Hz frame, and where a frame's time went on
// average (waiting for a free buffer, the producer's drawing between lock and unlockAndPost, the conversion in
// unlockAndPost; the last two only for producers that use ANativeWindow_lock).
JNIEXPORT jstring JNICALL Java_dev_apksim_surface_NativeWindows_pacing(JNIEnv *env, jclass c, jint which) {
  (void)c;
  enum { ON_PACE_US = 9500, MISSED_60_US = 16700 };  // 9 ms is still a 120 Hz frame: the clock steps in 1 ms
  int64_t now = mono_ns();
  uint32_t *sorted = NULL;
  uint64_t frames, n_intervals, wait, draw, convert, draws, from;
  int64_t since;
  pthread_mutex_lock(&g_pace_mu);
  from = g_pace_cursor[which].intervals;
  since = g_pace_cursor[which].ns;
  frames = g_pace_frames - g_pace_cursor[which].frames;
  n_intervals = g_pace_intervals - from;
  wait = g_pace_wait_ns - g_pace_cursor[which].wait_ns;
  draw = g_pace_draw_ns - g_pace_cursor[which].draw_ns;
  convert = g_pace_convert_ns - g_pace_cursor[which].convert_ns;
  draws = g_pace_draws - g_pace_cursor[which].draws;
  if (n_intervals > PACE_RING) {
    from = g_pace_intervals - PACE_RING;
    n_intervals = PACE_RING;
  }
  sorted = n_intervals ? malloc(n_intervals * sizeof *sorted) : NULL;
  for (uint64_t i = 0; sorted && i < n_intervals; i++) sorted[i] = g_pace_us[(from + i) % PACE_RING];
  g_pace_cursor[which].frames = g_pace_frames;
  g_pace_cursor[which].intervals = g_pace_intervals;
  g_pace_cursor[which].wait_ns = g_pace_wait_ns;
  g_pace_cursor[which].draw_ns = g_pace_draw_ns;
  g_pace_cursor[which].convert_ns = g_pace_convert_ns;
  g_pace_cursor[which].draws = g_pace_draws;
  g_pace_cursor[which].ns = now;
  pthread_mutex_unlock(&g_pace_mu);
  char text[400];
  double secs = since ? (double)(now - since) / 1e9 : 0;
  int at = snprintf(text, sizeof text, "producers: fps=%.1f frames=%llu", secs > 0 ? (double)frames / secs : 0, (unsigned long long)frames);
  if (sorted) {
    qsort(sorted, n_intervals, sizeof *sorted, cmp_u32);
    uint64_t late = 0, missed = 0;
    for (uint64_t i = 0; i < n_intervals; i++) {
      late += sorted[i] > ON_PACE_US;
      missed += sorted[i] > MISSED_60_US;
    }
    at += snprintf(text + at, sizeof text - (size_t)at, " interval p50=%.1fms p95=%.1fms p99=%.1fms max=%.1fms, later than 9.5ms: %llu, than 16.7ms: %llu",
                   sorted[n_intervals / 2] / 1e3, sorted[n_intervals * 95 / 100] / 1e3, sorted[n_intervals * 99 / 100] / 1e3,
                   sorted[n_intervals - 1] / 1e3, (unsigned long long)late, (unsigned long long)missed);
    free(sorted);
  }
  if (frames) at += snprintf(text + at, sizeof text - (size_t)at, " | per frame: dequeue=%.2fms", wait / 1e6 / (double)frames);
  if (draws) snprintf(text + at, sizeof text - (size_t)at, " draw=%.2fms convert=%.2fms", draw / 1e6 / (double)draws, convert / 1e6 / (double)draws);
  return (*env)->NewStringUTF(env, text);
}

// Composes the capture of a frame (direct buffers of w x h pixels, B, G, R, A): how many views were drawn into `out`.
JNIEXPORT jint JNICALL Java_dev_apksim_surface_NativeWindows_compose(JNIEnv *env, jclass c, jobject frame, jobject out, jint w, jint h) {
  (void)c;
  uint8_t *f = (*env)->GetDirectBufferAddress(env, frame), *o = (*env)->GetDirectBufferAddress(env, out);
  if (!f || !o || (*env)->GetDirectBufferCapacity(env, frame) < (jlong)w * h * 4 || (*env)->GetDirectBufferCapacity(env, out) < (jlong)w * h * 4) return 0;
  return nativewindow_compose(f, o, w, h);
}

// ---------------------------------------------------------------- dev.apksim.surface.NativeWindows: Java producers

// A window for a Java Surface, for code that renders in Java (EGL14 over a pbuffer), with one reference the caller owns
// (closeWindow); its size in `size`. 0 when the Surface is not valid.
JNIEXPORT jlong JNICALL Java_dev_apksim_surface_NativeWindows_openWindow(JNIEnv *env, jclass c, jobject surface, jintArray size) {
  if (!nativewindows_bind(env, c)) return 0;
  ANativeWindow *win = apksim_window_from_surface(env, surface);
  if (!win) return 0;
  jint v[2] = {apksim_window_width(win), apksim_window_height(win)};
  (*env)->SetIntArrayRegion(env, size, 0, 2, v);
  return (jlong)(intptr_t)win;
}

JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_closeWindow(JNIEnv *env, jclass c, jlong window) {
  (void)env;
  (void)c;
  apksim_window_release((ANativeWindow *)(intptr_t)window);
}

// The size of the next buffers, as ANativeWindow_setBuffersGeometry asks it.
JNIEXPORT jint JNICALL Java_dev_apksim_surface_NativeWindows_setWindowSize(JNIEnv *env, jclass c, jlong window, jint width, jint height) {
  (void)env;
  (void)c;
  ANativeWindow *win = (ANativeWindow *)(intptr_t)window;
  return apksim_window_is(win) ? apksim_window_set_geometry(win, width, height, 0) : -EINVAL;
}

// A frame of w x h pixels is queued as the window's next: `gl` frames are what a Java renderer read back (R, G, B, A, the
// bottom row first, as glReadPixels answers), the others what a Java Canvas drew (B, G, R, A, the top row first, as Skia
// lays out a Bitmap here). 0, or a negative errno (-ENODEV once the consumer is gone, -EBUSY when no buffer was free).
static jint post_frame(ANativeWindow *win, const uint8_t *src, int w, int h, int gl) {
  apksim_buffer *buf;
  int r = apksim_window_dequeue(win, &buf);
  if (r < 0) return r;
  pthread_mutex_lock(&win->mu);
  Slot *s = slot_of(win, buf);
  pthread_mutex_unlock(&win->mu);
  // Converted with no lock held: the buffer is this producer's (DEQUEUED) until it is queued or cancelled.
  size_t row = 0;
  uint8_t *dst = s ? buffer_map(s, &row, 1) : NULL;
  if (dst) {
    int cw = w < buf->width ? w : buf->width, ch = h < buf->height ? h : buf->height;
    for (int y = 0; y < ch; y++) {
      uint32_t *to = (uint32_t *)(dst + y * row);
      if (gl) {
        const uint32_t *from = (const uint32_t *)(src + (size_t)(h - 1 - y) * w * 4);
        for (int x = 0; x < cw; x++) {
          uint32_t p = from[x];
          to[x] = (p & 0xff00ff00u) | (p & 0xff) << 16 | (p >> 16 & 0xff);
        }
      } else {
        memcpy(to, src + (size_t)y * w * 4, (size_t)cw * 4);
      }
    }
    buffer_unmap(s, 1);
  }
  if (!dst) {
    apksim_window_cancel(win, buf);
    return -ENOMEM;
  }
  return apksim_window_queue(win, buf, APKSIM_TIMESTAMP_AUTO);
}

static jint post_direct(JNIEnv *env, jlong window, jobject pixels, jint w, jint h, int gl) {
  ANativeWindow *win = (ANativeWindow *)(intptr_t)window;
  const uint8_t *src = (*env)->GetDirectBufferAddress(env, pixels);
  if (!apksim_window_is(win) || !src || w < 1 || h < 1 || (*env)->GetDirectBufferCapacity(env, pixels) < (jlong)w * h * 4) return -EINVAL;
  return post_frame(win, src, w, h, gl);
}

// A frame a Java renderer read back: R, G, B, A, the bottom row first.
JNIEXPORT jint JNICALL Java_dev_apksim_surface_NativeWindows_post(JNIEnv *env, jclass c, jlong window, jobject rgba, jint w, jint h) {
  (void)c;
  return post_direct(env, window, rgba, w, h, 1);
}

// A frame a Java Canvas drew: B, G, R, A, the top row first.
JNIEXPORT jint JNICALL Java_dev_apksim_surface_NativeWindows_postBitmap(JNIEnv *env, jclass c, jlong window, jobject bgra, jint w, jint h) {
  (void)c;
  return post_direct(env, window, bgra, w, h, 0);
}

// The size the window's next buffers have now (a consumer's configure changes it), into `size`; false when it is not a window.
JNIEXPORT jboolean JNICALL Java_dev_apksim_surface_NativeWindows_windowSize(JNIEnv *env, jclass c, jlong window, jintArray size) {
  (void)c;
  ANativeWindow *win = (ANativeWindow *)(intptr_t)window;
  if (!apksim_window_is(win)) return JNI_FALSE;
  jint v[2] = {apksim_window_width(win), apksim_window_height(win)};
  (*env)->SetIntArrayRegion(env, size, 0, 2, v);
  return JNI_TRUE;
}

// The pixels of a Java HardwareBuffer (an Image's, from an ImageReader): w x h of R, G, B, A, tightly packed, become what
// native code sees through AHardwareBuffer_fromHardwareBuffer and lock.
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_setHardwareBufferPixels(JNIEnv *env, jclass c, jobject jbuf, jobject rgba, jint w,
                                                                                      jint h) {
  (void)c;
  AHardwareBuffer *b = ahb_of_java(env, jbuf);
  const uint8_t *src = (*env)->GetDirectBufferAddress(env, rgba);
  if (!b || !src || b->desc.format == AHB_BLOB || (*env)->GetDirectBufferCapacity(env, rgba) < (jlong)w * h * 4) return;
  pthread_mutex_lock(&b->mu);
  int cw = w < (int)b->desc.width ? w : (int)b->desc.width, ch = h < (int)b->desc.height ? h : (int)b->desc.height;
  size_t row = (size_t)b->desc.stride * b->bytes_per_pixel;
  for (int y = 0; y < ch; y++) {
    const uint8_t *from = src + (size_t)y * w * 4;
    uint8_t *to = b->mem + y * row;
    for (int x = 0; x < cw; x++) {
      if (b->desc.format == AHB_RGB_565) {
        ((uint16_t *)to)[x] = (uint16_t)((from[x * 4] >> 3) << 11 | (from[x * 4 + 1] >> 2) << 5 | from[x * 4 + 2] >> 3);
      } else if (b->desc.format == AHB_RGB_888) {
        memcpy(to + x * 3, from + x * 4, 3);
      } else {
        memcpy(to + x * 4, from + x * 4, 4);
      }
    }
  }
  ahb_sync_store(b);
  pthread_mutex_unlock(&b->mu);
}

// The reverse: the pixels native code wrote into a Java HardwareBuffer's buffer (or the zeros of one it never wrote) as w x h
// of R, G, B, A, tightly packed, into `rgba`, for Bitmap.wrapHardwareBuffer. False for a buffer with no pixels.
JNIEXPORT jboolean JNICALL Java_dev_apksim_surface_NativeWindows_getHardwareBufferPixels(JNIEnv *env, jclass c, jobject jbuf, jobject rgba) {
  (void)c;
  // Only a buffer native code made or wrote has pixels here: one the app made in Java gets no buffer of ours from this.
  AHardwareBuffer *b = ahb_bound(env, jbuf);
  uint8_t *dst = (*env)->GetDirectBufferAddress(env, rgba);
  if (!b || !dst || b->desc.format == AHB_BLOB) return JNI_FALSE;
  int w = (int)b->desc.width, h = (int)b->desc.height;
  if ((*env)->GetDirectBufferCapacity(env, rgba) < (jlong)w * h * 4) return JNI_FALSE;
  pthread_mutex_lock(&b->mu);
  size_t row = (size_t)b->desc.stride * b->bytes_per_pixel;
  for (int y = 0; y < h; y++) {
    const uint8_t *from = b->mem + y * row;
    uint8_t *to = dst + (size_t)y * w * 4;
    for (int x = 0; x < w; x++) {
      if (b->desc.format == AHB_RGB_565) {
        uint32_t p = ((const uint16_t *)from)[x], r = (p >> 11) & 31, g = (p >> 5) & 63, bl = p & 31;
        to[x * 4] = (uint8_t)(r << 3 | r >> 2);
        to[x * 4 + 1] = (uint8_t)(g << 2 | g >> 4);
        to[x * 4 + 2] = (uint8_t)(bl << 3 | bl >> 2);
        to[x * 4 + 3] = 255;
      } else if (b->desc.format == AHB_RGB_888) {
        memcpy(to + x * 4, from + x * 3, 3);
        to[x * 4 + 3] = 255;
      } else {
        memcpy(to + x * 4, from + x * 4, 4);
        if (b->desc.format == AHB_RGBX_8888) to[x * 4 + 3] = 255;
      }
    }
  }
  pthread_mutex_unlock(&b->mu);
  return JNI_TRUE;
}

// A Java HardwareBuffer was closed: the buffer let go of its reference for the object now, not when the object is collected
// (a frame's buffer is megabytes, and a producer makes one per frame).
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_closeHardwareBuffer(JNIEnv *env, jclass c, jlong key) {
  (void)c;
  if (!key) return;
  AHardwareBuffer *found = NULL;
  jweak ref = NULL;
  int owned = 0;
  pthread_mutex_lock(&g_lock);
  for (AHardwareBuffer *b = g_ahbs; b && !found; b = b->next) {
    if (b->java_ref && b->java_key == key) found = b;
  }
  if (found) {
    ref = found->java_ref;
    owned = found->java_owned;
    found->java_ref = NULL;
    found->java_key = 0;
    found->java_owned = 0;
  }
  pthread_mutex_unlock(&g_lock);
  if (!found) return;
  (*env)->DeleteWeakGlobalRef(env, ref);
  if (owned) ahb_release(found);
}
