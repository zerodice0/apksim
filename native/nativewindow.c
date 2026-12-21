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
// compose over the app's frame (nativewindow_compose); a TextureView's goes to Java as a picture on each queue.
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

#include "elfloader.h"
#include "nativewindow.h"

enum { SLOTS = 3 };
enum { FREE, DEQUEUED, QUEUED, FRONT };
// The consumer of a window (dev.apksim.surface.Surfaces.NONE, SURFACE_VIEW, TEXTURE_VIEW).
enum { KIND_NONE, KIND_SURFACE_VIEW, KIND_TEXTURE_VIEW };
// The NDK's WINDOW_FORMAT_*, which are AHARDWAREBUFFER_FORMAT_*, as nativewindow.h's APKSIM_FORMAT_*.
// How long a dequeue waits for a free buffer, and for the window server to let go of one.
enum { DEQUEUE_WAIT_MS = 100 };
// What simwindow.m's presenter is asked to do (the same numbers there).
enum { PRESENT = 1, PLACE = 2, REMOVE = 3 };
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
  uint8_t *scratch;
  size_t scratch_size;
  int scratch_w, scratch_h, scratch_format;
  // Where the consumer shows the window, in display pixels.
  int placed, px, py, pw, ph, on_top;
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

// ---------------------------------------------------------------- Java

static JavaVM *vm;
static jclass nw_class;
static jmethodID m_register, m_queued, m_texture_frame;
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

// Loads dev.apksim.surface.NativeWindows through the loader of the runtime's own classes (the calling thread's may be one
// the app made), once, on the first window asked for.
static int java_ready(JNIEnv *env) {
  static pthread_mutex_t once = PTHREAD_MUTEX_INITIALIZER;
  static int tried;
  pthread_mutex_lock(&once);
  if (!tried) {
    tried = 1;
    jclass elf = elf_loader_class();
    jclass cls = elf ? (*env)->FindClass(env, "java/lang/Class") : NULL;
    jclass cl = cls ? (*env)->FindClass(env, "java/lang/ClassLoader") : NULL;
    jmethodID get_loader = cls ? (*env)->GetMethodID(env, cls, "getClassLoader", "()Ljava/lang/ClassLoader;") : NULL;
    jmethodID load = cl ? (*env)->GetMethodID(env, cl, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : NULL;
    jobject loader = get_loader ? (*env)->CallObjectMethodA(env, elf, get_loader, NULL) : NULL;
    jstring name = loader ? (*env)->NewStringUTF(env, "dev.apksim.surface.NativeWindows") : NULL;
    jvalue by_name[1] = {{.l = name}};
    jclass nw = name && load ? (jclass)(*env)->CallObjectMethodA(env, loader, load, by_name) : NULL;
    if (nw && !(*env)->ExceptionCheck(env)) {
      m_register = (*env)->GetStaticMethodID(env, nw, "register", "(Landroid/view/Surface;[I)I");
      m_queued = (*env)->GetStaticMethodID(env, nw, "queued", "(I)V");
      m_texture_frame = (*env)->GetStaticMethodID(env, nw, "textureFrame", "(ILjava/nio/ByteBuffer;II)V");
      if (!(*env)->ExceptionCheck(env)) nw_class = (*env)->NewGlobalRef(env, nw);
    }
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionDescribe(env);
      (*env)->ExceptionClear(env);
    }
    if (!nw_class) fprintf(stderr, "[apksim] no dev.apksim.surface.NativeWindows: ANativeWindow_fromSurface will fail\n");
  }
  pthread_mutex_unlock(&once);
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
  void (*present)(int, int, void *, int, int, int, int, int) = atomic_load(&g_presenter);
  if (!present) return;
  int flags = (win->on_top ? FLAG_ON_TOP : 0) | (opaque_format(win->set_format ? win->set_format : win->def_format) ? FLAG_OPAQUE : 0);
  present(op, win->id, surface, win->px, win->py, win->pw, win->ph, flags);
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
    pthread_mutex_init(&win->mu, NULL);
    pthread_cond_init(&win->cv, NULL);
    pthread_mutex_init(&win->tex_mu, NULL);
    // A view's Surface stays registered (and its last frame shown) until the view lets it go; any other is the
    // app's alone, and ends with its last reference.
    win->registry_ref = win->kind != KIND_NONE;
    win->refs = 1 + win->registry_ref;
    win->next = g_windows;
    g_windows = win;
  }
  pthread_mutex_unlock(&g_lock);
  pthread_mutex_lock(&win->mu);
  win->def_w = v[1];
  win->def_h = v[2];
  win->def_format = v[3];
  pthread_mutex_unlock(&win->mu);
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
  struct timespec deadline;
  clock_gettime(CLOCK_REALTIME, &deadline);
  deadline.tv_nsec += DEQUEUE_WAIT_MS * 1000000L;
  deadline.tv_sec += deadline.tv_nsec / 1000000000L;
  deadline.tv_nsec %= 1000000000L;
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
      return 0;
    }
    // Nothing free: all three are held (one shown, the others with producers) or the window server still reads them.
    // Woken by a queue or a cancel; polled for the server, which tells nobody.
    struct timespec poll;
    clock_gettime(CLOCK_REALTIME, &poll);
    poll.tv_nsec += 2 * 1000000L;
    poll.tv_sec += poll.tv_nsec / 1000000000L;
    poll.tv_nsec %= 1000000000L;
    if (poll.tv_sec > deadline.tv_sec || (poll.tv_sec == deadline.tv_sec && poll.tv_nsec > deadline.tv_nsec)) {
      pthread_mutex_unlock(&win->mu);
      return -EBUSY;
    }
    pthread_cond_timedwait(&win->cv, &win->mu, &poll);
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
// let go (the frame's buffer may go back to the producer, or be freed with the view). With mu and tex_mu held.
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

int apksim_window_queue(ANativeWindow *win, apksim_buffer *buf, int64_t timestamp_ns) {
  (void)timestamp_ns;  // frames are shown as they come
  if (!win || !buf) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  Slot *s = slot_of(win, buf);
  if (!s || s->state != DEQUEUED) {
    pthread_mutex_unlock(&win->mu);
    return -EINVAL;
  }
  if (win->abandoned) {
    s->state = FREE;
    buffer_free(s);
    pthread_cond_broadcast(&win->cv);
    pthread_mutex_unlock(&win->mu);
    return -ENODEV;
  }
  win->frames++;
  // Only the latest is kept: a buffer nobody took yet goes back to the free ones, and a view shows the newest at once.
  int keep = win->kind == KIND_NONE ? QUEUED : FRONT;
  for (int i = 0; i < SLOTS; i++) {
    if (&win->slots[i] != s && win->slots[i].state == keep) win->slots[i].state = FREE;
  }
  s->state = keep;
  int kind = win->kind, id = win->id;
  if (kind == KIND_SURFACE_VIEW) presenter_call(PRESENT, win, s->pub.iosurface);
  pthread_cond_broadcast(&win->cv);
  if (kind == KIND_TEXTURE_VIEW) {
    // Copied while the buffer is still the window's latest (a producer queueing again from another thread waits here).
    pthread_mutex_lock(&win->tex_mu);
    int copied = texture_copy(win, s), w = s->pub.width, h = s->pub.height;
    pthread_mutex_unlock(&win->mu);
    if (copied) texture_frame(win, w, h);
    pthread_mutex_unlock(&win->tex_mu);
  } else {
    pthread_mutex_unlock(&win->mu);
  }
  if (kind == KIND_SURFACE_VIEW) {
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

// RGBA, RGBX or 565 into a BGRA buffer's rows.
static void convert_rows(const uint8_t *src, size_t src_row, int format, uint8_t *dst, size_t dst_row, int w, int h) {
  for (int y = 0; y < h; y++) {
    uint32_t *d = (uint32_t *)(dst + y * dst_row);
    if (format == APKSIM_FORMAT_RGB_565) {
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
  pthread_mutex_unlock(&win->mu);
  return 0;
}

static int a_unlock_and_post(ANativeWindow *win) {
  if (!apksim_window_is(win)) return -EINVAL;
  pthread_mutex_lock(&win->mu);
  Slot *s = win->locked;
  win->locked = NULL;
  if (!s) {
    pthread_mutex_unlock(&win->mu);
    return -EINVAL;
  }
  int w = win->scratch_w, h = win->scratch_h, format = win->scratch_format;
  size_t row;
  uint8_t *dst = buffer_map(s, &row, 1);
  if (dst) {
    convert_rows(win->scratch, (size_t)w * (format == APKSIM_FORMAT_RGB_565 ? 2 : 4), format, dst, row, w, h);
    buffer_unmap(s, 1);
  }
  pthread_mutex_unlock(&win->mu);
  return apksim_window_queue(win, &s->pub, APKSIM_TIMESTAMP_AUTO);
}

void *nativewindow_lookup(const char *name) {
  if (strncmp(name, "ANativeWindow_", 14)) return NULL;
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

// Draws a window's latest frame, scaled to where its view is, over `out` (w x h, tightly packed).
static void blit_over(uint8_t *out, int w, int h, ANativeWindow *win) {
  const Slot *front = NULL;
  for (int i = 0; i < SLOTS; i++) {
    if (win->slots[i].state == FRONT) front = &win->slots[i];
  }
  if (!front || !win->placed || win->pw <= 0 || win->ph <= 0) return;
  size_t row;
  const uint8_t *src = buffer_map(front, &row, 0);
  if (!src) return;
  int sw = front->pub.width, sh = front->pub.height;
  uint32_t force = opaque_format(win->set_format ? win->set_format : win->def_format) ? 0xff000000u : 0;
  int x0 = win->px < 0 ? 0 : win->px, y0 = win->py < 0 ? 0 : win->py;
  int x1 = win->px + win->pw > w ? w : win->px + win->pw, y1 = win->py + win->ph > h ? h : win->py + win->ph;
  for (int y = y0; y < y1; y++) {
    const uint32_t *s = (const uint32_t *)(src + (size_t)((int64_t)(y - win->py) * sh / win->ph) * row);
    uint32_t *d = (uint32_t *)out + (size_t)y * w;
    if (sw == win->pw) {
      for (int x = x0; x < x1; x++) d[x] = over(s[x - win->px] | force, d[x]);
    } else {
      for (int x = x0; x < x1; x++) d[x] = over(s[(int64_t)(x - win->px) * sw / win->pw] | force, d[x]);
    }
  }
  buffer_unmap(front, 0);
}

// The screen a SurfaceView's frames and the app's frame make together: the views below the app's frame (its pixels over
// theirs, which shows through the holes the views punch), then the ones above. `frame` and `out` are w x h of B, G, R, A.
// Answers how many views it drew, 0 (and `out` untouched) when no view has a frame to show.
int nativewindow_compose(const uint8_t *frame, uint8_t *out, int w, int h) {
  ANativeWindow *list[64];
  int n = 0;
  pthread_mutex_lock(&g_lock);
  for (ANativeWindow *win = g_windows; win && n < 64; win = win->next) {
    pthread_mutex_lock(&win->mu);
    int shown = win->kind == KIND_SURFACE_VIEW && win->placed && !win->abandoned && win->frames;
    pthread_mutex_unlock(&win->mu);
    if (!shown) continue;
    win->refs++;
    list[n++] = win;
  }
  pthread_mutex_unlock(&g_lock);
  if (!n) return 0;
  memset(out, 0, (size_t)w * h * 4);
  for (int i = 0; i < n; i++) {
    pthread_mutex_lock(&list[i]->mu);
    if (!list[i]->on_top && !list[i]->abandoned) {
      blit_over(out, w, h, list[i]);
    }
    pthread_mutex_unlock(&list[i]->mu);
  }
  const uint32_t *f = (const uint32_t *)frame;
  uint32_t *o = (uint32_t *)out;
  for (size_t i = 0, count = (size_t)w * h; i < count; i++) o[i] = over(f[i], o[i]);
  for (int i = 0; i < n; i++) {
    pthread_mutex_lock(&list[i]->mu);
    if (list[i]->on_top && !list[i]->abandoned) blit_over(out, w, h, list[i]);
    pthread_mutex_unlock(&list[i]->mu);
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
  pthread_mutex_lock(&g_lock);
  ANativeWindow *win = window_find(id);
  if (win) {
    pthread_mutex_lock(&win->mu);
    win->def_w = width;
    win->def_h = height;
    win->def_format = format;
    pthread_mutex_unlock(&win->mu);
  }
  pthread_mutex_unlock(&g_lock);
}

// Where the view is in the display, and whether its window is above the app's: the presenter lays the frame out there,
// and captures compose it there.
JNIEXPORT void JNICALL Java_dev_apksim_surface_NativeWindows_place(JNIEnv *env, jclass c, jint id, jint x, jint y, jint w, jint h,
                                                                   jboolean on_top) {
  (void)env;
  (void)c;
  pthread_mutex_lock(&g_lock);
  ANativeWindow *win = window_find(id);
  if (win) {
    pthread_mutex_lock(&win->mu);
    win->placed = 1;
    win->px = x;
    win->py = y;
    win->pw = w;
    win->ph = h;
    win->on_top = on_top;
    if (!win->abandoned && win->kind == KIND_SURFACE_VIEW) presenter_call(PLACE, win, NULL);
    pthread_mutex_unlock(&win->mu);
  }
  pthread_mutex_unlock(&g_lock);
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
                           w->kind == KIND_SURFACE_VIEW ? "SurfaceView" : w->kind == KIND_TEXTURE_VIEW ? "TextureView" : "none", ew, eh,
                           ef, held, w->refs, (unsigned long long)w->frames, w->abandoned ? " abandoned" : "",
                           w->placed ? (w->on_top ? " placed above" : " placed below") : " not placed");
    pthread_mutex_unlock(&w->mu);
  }
  pthread_mutex_unlock(&g_lock);
  return (*env)->NewStringUTF(env, text);
}

// Composes the capture of a frame (direct buffers of w x h pixels, B, G, R, A): how many views were drawn into `out`.
JNIEXPORT jint JNICALL Java_dev_apksim_surface_NativeWindows_compose(JNIEnv *env, jclass c, jobject frame, jobject out, jint w, jint h) {
  (void)c;
  uint8_t *f = (*env)->GetDirectBufferAddress(env, frame), *o = (*env)->GetDirectBufferAddress(env, out);
  if (!f || !o || (*env)->GetDirectBufferCapacity(env, frame) < (jlong)w * h * 4 || (*env)->GetDirectBufferCapacity(env, out) < (jlong)w * h * 4) return 0;
  return nativewindow_compose(f, o, w, h);
}
