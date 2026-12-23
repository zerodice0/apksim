// EGL for loaded ELF code (an app's libflutter.so, a game engine) and for the Java bindings, over a real library: ANGLE on
// Metal on the Mac, Mesa's libEGL and libGLESv2 on Linux. gles_procs.c (generated) has the GLES functions.
//
// - The library is loaded once, by the first call that needs a display (or by Java's dev.apksim.gl.Gl). A GL call before
//   that does nothing, as one without a context would: an app that only calls glGetError never maps ANGLE.
// - The display is ANGLE's Metal one on the Mac (the default one is desktop OpenGL, rendering.md "GLES (offscreen)"), and
//   the same one for Java and for native code.
// - On the Mac ANGLE keeps the programs it links on disk (shadercache.c): a launch loads them instead of compiling.
// - On the Mac a link does not wait for Metal to compile its shaders (metaldefer.c): the first draw with them does.
// - A window surface is a pbuffer of the window's size: ANGLE and Mesa's surfaceless platform have no windows. The pbuffer's
//   own handle is the EGLSurface, so eglMakeCurrent and the queries are the library's. eglSwapBuffers copies what the
//   pbuffer holds into the window's next buffer (the window contract below) and queues it: on the Mac a flipped blit into
//   an IOSurface that ANGLE renders to (a render straight into it would be upside down: GL row 0 is the IOSurface's
//   row 0, and a window buffer's row 0 is the top), on Linux a read-back into the buffer's memory. A multisampled config's
//   pbuffer is resolved into a single-sampled texture first (a blit cannot flip or scale a multisampled source).
// - ANGLE's Metal display is not thread safe (its sampler state cache is an unlocked map): on the Mac every call into the
//   library takes one lock. Calls that wait for the GPU (glFinish, glClientWaitSync, eglClientWaitSync) flush under it and
//   wait without it. Code in this file calls the library directly: the lock is not recursive.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "egl_angle.h"
#include "nativewindow.h"
#ifdef __APPLE__
#include "shadercache.h"
#endif

// Until the surfaces' implementation (nativewindow.h's functions) is linked in, these stand in: no pointer is a window.
__attribute__((weak)) int apksim_window_is(const void *p) { return 0; }
__attribute__((weak)) void apksim_window_acquire(ANativeWindow *win) {}
__attribute__((weak)) void apksim_window_release(ANativeWindow *win) {}
__attribute__((weak)) int32_t apksim_window_width(ANativeWindow *win) { return 0; }
__attribute__((weak)) int32_t apksim_window_height(ANativeWindow *win) { return 0; }
__attribute__((weak)) int apksim_window_dequeue(ANativeWindow *win, apksim_buffer **out) { return -ENODEV; }
__attribute__((weak)) int apksim_window_queue(ANativeWindow *win, apksim_buffer *buf, int64_t timestamp_ns) { return -ENODEV; }
__attribute__((weak)) int apksim_window_cancel(ANativeWindow *win, apksim_buffer *buf) { return -ENODEV; }
__attribute__((weak)) int apksim_window_set_format(ANativeWindow *win, int32_t format) { return -ENOSYS; }
__attribute__((weak)) int apksim_hardware_buffer_describe(const void *ahb, void **iosurface, int32_t *width, int32_t *height, int32_t *format) { return -ENOSYS; }

// A window's buffers are IOSurfaces on the Mac and memory on Linux. EGL_ANGLE_MEMORY_BUFFERS makes the Mac's memory ones too
// (for testing that path with ANGLE).
#if defined __APPLE__ && !defined EGL_ANGLE_MEMORY_BUFFERS
#define IOSURFACE_BUFFERS 1
#endif

// ---------------------------------------------------------------- EGL's types and values, as the NDK's headers have them
typedef int32_t EGLint;
typedef unsigned int EGLBoolean, EGLenum;
typedef intptr_t EGLAttrib;
typedef uint64_t EGLTime;
typedef int64_t EGLnsecsANDROID;
typedef void *EGLDisplay, *EGLConfig, *EGLSurface, *EGLContext, *EGLSync, *EGLImage, *EGLClientBuffer;

enum {
  EGL_FALSE = 0, EGL_TRUE = 1, EGL_NONE = 0x3038, EGL_SUCCESS = 0x3000, EGL_NOT_INITIALIZED = 0x3001, EGL_BAD_ACCESS = 0x3002,
  EGL_BAD_ALLOC = 0x3003, EGL_BAD_NATIVE_WINDOW = 0x300B, EGL_SURFACE_TYPE = 0x3033, EGL_PBUFFER_BIT = 1, EGL_WINDOW_BIT = 4,
  EGL_WIDTH = 0x3057, EGL_HEIGHT = 0x3056, EGL_RECORDABLE_ANDROID = 0x3142, EGL_GL_COLORSPACE = 0x309D,
  EGL_CONTEXT_CLIENT_VERSION = 0x3098, EGL_DRAW = 0x3059, EGL_READ = 0x305A, EGL_BACK_BUFFER = 0x3084,
  EGL_PLATFORM_ANGLE_ANGLE = 0x3202, EGL_PLATFORM_ANGLE_TYPE_ANGLE = 0x3203, EGL_PLATFORM_ANGLE_TYPE_METAL_ANGLE = 0x3489,
  EGL_IOSURFACE_ANGLE = 0x3454, EGL_IOSURFACE_PLANE_ANGLE = 0x345A, EGL_TEXTURE_RECTANGLE_ANGLE = 0x345B,
  EGL_TEXTURE_TYPE_ANGLE = 0x345C, EGL_TEXTURE_INTERNAL_FORMAT_ANGLE = 0x345D, EGL_BIND_TO_TEXTURE_TARGET_ANGLE = 0x348D,
  EGL_TEXTURE_FORMAT = 0x3080, EGL_TEXTURE_TARGET = 0x3081, EGL_TEXTURE_RGBA = 0x305E, EGL_TEXTURE_2D = 0x305F, EGL_SAMPLES = 0x3031,
  EGL_SYNC_FLUSH_COMMANDS_BIT = 1,
  EGL_BAD_PARAMETER = 0x300C, EGL_RED_SIZE = 0x3024, EGL_GREEN_SIZE = 0x3023, EGL_BLUE_SIZE = 0x3022, EGL_ALPHA_SIZE = 0x3021,
  EGL_COLOR_COMPONENT_TYPE_EXT = 0x3339, EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT = 0x333B,
  EGL_NATIVE_BUFFER_ANDROID = 0x3140, EGL_DEVICE_EXT = 0x322C, EGL_METAL_DEVICE_ANGLE = 0x34A6, EGL_METAL_TEXTURE_ANGLE = 0x34A7,
};
#define EGL_NO_SURFACE ((EGLSurface)0)
#define EGL_NO_CONTEXT ((EGLContext)0)
#define EGL_NO_DISPLAY ((EGLDisplay)0)

// ---------------------------------------------------------------- the library
// The functions this file calls itself, resolved when the library is loaded.
static struct {
  void *(*eglGetProcAddress)(const char *);
  EGLDisplay (*eglGetPlatformDisplayEXT)(EGLenum, void *, const EGLint *);
  EGLDisplay (*eglGetDisplay)(void *);
  const char *(*eglQueryString)(EGLDisplay, EGLint);
  EGLBoolean (*eglChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
  EGLBoolean (*eglGetConfigAttrib)(EGLDisplay, EGLConfig, EGLint, EGLint *);
  EGLSurface (*eglCreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
  EGLSurface (*eglCreatePbufferFromClientBuffer)(EGLDisplay, EGLenum, EGLClientBuffer, EGLConfig, const EGLint *);
  EGLBoolean (*eglDestroySurface)(EGLDisplay, EGLSurface);
  EGLContext (*eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
  EGLBoolean (*eglDestroyContext)(EGLDisplay, EGLContext);
  EGLBoolean (*eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
  EGLContext (*eglGetCurrentContext)(void);
  EGLDisplay (*eglGetCurrentDisplay)(void);
  EGLSurface (*eglGetCurrentSurface)(EGLint);
  EGLBoolean (*eglSwapBuffers)(EGLDisplay, EGLSurface);
  EGLBoolean (*eglBindTexImage)(EGLDisplay, EGLSurface, EGLint);
  EGLBoolean (*eglQuerySurface)(EGLDisplay, EGLSurface, EGLint, EGLint *);
  void (*glGetIntegerv)(unsigned, int *);
  void (*glViewport)(int, int, int, int);
  void (*glScissor)(int, int, int, int);
  void (*glTexImage2D)(unsigned, int, int, int, int, int, unsigned, unsigned, const void *);
  unsigned (*glGetError)(void);
  EGLint (*eglGetError)(void);
  void (*glFlush)(void);
  void (*glFinish)(void);
  void (*glPixelStorei)(unsigned, int);
  void (*glReadPixels)(int, int, int, int, unsigned, unsigned, void *);
  void (*glGenTextures)(int, unsigned *);
  void (*glDeleteTextures)(int, const unsigned *);
  void (*glBindTexture)(unsigned, unsigned);
  void (*glGenFramebuffers)(int, unsigned *);
  void (*glDeleteFramebuffers)(int, const unsigned *);
  void (*glBindFramebuffer)(unsigned, unsigned);
  void (*glFramebufferTexture2D)(unsigned, unsigned, unsigned, unsigned, int);
  unsigned (*glCheckFramebufferStatus)(unsigned);
  void (*glBlitFramebuffer)(int, int, int, int, int, int, int, int, unsigned, unsigned);
  void *(*glFenceSync)(unsigned, unsigned);
  unsigned (*glClientWaitSync)(void *, unsigned, uint64_t);
  void (*glDeleteSync)(void *);
} L;

enum { UNTRIED, LOADED, NONE_FOUND };
static _Atomic int state;
static pthread_mutex_t open_mutex = PTHREAD_MUTEX_INITIALIZER;
static void *lib_egl, *lib_gles;
static char description[1100];

#ifdef __APPLE__
#define EGL_FILE "libEGL.dylib"
#define GLES_FILE "libGLESv2.dylib"
#else
#define EGL_FILE "libEGL.so"
#define GLES_FILE "libGLESv2.so"
#endif

static void *lib_symbol(const char *name) {
  void *p = dlsym(lib_egl, name);
  if (!p) p = dlsym(lib_gles, name);
  if (!p && L.eglGetProcAddress && (!strncmp(name, "egl", 3) || !strncmp(name, "gl", 2))) p = L.eglGetProcAddress(name);
  return p;
}

static int try_dir(const char *dir) {
  char egl[1100], gles[1100];
  snprintf(egl, sizeof egl, "%s/" EGL_FILE, dir);
  snprintf(gles, sizeof gles, "%s/" GLES_FILE, dir);
  if (access(egl, R_OK) || access(gles, R_OK)) return 0;
  void *e = dlopen(egl, RTLD_NOW | RTLD_LOCAL);
  void *g = e ? dlopen(gles, RTLD_NOW | RTLD_LOCAL) : NULL;
  if (!e || !g) {
    fprintf(stderr, "[apksim] GLES: could not load %s: %s\n", dir, dlerror());
    if (e) dlclose(e);
    return 0;
  }
  lib_egl = e;
  lib_gles = g;
  snprintf(description, sizeof description, "%s", dir);
  return 1;
}

static void resolve(void) {
  L.eglGetProcAddress = dlsym(lib_egl, "eglGetProcAddress");
#define R(n) L.n = (void *)lib_symbol(#n)
  R(eglGetPlatformDisplayEXT); R(eglGetDisplay); R(eglQueryString); R(eglChooseConfig); R(eglGetConfigAttrib); R(eglCreatePbufferSurface);
  R(eglCreatePbufferFromClientBuffer); R(eglDestroySurface); R(eglCreateContext); R(eglDestroyContext); R(eglMakeCurrent);
  R(eglGetCurrentContext); R(eglGetCurrentDisplay); R(eglGetCurrentSurface); R(eglSwapBuffers); R(eglBindTexImage); R(eglQuerySurface); R(glGetIntegerv); R(glViewport); R(glScissor);
  R(glTexImage2D); R(glGetError);
  R(eglGetError); R(glFlush); R(glFinish); R(glPixelStorei); R(glReadPixels); R(glGenTextures); R(glDeleteTextures);
  R(glBindTexture); R(glGenFramebuffers); R(glDeleteFramebuffers); R(glBindFramebuffer); R(glFramebufferTexture2D);
  R(glCheckFramebufferStatus); R(glBlitFramebuffer); R(glFenceSync); R(glClientWaitSync); R(glDeleteSync);
#undef R
}

const char *egl_angle_open(const char *dir) {
  static int said_none, said_stays;
  pthread_mutex_lock(&open_mutex);
  int s = atomic_load(&state);
  if (s == LOADED) {
    if (dir && !said_stays && strcmp(dir, description)) {
      said_stays = 1;
      fprintf(stderr, "[apksim] GLES: %s stays loaded; %s is not used\n", description, dir);
    }
    pthread_mutex_unlock(&open_mutex);
    return description;
  }
  // A search that found nothing is repeated only for a folder somebody names.
  if (s == NONE_FOUND && !dir) {
    pthread_mutex_unlock(&open_mutex);
    return NULL;
  }
  int found = dir && try_dir(dir);
  const char *explicit_dir = getenv("APKSIM_GLES_DIR");
  if (!found && explicit_dir) found = try_dir(explicit_dir);
  if (!found) {
    Dl_info info;
    char own[1100];
    if (dladdr((void *)egl_angle_open, &info) && info.dli_fname) {
      snprintf(own, sizeof own, "%s", info.dli_fname);
      char *slash = strrchr(own, '/');
      if (slash) {
        snprintf(slash, sizeof own - (size_t)(slash - own), "/gles");
        found = try_dir(own);
      }
    }
  }
  const char *roots[] = {getenv("ANDROID_HOME"), getenv("ANDROID_SDK_ROOT"), NULL};
  for (int i = 0; !found && i < 3; i++) {
    char sdk[1100];
    const char *home = getenv("HOME");
    if (i < 2 ? !roots[i] : !home) continue;
    if (i < 2) snprintf(sdk, sizeof sdk, "%s/emulator/lib64/gles_angle", roots[i]);
    else {
#ifdef __APPLE__
      snprintf(sdk, sizeof sdk, "%s/Library/Android/sdk/emulator/lib64/gles_angle", home);
#else
      snprintf(sdk, sizeof sdk, "%s/Android/Sdk/emulator/lib64/gles_angle", home);
#endif
    }
    found = try_dir(sdk);
  }
#ifndef __APPLE__
  if (!found) {
    void *e = dlopen("libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    void *g = e ? dlopen("libGLESv2.so.2", RTLD_NOW | RTLD_LOCAL) : NULL;
    if (e && g) {
      lib_egl = e;
      lib_gles = g;
      snprintf(description, sizeof description, "the system's libEGL/libGLESv2");
      found = 1;
    } else if (e) {
      dlclose(e);
    }
  }
#endif
  if (found) {
    resolve();
    atomic_store(&state, LOADED);
    fprintf(stderr, "[apksim] GLES: %s\n", description);
    pthread_mutex_unlock(&open_mutex);
    return description;
  }
  atomic_store(&state, NONE_FOUND);
  if (!said_none) {
    said_none = 1;
    fprintf(stderr, "[apksim] GLES: no GLES library found (set APKSIM_GLES_DIR); GL calls do nothing\n");
  }
  pthread_mutex_unlock(&open_mutex);
  return NULL;
}

void *egl_angle_real(const char *name) {
  if (atomic_load(&state) != LOADED) return NULL;
  return lib_symbol(name);
}

// A library function that is not one of L's, found once.
static void *cached_real(void *volatile *slot, const char *name) {
  void *p = *slot;
  if (!p) *slot = p = egl_angle_real(name);
  return p;
}

// ---------------------------------------------------------------- the lock
// GL and EGL callbacks that the library calls synchronously (glDebugMessageCallback's, the blob cache's) run with the lock
// held, so a callback that calls GL or EGL deadlocks: an app's (Impeller's) only log.
#ifdef __APPLE__
static pthread_mutex_t call_mutex = PTHREAD_MUTEX_INITIALIZER;
void egl_angle_lock(void) { pthread_mutex_lock(&call_mutex); }
void egl_angle_unlock(void) { pthread_mutex_unlock(&call_mutex); }
#else
void egl_angle_lock(void) {}
void egl_angle_unlock(void) {}
#endif

void gles_flush_locked(void) {
  if (!L.glFlush || atomic_load(&state) != LOADED) return;
  egl_angle_lock();
  L.glFlush();
  egl_angle_unlock();
}

// ---------------------------------------------------------------- errors of ours
// What eglGetError answers ahead of the library's: failures that never reached it (a window it knows nothing of).
static __thread EGLint our_error;

// Every EGL call starts here: EGL's error is the last call's, so ours must not outlive it.
static void begin_call(void) { our_error = 0; }

static void no_library(void) { our_error = atomic_load(&state) == LOADED ? EGL_BAD_ACCESS : EGL_NOT_INITIALIZED; }

static EGLint w_eglGetError(void) {
  if (our_error) {
    EGLint e = our_error;
    our_error = 0;
    return e;
  }
  if (atomic_load(&state) != LOADED || !L.eglGetError) return EGL_SUCCESS;
  egl_angle_lock();
  EGLint e = L.eglGetError();
  egl_angle_unlock();
  return e;
}

// ---------------------------------------------------------------- calls that pass straight through
// A name the library lacks fails like one that cannot work here: 0 and an error. QUIET ones set none.
#define EGL_PASS_(RET, NAME, PARAMS, ARGS, QUIET) \
  static RET w_##NAME PARAMS { \
    our_error = 0; \
    static void *volatile fn_; \
    RET (*f_) PARAMS = (RET (*) PARAMS)fn_; \
    if (!f_) fn_ = (void *)(f_ = (RET (*) PARAMS)egl_angle_real(#NAME)); \
    if (!f_) { \
      if (!QUIET) no_library(); \
      return (RET)0; \
    } \
    egl_angle_lock(); \
    RET r_ = f_ ARGS; \
    egl_angle_unlock(); \
    return r_; \
  }
#define EGL_PASS(RET, NAME, PARAMS, ARGS) EGL_PASS_(RET, NAME, PARAMS, ARGS, 0)
#define EGL_QUIET(RET, NAME, PARAMS, ARGS) EGL_PASS_(RET, NAME, PARAMS, ARGS, 1)

EGL_PASS(EGLBoolean, eglBindAPI, (EGLenum api), (api))
EGL_PASS(EGLBoolean, eglBindTexImage, (EGLDisplay d, EGLSurface s, EGLint b), (d, s, b))
EGL_PASS(EGLBoolean, eglCopyBuffers, (EGLDisplay d, EGLSurface s, void *t), (d, s, t))
EGL_PASS(EGLContext, eglCreateContext, (EGLDisplay d, EGLConfig c, EGLContext sh, const EGLint *a), (d, c, sh, a))
EGL_PASS(EGLClientBuffer, eglCreateNativeClientBufferANDROID, (const EGLint *a), (a))
EGL_PASS(EGLSurface, eglCreatePixmapSurface, (EGLDisplay d, EGLConfig c, void *p, const EGLint *a), (d, c, p, a))
EGL_PASS(EGLSurface, eglCreatePlatformPixmapSurface, (EGLDisplay d, EGLConfig c, void *p, const EGLAttrib *a), (d, c, p, a))
EGL_PASS(EGLSync, eglCreateSync, (EGLDisplay d, EGLenum t, const EGLAttrib *a), (d, t, a))
EGL_PASS(EGLSync, eglCreateSyncKHR, (EGLDisplay d, EGLenum t, const EGLint *a), (d, t, a))
EGL_PASS(EGLBoolean, eglDestroyImage, (EGLDisplay d, EGLImage i), (d, i))
EGL_PASS(EGLBoolean, eglDestroyImageKHR, (EGLDisplay d, EGLImage i), (d, i))
EGL_PASS(EGLBoolean, eglDestroySync, (EGLDisplay d, EGLSync s), (d, s))
EGL_PASS(EGLBoolean, eglDestroySyncKHR, (EGLDisplay d, EGLSync s), (d, s))
EGL_PASS(EGLBoolean, eglGetConfigs, (EGLDisplay d, EGLConfig *c, EGLint n, EGLint *num), (d, c, n, num))
EGL_QUIET(EGLContext, eglGetCurrentContext, (void), ())
EGL_QUIET(EGLDisplay, eglGetCurrentDisplay, (void), ())
EGL_QUIET(EGLSurface, eglGetCurrentSurface, (EGLint rd), (rd))
EGL_PASS(EGLBoolean, eglGetSyncAttrib, (EGLDisplay d, EGLSync s, EGLint a, EGLAttrib *v), (d, s, a, v))
EGL_PASS(EGLBoolean, eglGetSyncAttribKHR, (EGLDisplay d, EGLSync s, EGLint a, EGLint *v), (d, s, a, v))
EGL_QUIET(EGLenum, eglQueryAPI, (void), ())
EGL_PASS(EGLBoolean, eglQueryContext, (EGLDisplay d, EGLContext c, EGLint a, EGLint *v), (d, c, a, v))
EGL_PASS(EGLBoolean, eglReleaseTexImage, (EGLDisplay d, EGLSurface s, EGLint b), (d, s, b))
EGL_QUIET(EGLBoolean, eglReleaseThread, (void), ())
EGL_PASS(EGLBoolean, eglSignalSyncKHR, (EGLDisplay d, EGLSync s, EGLenum m), (d, s, m))
EGL_PASS(EGLBoolean, eglSurfaceAttrib, (EGLDisplay d, EGLSurface s, EGLint a, EGLint v), (d, s, a, v))
EGL_PASS(EGLBoolean, eglSwapInterval, (EGLDisplay d, EGLint i), (d, i))
EGL_PASS(EGLBoolean, eglWaitClient, (void), ())
EGL_PASS(EGLBoolean, eglWaitGL, (void), ())
EGL_PASS(EGLBoolean, eglWaitNative, (EGLint e), (e))
EGL_PASS(EGLBoolean, eglWaitSync, (EGLDisplay d, EGLSync s, EGLint f), (d, s, f))
EGL_PASS(EGLBoolean, eglWaitSyncKHR, (EGLDisplay d, EGLSync s, EGLint f), (d, s, f))

// ---------------------------------------------------------------- initialize
#ifdef __APPLE__
static void *metal_device(EGLDisplay d);

// What Android's EGL does for every app: ANGLE's program binaries go to disk and come back (shadercache.c). Once, for the
// first display initialized (the library refuses a second set). Under the lock.
static void install_shader_cache(EGLDisplay d) {
  static int done;
  if (done) return;
  done = 1;
  void (*set_funcs)(EGLDisplay, void (*)(const void *, long, const void *, long), long (*)(const void *, long, void *, long)) =
      (void (*)(EGLDisplay, void (*)(const void *, long, const void *, long), long (*)(const void *, long, void *, long)))
          egl_angle_real("eglSetBlobCacheFuncsANDROID");
  char library[1200];
  snprintf(library, sizeof library, "%s/" GLES_FILE, description);
  if (!set_funcs || !apksim_shader_cache_open(library)) return;
  apksim_shader_cache_watch(apksim_metal_defer_file);
  set_funcs(d, apksim_shader_cache_set, apksim_shader_cache_get);
  L.eglGetError();  // the set's error is not the app's eglInitialize's
}
#endif

static EGLBoolean w_eglInitialize(EGLDisplay d, EGLint *major, EGLint *minor) {
  begin_call();
  static void *volatile fn;
  EGLBoolean (*f)(EGLDisplay, EGLint *, EGLint *) = (EGLBoolean (*)(EGLDisplay, EGLint *, EGLint *))cached_real(&fn, "eglInitialize");
  if (!f) {
    no_library();
    return EGL_FALSE;
  }
  egl_angle_lock();
  EGLBoolean r = f(d, major, minor);
#ifdef __APPLE__
  if (r) {
    install_shader_cache(d);
    apksim_metal_defer_install(metal_device(d));
  }
#endif
  egl_angle_unlock();
  return r;
}

void egl_angle_link_program(void (*link)(unsigned), unsigned program) {
#ifdef __APPLE__
  static void *volatile fn;
  void (*query)(unsigned, unsigned, int *) = (void (*)(unsigned, unsigned, int *))cached_real(&fn, "glGetProgramiv");
#endif
  egl_angle_lock();
#ifdef __APPLE__
  apksim_metal_defer(1);
#endif
  link(program);
#ifdef __APPLE__
  // ANGLE stores the program at its next query, not in the link: asked here, so that the file is known to be this link's.
  int status;
  if (query) query(program, 0x8B82 /* GL_LINK_STATUS */, &status);
  apksim_metal_defer(0);
#endif
  egl_angle_unlock();
}

// ---------------------------------------------------------------- waits: the flush under the lock, the wait without it
static EGLint client_wait_sync(void *volatile *slot, const char *name, EGLDisplay d, EGLSync s, EGLint flags, EGLTime timeout) {
  begin_call();
  EGLint (*f)(EGLDisplay, EGLSync, EGLint, EGLTime) = (EGLint (*)(EGLDisplay, EGLSync, EGLint, EGLTime))cached_real(slot, name);
  if (!f) {
    no_library();
    return 0;
  }
  if (flags & EGL_SYNC_FLUSH_COMMANDS_BIT) gles_flush_locked();
  return f(d, s, flags & ~EGL_SYNC_FLUSH_COMMANDS_BIT, timeout);
}
static EGLint w_eglClientWaitSync(EGLDisplay d, EGLSync s, EGLint flags, EGLTime t) {
  static void *volatile fn;
  return client_wait_sync(&fn, "eglClientWaitSync", d, s, flags, t);
}
static EGLint w_eglClientWaitSyncKHR(EGLDisplay d, EGLSync s, EGLint flags, EGLTime t) {
  static void *volatile fn;
  return client_wait_sync(&fn, "eglClientWaitSyncKHR", d, s, flags, t);
}

// ---------------------------------------------------------------- displays
// The display everybody shares. Android's own is reference counted: here eglTerminate is a no-op, since Java's bindings and
// the process's other libraries use it too.
static EGLDisplay default_display(void) {
  EGLDisplay d = EGL_NO_DISPLAY;
  egl_angle_lock();
#ifdef __APPLE__
  // Never the library's own eglGetDisplay here: asked before eglInitialize, it makes the display that ANGLE's Metal
  // platform would have become the default backend's (desktop OpenGL, CGL), which reports no size for a pbuffer. A library
  // that has no eglGetPlatformDisplayEXT is not ANGLE and has no display for us.
  if (L.eglGetPlatformDisplayEXT) {
    const EGLint attribs[] = {EGL_PLATFORM_ANGLE_TYPE_ANGLE, EGL_PLATFORM_ANGLE_TYPE_METAL_ANGLE, EGL_NONE};
    d = L.eglGetPlatformDisplayEXT(EGL_PLATFORM_ANGLE_ANGLE, NULL, attribs);
  }
#else
  d = L.eglGetDisplay(NULL);
#endif
  egl_angle_unlock();
  return d;
}

static EGLDisplay w_eglGetDisplay(void *native) {
  begin_call();
  if (!egl_angle_open(NULL) || !(L.eglGetDisplay || L.eglGetPlatformDisplayEXT)) {
    no_library();
    return EGL_NO_DISPLAY;
  }
  return native ? EGL_NO_DISPLAY : default_display();
}

static EGLDisplay platform_display(EGLenum platform, void *native, const void *attribs, int wide) {
  begin_call();
  if (!egl_angle_open(NULL)) {
    no_library();
    return EGL_NO_DISPLAY;
  }
  if (platform == EGL_PLATFORM_ANGLE_ANGLE) {
    // An app that names ANGLE's platform gets what it asked for.
    EGLDisplay (*f)(EGLenum, void *, const void *) = (EGLDisplay (*)(EGLenum, void *, const void *))egl_angle_real(wide ? "eglGetPlatformDisplay" : "eglGetPlatformDisplayEXT");
    if (!f) return EGL_NO_DISPLAY;
    egl_angle_lock();
    EGLDisplay d = f(platform, native, attribs);
    egl_angle_unlock();
    return d;
  }
  return native ? EGL_NO_DISPLAY : default_display();
}
static EGLDisplay w_eglGetPlatformDisplay(EGLenum p, void *n, const EGLAttrib *a) { return platform_display(p, n, a, 1); }
static EGLDisplay w_eglGetPlatformDisplayEXT(EGLenum p, void *n, const EGLint *a) { return platform_display(p, n, a, 0); }

static EGLBoolean w_eglTerminate(EGLDisplay d) {
  begin_call();
  return EGL_TRUE;
}

// Whether the AHardwareBuffer import can work at all: the Mac, and the hardware-buffer contract linked for real. The weak
// stand-in above answers -ENOSYS to anything, the real one -EINVAL to a pointer that is no buffer of ours. Linux has no import
// (Mesa needs a dma-buf), so it never advertises or accepts one.
static int import_linked(void) {
#ifdef __APPLE__
  static _Atomic int known;  // 0: not asked, 1: linked, 2: the stand-in
  int k = atomic_load(&known);
  if (!k) {
    k = apksim_hardware_buffer_describe(NULL, NULL, NULL, NULL, NULL) == -ENOSYS ? 2 : 1;
    atomic_store(&known, k);
  }
  return k == 1;
#else
  return 0;
#endif
}

#ifdef __APPLE__
static int has_extension(const char *list, const char *name) {
  size_t n = strlen(name);
  for (const char *p = list; (p = strstr(p, name)); p += n) {
    if ((p == list || p[-1] == ' ') && (p[n] == ' ' || !p[n])) return 1;
  }
  return 0;
}

// The display's extension string with the two Android names the import answers added, made once per library string.
static const char *with_native_buffer_extensions(const char *lib) {
  static const char names[] = " EGL_ANDROID_get_native_client_buffer EGL_ANDROID_image_native_buffer";
  static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
  static struct ext { char *src, *out; struct ext *next; } *list;
  if (has_extension(lib, "EGL_ANDROID_image_native_buffer") || !has_extension(lib, "EGL_ANGLE_metal_texture_client_buffer")) return lib;
  const char *out = lib;
  pthread_mutex_lock(&mu);
  struct ext *e = list;
  while (e && strcmp(e->src, lib)) e = e->next;
  if (!e && (e = malloc(sizeof *e))) {
    size_t n = strlen(lib);
    e->src = malloc(n + 1);
    e->out = malloc(n + sizeof names);
    if (!e->src || !e->out) {
      free(e->src);
      free(e->out);
      free(e);
      e = NULL;
    } else {
      memcpy(e->src, lib, n + 1);
      memcpy(e->out, lib, n);
      memcpy(e->out + n, names, sizeof names);
      e->next = list;
      list = e;
    }
  }
  if (e) out = e->out;
  pthread_mutex_unlock(&mu);
  return out;
}
#endif

static const char *w_eglQueryString(EGLDisplay d, EGLint name) {
  begin_call();
  if (!d) egl_angle_open(NULL);  // the client extensions need no display
  const char *(*f)(EGLDisplay, EGLint) = L.eglQueryString;
  if (!f || atomic_load(&state) != LOADED) {
    no_library();
    return NULL;
  }
  egl_angle_lock();
  const char *s = f(d, name);
  egl_angle_unlock();
#ifdef __APPLE__
  // The display's extensions (a client query, with no display, has none of these), when the import can work: ANGLE can take a
  // Metal texture, and the buffers' implementation is linked.
  if (s && d && name == 0x3055 /* EGL_EXTENSIONS */ && import_linked()) s = with_native_buffer_extensions(s);
#endif
  return s;
}

// ---------------------------------------------------------------- configs
// Mesa's surfaceless platform has no window configs, and a window here is a pbuffer anyway: where the app asks for windows,
// or names no surface type (EGL's default is windows), ask for pbuffers, and without EGL_RECORDABLE_ANDROID, which ANGLE and
// Mesa do not have (dev.apksim.gl.ShadowSimEGL14 does the same).
// On Linux a config for windows is also asked for without multisampling (EGL_SAMPLES, EGL_SAMPLE_BUFFERS): the copy a window
// swap makes in a context of its own read Mesa's 4-sample pbuffer as all zeros, resolved or not (Flutter's Impeller asks for
// 4 samples, and every frame came out transparent black), and a single-sampled one as the app drew it. Mesa's
// glDiscardFramebufferEXT on the 4-sample pbuffer also crashed (SIGSEGV at 0x46 in libgallium, after Impeller's third
// frame); single-sampled, it does not. llvmpipe rasterizes on the CPU, where 4 samples cost besides.
static EGLBoolean w_eglChooseConfig(EGLDisplay d, const EGLint *attribs, EGLConfig *configs, EGLint size, EGLint *num) {
  begin_call();
  EGLBoolean (*f)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *) = L.eglChooseConfig;
  if (!f || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_FALSE;
  }
  size_t n = 0;
  while (attribs && attribs[n] != EGL_NONE) n += 2;
  EGLint *list = malloc((n + 4) * sizeof *list);
  if (!list) {
    our_error = EGL_BAD_ALLOC;
    return EGL_FALSE;
  }
  size_t out = 0;
  int surface_type = 0, windows = 1;
  for (size_t i = 0; i < n; i += 2) {
    if (attribs[i] == EGL_SURFACE_TYPE) windows = attribs[i + 1] == -1 /* EGL_DONT_CARE */ || (attribs[i + 1] & EGL_WINDOW_BIT);
  }
  for (size_t i = 0; i < n; i += 2) {
    if (attribs[i] == EGL_RECORDABLE_ANDROID) continue;
#ifndef __APPLE__
    if (windows && (attribs[i] == EGL_SAMPLES || attribs[i] == 0x3032 /* EGL_SAMPLE_BUFFERS */)) continue;
#endif
    list[out++] = attribs[i];
    list[out++] = attribs[i + 1];
    if (attribs[i] == EGL_SURFACE_TYPE) {
      surface_type = 1;
      if (attribs[i + 1] != -1 /* EGL_DONT_CARE */ && (attribs[i + 1] & EGL_WINDOW_BIT)) list[out - 1] = (attribs[i + 1] & ~EGL_WINDOW_BIT) | EGL_PBUFFER_BIT;
    }
  }
  if (!surface_type) {
    list[out++] = EGL_SURFACE_TYPE;
    list[out++] = EGL_PBUFFER_BIT;
  }
  list[out] = EGL_NONE;
  egl_angle_lock();
  EGLBoolean r = f(d, list, configs, size, num);
  egl_angle_unlock();
  free(list);
  return r;
}

// Every pbuffer config can be the one of a window surface.
static EGLBoolean w_eglGetConfigAttrib(EGLDisplay d, EGLConfig c, EGLint attr, EGLint *value) {
  begin_call();
  EGLBoolean (*f)(EGLDisplay, EGLConfig, EGLint, EGLint *) = L.eglGetConfigAttrib;
  if (!f || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_FALSE;
  }
  egl_angle_lock();
  EGLBoolean r = f(d, c, attr, value);
  egl_angle_unlock();
  if (r && attr == EGL_SURFACE_TYPE && value && (*value & EGL_PBUFFER_BIT)) *value |= EGL_WINDOW_BIT;
  return r;
}

// ---------------------------------------------------------------- window surfaces
// What a copy into an IOSurface needs, per buffer the window has handed out, made once: ANGLE's surface over the IOSurface,
// a texture it is bound to and a framebuffer with that texture. They belong to the window's copy context.
typedef struct {
  uint64_t id;  // the window's buffer id
  EGLSurface surface;
  unsigned texture, framebuffer, target;
} Cached;
enum { CACHE = 8 };

// A multisampled pbuffer cannot be the source of a blit that flips or scales: it is resolved into a texture of its size first.
typedef struct {
  unsigned texture, framebuffer;
  int width, height;
} Resolve;

// The texture format that matches a window config's colour buffer. A blit between a multisampled framebuffer and a texture of
// another format is an error in ES3 (a resolve cannot convert), which the copy's glGetError check turns into a failed swap:
// so the textures the copy blits into are made in the config's own format.
typedef struct {
  unsigned internal, format, type;
} TexFormat;

static TexFormat texture_format(int red, int green, int blue, int alpha, int component_type) {
  if (component_type == EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT && red == 16) return (TexFormat){0x881A /* GL_RGBA16F */, 0x1908 /* GL_RGBA */, 0x140B /* GL_HALF_FLOAT */};
  if (red == 8 && green == 8 && blue == 8 && alpha == 8) return (TexFormat){0x8058 /* GL_RGBA8 */, 0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */};
  if (red == 8 && green == 8 && blue == 8 && alpha == 0) return (TexFormat){0x8051 /* GL_RGB8 */, 0x1907 /* GL_RGB */, 0x1401};
  if (red == 5 && green == 6 && blue == 5) return (TexFormat){0x8D62 /* GL_RGB565 */, 0x1907, 0x8363 /* GL_UNSIGNED_SHORT_5_6_5 */};
  if (red == 10 && green == 10 && blue == 10 && alpha == 2) return (TexFormat){0x8059 /* GL_RGB10_A2 */, 0x1908, 0x8368 /* GL_UNSIGNED_INT_2_10_10_10_REV */};
  return (TexFormat){0x8058, 0x1908, 0x1401};
}

// The format a device's EGL gives a window it makes a surface for, from the config; 0 leaves the window's as it is.
static int window_format_of(int red, int green, int blue, int alpha) {
  if (alpha > 0) return APKSIM_FORMAT_RGBA_8888;
  if (red == 8 && green == 8 && blue == 8) return APKSIM_FORMAT_RGBX_8888;
  if (red == 5 && green == 6 && blue == 5) return APKSIM_FORMAT_RGB_565;
  return 0;
}

typedef struct Window {
  struct Window *next;
  int refs;  // under registry_mutex: the registry's, and one for every thread using the window (find_window)
  EGLSurface pbuffer;  // the app's surface: the pbuffer itself
  EGLDisplay display;
  EGLConfig config;
  ANativeWindow *native;
  int width, height;
  int64_t presentation_ns;  // eglPresentationTimeANDROID's, for the next swap
  EGLContext copy_context, copy_share;  // a context only the copy uses, sharing with the app's so that the app can wait on its fence
  Cached cache[CACHE];
  int cache_width, cache_height, cache_format;  // what the cached buffers are: a window that is resized or reformatted gets new ones
  int evict;
  int samples;  // the config's EGL_SAMPLES: above 0, the copy resolves the pbuffer first
  TexFormat color;  // the config's colour buffer, for the textures the copy blits into
  Resolve resolve;
  // Held by swap_window for the whole of its copy and by whoever drops the copy context (eglDestroyContext). A swap lets go of
  // the global lock while the copy context is current in its thread (to wait for the GPU); a drop in another thread must not
  // run then. Taken before the global lock, never after it.
  pthread_mutex_t copy_mutex;
} Window;

static pthread_mutex_t registry_mutex = PTHREAD_MUTEX_INITIALIZER;
static Window *windows;

// The window of a surface with a reference for the caller, who gives it back with window_unref; NULL for any other surface.
static Window *find_window(EGLSurface s) {
  pthread_mutex_lock(&registry_mutex);
  Window *w = windows;
  while (w && w->pbuffer != s) w = w->next;
  if (w) w->refs++;
  pthread_mutex_unlock(&registry_mutex);
  return w;
}

// ANGLE's Metal display reports a pbuffer's EGL_WIDTH and EGL_HEIGHT as 0 and leaves its context's first GL_VIEWPORT at 0x0,
// although the pbuffer has its storage (a clear and a read back at its last pixel work). EGL has the pbuffer answer the size
// it was made with, and GL has the viewport and scissor box of a context's first make-current cover the surface. So the sizes
// of the pbuffers made through these wrappers are kept, and wrappers answer and set what the library does not.
typedef struct Size {
  struct Size *next;
  EGLSurface surface;
  int width, height;
} Size;
static Size *sizes;

static void size_remember(EGLSurface s, int width, int height) {
  Size *n = malloc(sizeof *n);
  if (!n) return;
  n->surface = s;
  n->width = width;
  n->height = height;
  pthread_mutex_lock(&registry_mutex);
  n->next = sizes;
  sizes = n;
  pthread_mutex_unlock(&registry_mutex);
}

static void size_forget(EGLSurface s) {
  pthread_mutex_lock(&registry_mutex);
  for (Size **p = &sizes; *p; p = &(*p)->next) {
    if ((*p)->surface == s) {
      Size *n = *p;
      *p = n->next;
      free(n);
      break;
    }
  }
  pthread_mutex_unlock(&registry_mutex);
}

static int size_of(EGLSurface s, int *width, int *height) {
  int found = 0;
  pthread_mutex_lock(&registry_mutex);
  for (Size *n = sizes; n; n = n->next) {
    if (n->surface == s) {
      *width = n->width;
      *height = n->height;
      found = 1;
      break;
    }
  }
  pthread_mutex_unlock(&registry_mutex);
  return found;
}

// A pbuffer's size, from the attributes it was made with (EGL's default is 0).
static void size_from_attribs(EGLSurface s, const EGLint *attribs) {
  int width = 0, height = 0;
  for (size_t i = 0; attribs && attribs[i] != EGL_NONE; i += 2) {
    if (attribs[i] == EGL_WIDTH) width = attribs[i + 1];
    if (attribs[i] == EGL_HEIGHT) height = attribs[i + 1];
  }
  size_remember(s, width, height);
}

static EGLSurface w_eglCreatePbufferSurface(EGLDisplay d, EGLConfig c, const EGLint *attribs) {
  begin_call();
  if (!L.eglCreatePbufferSurface || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_NO_SURFACE;
  }
  egl_angle_lock();
  EGLSurface s = L.eglCreatePbufferSurface(d, c, attribs);
  egl_angle_unlock();
  if (s) size_from_attribs(s, attribs);
  return s;
}

static EGLSurface w_eglCreatePbufferFromClientBuffer(EGLDisplay d, EGLenum type, EGLClientBuffer buffer, EGLConfig c, const EGLint *attribs) {
  begin_call();
  if (!L.eglCreatePbufferFromClientBuffer || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_NO_SURFACE;
  }
  egl_angle_lock();
  EGLSurface s = L.eglCreatePbufferFromClientBuffer(d, type, buffer, c, attribs);
  egl_angle_unlock();
  if (s) size_from_attribs(s, attribs);
  return s;
}

static EGLBoolean w_eglQuerySurface(EGLDisplay d, EGLSurface s, EGLint attr, EGLint *value) {
  begin_call();
  if (!L.eglQuerySurface || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_FALSE;
  }
  egl_angle_lock();
  EGLBoolean r = L.eglQuerySurface(d, s, attr, value);
  egl_angle_unlock();
  int width, height;
  if (r && value && !*value && (attr == EGL_WIDTH || attr == EGL_HEIGHT) && size_of(s, &width, &height)) *value = attr == EGL_WIDTH ? width : height;
  return r;
}

// The contexts that have been made current with a surface of a known size, and so had their viewport looked at.
typedef struct Started {
  struct Started *next;
  EGLContext context;
} Started;
static Started *started;

static int started_has_or_add(EGLContext c) {
  int had = 0;
  pthread_mutex_lock(&registry_mutex);
  for (Started *n = started; n && !had; n = n->next) had = n->context == c;
  if (!had) {
    Started *n = malloc(sizeof *n);
    if (n) {
      n->context = c;
      n->next = started;
      started = n;
    }
  }
  pthread_mutex_unlock(&registry_mutex);
  return had;
}

static void started_forget(EGLContext c) {
  pthread_mutex_lock(&registry_mutex);
  for (Started **p = &started; *p; p = &(*p)->next) {
    if ((*p)->context == c) {
      Started *n = *p;
      *p = n->next;
      free(n);
      break;
    }
  }
  pthread_mutex_unlock(&registry_mutex);
}

static EGLBoolean w_eglMakeCurrent(EGLDisplay d, EGLSurface draw, EGLSurface read, EGLContext c) {
  begin_call();
  if (!L.eglMakeCurrent || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_FALSE;
  }
  egl_angle_lock();
  EGLBoolean r = L.eglMakeCurrent(d, draw, read, c);
  int width, height;
  // The first make-current of a context that has a surface of a size: GL sets its viewport and scissor box to the surface.
  if (r && c && draw && size_of(draw, &width, &height) && width > 0 && height > 0 && !started_has_or_add(c) && L.glGetIntegerv) {
    int viewport[4] = {-1, -1, -1, -1};
    L.glGetIntegerv(0x0BA2 /* GL_VIEWPORT */, viewport);
    if (viewport[2] == 0 && viewport[3] == 0) {
      L.glViewport(0, 0, width, height);
      L.glScissor(0, 0, width, height);
    }
  }
  egl_angle_unlock();
  return r;
}

static void drop_copy(Window *w);
static void restore_state(EGLDisplay display, EGLContext context, EGLSurface draw, EGLSurface read);
static EGLContext current_context(EGLDisplay *display, EGLSurface *draw, EGLSurface *read);

static void window_unref(Window *w);

static EGLBoolean w_eglDestroyContext(EGLDisplay d, EGLContext c) {
  begin_call();
  if (!L.eglDestroyContext || atomic_load(&state) != LOADED) {
    no_library();
    return EGL_FALSE;
  }
  started_forget(c);
  // Every window's copy mutex is taken first (before the global lock, as swap_window does): a swap in another thread has the
  // copy context current while it waits for the GPU without the lock, and dropping the copy then would pull it from under
  // that thread. Every window, not only those whose copy shares with `c`, so that no swap can make a copy that shares with
  // `c` between the drop and the destruction. The mutexes are taken in the list's order, which only ever changes by
  // removals, so two threads here cannot deadlock; a swap takes just one.
  Window **held = NULL;
  size_t count = 0, nheld = 0;
  pthread_mutex_lock(&registry_mutex);
  for (Window *w = windows; w; w = w->next) count++;
  if (count) held = malloc(count * sizeof *held);
  for (Window *w = windows; held && w; w = w->next) {
    w->refs++;
    held[nheld++] = w;
  }
  pthread_mutex_unlock(&registry_mutex);
  if (count && !held) {
    our_error = EGL_BAD_ALLOC;
    return EGL_FALSE;
  }
  for (size_t i = 0; i < nheld; i++) pthread_mutex_lock(&held[i]->copy_mutex);
  egl_angle_lock();
  // A window's copy context shares with the app's context that last swapped it: with that one gone, a context made later
  // under the same handle value must not find the copy in the old share group.
  EGLDisplay now_display = EGL_NO_DISPLAY;
  EGLSurface now_draw = EGL_NO_SURFACE, now_read = EGL_NO_SURFACE;
  EGLContext now_context = EGL_NO_CONTEXT;
  int saved = 0;
  for (size_t i = 0; i < nheld; i++) {
    Window *w = held[i];
    if (!w->copy_context || w->copy_share != c) continue;
    if (!saved) {
      now_context = current_context(&now_display, &now_draw, &now_read);
      saved = 1;
    }
    drop_copy(w);
  }
  if (saved) restore_state(d, now_context, now_draw, now_read);
  EGLBoolean r = L.eglDestroyContext(d, c);
  egl_angle_unlock();
  for (size_t i = nheld; i-- > 0;) pthread_mutex_unlock(&held[i]->copy_mutex);
  for (size_t i = 0; i < nheld; i++) window_unref(held[i]);
  free(held);
  return r;
}

static EGLSurface create_window_surface(EGLDisplay d, EGLConfig c, void *native, const EGLAttrib *attribs, const EGLint *attribs32) {
  begin_call();
  ANativeWindow *win = native;
  if (!native || !apksim_window_is(native)) {
    our_error = EGL_BAD_NATIVE_WINDOW;
    return EGL_NO_SURFACE;
  }
  int width = apksim_window_width(win), height = apksim_window_height(win);
  if (width <= 0 || height <= 0) {
    our_error = EGL_BAD_NATIVE_WINDOW;
    return EGL_NO_SURFACE;
  }
  if (!L.eglCreatePbufferSurface) {
    no_library();
    return EGL_NO_SURFACE;
  }
  // The window's only attribute a pbuffer has too is the color space; EGL_RENDER_BUFFER and the rest are left out.
  EGLint list[8], n = 0;
  list[n++] = EGL_WIDTH;
  list[n++] = width;
  list[n++] = EGL_HEIGHT;
  list[n++] = height;
  for (size_t i = 0; n < 6 && (attribs ? attribs[i] != EGL_NONE : attribs32 && attribs32[i] != EGL_NONE); i += 2) {
    if ((attribs ? attribs[i] : attribs32[i]) == EGL_GL_COLORSPACE) {
      list[n++] = EGL_GL_COLORSPACE;
      list[n++] = (EGLint)(attribs ? attribs[i + 1] : attribs32[i + 1]);
    }
  }
  list[n] = EGL_NONE;
  EGLint samples = 0, red = 0, green = 0, blue = 0, alpha = 0, component_type = 0;
  egl_angle_lock();
  // Asked before the pbuffer is made: a call that succeeds would clear the library's error for a failed creation. Without
  // EGL_EXT_pixel_format_float the component type query fails and leaves 0: fixed point.
  L.eglGetConfigAttrib(d, c, EGL_SAMPLES, &samples);
  L.eglGetConfigAttrib(d, c, EGL_RED_SIZE, &red);
  L.eglGetConfigAttrib(d, c, EGL_GREEN_SIZE, &green);
  L.eglGetConfigAttrib(d, c, EGL_BLUE_SIZE, &blue);
  L.eglGetConfigAttrib(d, c, EGL_ALPHA_SIZE, &alpha);
  L.eglGetConfigAttrib(d, c, EGL_COLOR_COMPONENT_TYPE_EXT, &component_type);
  EGLSurface pb = L.eglCreatePbufferSurface(d, c, list);
  egl_angle_unlock();
  if (!pb) return EGL_NO_SURFACE;
  Window *w = calloc(1, sizeof *w);
  if (!w) {
    egl_angle_lock();
    L.eglDestroySurface(d, pb);
    egl_angle_unlock();
    our_error = EGL_BAD_ALLOC;
    return EGL_NO_SURFACE;
  }
  w->pbuffer = pb;
  w->display = d;
  w->config = c;
  w->native = win;
  w->refs = 1;
  w->samples = samples;
  w->color = texture_format(red, green, blue, alpha, component_type);
  pthread_mutex_init(&w->copy_mutex, NULL);
  apksim_window_acquire(win);  // as a device's EGL holds the window while the surface lives
  // The window's format follows its consumer until here; a device's EGL then sets the config's.
  int window_format = window_format_of(red, green, blue, alpha);
  if (window_format) apksim_window_set_format(win, window_format);
  w->width = width;
  w->height = height;
  size_remember(pb, width, height);
  pthread_mutex_lock(&registry_mutex);
  w->next = windows;
  windows = w;
  pthread_mutex_unlock(&registry_mutex);
  return pb;
}

static EGLSurface w_eglCreateWindowSurface(EGLDisplay d, EGLConfig c, void *win, const EGLint *attribs) {
  return create_window_surface(d, c, win, NULL, attribs);
}
static EGLSurface w_eglCreatePlatformWindowSurface(EGLDisplay d, EGLConfig c, void *win, const EGLAttrib *attribs) {
  return create_window_surface(d, c, win, attribs, NULL);
}
static EGLSurface w_eglCreatePlatformWindowSurfaceEXT(EGLDisplay d, EGLConfig c, void *win, const EGLint *attribs) {
  return create_window_surface(d, c, win, NULL, attribs);
}

// Under the lock, with the window's copy context current.
static void cache_free(Window *w, Cached *c) {
  if (c->framebuffer) L.glDeleteFramebuffers(1, &c->framebuffer);
  if (c->texture) L.glDeleteTextures(1, &c->texture);
  if (c->surface) L.eglDestroySurface(w->display, c->surface);
  memset(c, 0, sizeof *c);
}

// Under the lock, with the copy context current.
static void resolve_free(Resolve *r) {
  if (r->framebuffer) L.glDeleteFramebuffers(1, &r->framebuffer);
  if (r->texture) L.glDeleteTextures(1, &r->texture);
  memset(r, 0, sizeof *r);
}

// Under the lock. The app's current context and surfaces, to give back.
typedef struct {
  EGLDisplay display;
  EGLContext context;
  EGLSurface draw, read;
} Current;

static Current current_state(void) {
  Current c;
  c.context = current_context(&c.display, &c.draw, &c.read);
  return c;
}

static EGLContext current_context(EGLDisplay *display, EGLSurface *draw, EGLSurface *read) {
  *display = L.eglGetCurrentDisplay();
  *draw = L.eglGetCurrentSurface(EGL_DRAW);
  *read = L.eglGetCurrentSurface(EGL_READ);
  return L.eglGetCurrentContext();
}

// `display` is the one to leave current-less when there was no context.
static void restore_state(EGLDisplay display, EGLContext context, EGLSurface draw, EGLSurface read) {
  if (context) L.eglMakeCurrent(display, draw, read, context);
  else L.eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
}

// Under the lock and the window's copy_mutex (window_unref's last reference needs no mutex: nobody else has the window).
// Frees what the cache made, with the copy context current to delete it (a context made with the app's own as its share
// context leaves its textures behind when it is destroyed: a share group keeps them until its last context goes), then the
// copy context. Leaves nothing current.
static void drop_copy(Window *w) {
  if (!w->copy_context) return;
  int any = w->resolve.texture != 0;
  for (int i = 0; i < CACHE; i++) any |= w->cache[i].surface != NULL;
  int current = any && L.eglMakeCurrent(w->display, w->pbuffer, w->pbuffer, w->copy_context);
  if (current) resolve_free(&w->resolve);
  else memset(&w->resolve, 0, sizeof w->resolve);
  for (int i = 0; i < CACHE; i++) {
    if (!w->cache[i].surface) continue;
    if (current) cache_free(w, &w->cache[i]);
    else {
      L.eglDestroySurface(w->display, w->cache[i].surface);
      memset(&w->cache[i], 0, sizeof w->cache[i]);
    }
  }
  L.eglMakeCurrent(w->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  L.eglDestroyContext(w->display, w->copy_context);
  w->copy_context = NULL;
  w->copy_share = NULL;
}

// Gives back a reference to the window. The last one frees it: the copy context, the pbuffer and the hold on the native
// window go with it, so a thread that is still swapping never meets a window that is gone.
static void window_unref(Window *w) {
  pthread_mutex_lock(&registry_mutex);
  int last = --w->refs == 0;
  pthread_mutex_unlock(&registry_mutex);
  if (!last) return;
  egl_angle_lock();
  Current now = current_state();
  drop_copy(w);
  restore_state(w->display, now.context, now.draw, now.read);
  L.eglDestroySurface(w->display, w->pbuffer);
  egl_angle_unlock();
  apksim_window_release(w->native);
  pthread_mutex_destroy(&w->copy_mutex);
  free(w);
}

static EGLBoolean w_eglDestroySurface(EGLDisplay d, EGLSurface s) {
  begin_call();
  EGLBoolean (*f)(EGLDisplay, EGLSurface) = L.eglDestroySurface;
  if (!f) {
    no_library();
    return EGL_FALSE;
  }
  Window *w = NULL;
  pthread_mutex_lock(&registry_mutex);
  for (Window **p = &windows; *p; p = &(*p)->next) {
    if ((*p)->pbuffer == s) {
      w = *p;
      *p = w->next;
      break;
    }
  }
  pthread_mutex_unlock(&registry_mutex);
  size_forget(s);
  if (w) {
    // The registry's reference: the pbuffer goes with the last one, after a swap in another thread is done with it.
    window_unref(w);
    return EGL_TRUE;
  }
  egl_angle_lock();
  EGLBoolean r = f(d, s);
  egl_angle_unlock();
  return r;
}

static EGLBoolean w_eglPresentationTimeANDROID(EGLDisplay d, EGLSurface s, EGLnsecsANDROID ns) {
  begin_call();
  Window *w = find_window(s);
  if (w) {
    w->presentation_ns = ns;
    window_unref(w);
    return EGL_TRUE;
  }
  static void *volatile fn;
  EGLBoolean (*f)(EGLDisplay, EGLSurface, EGLnsecsANDROID) = (EGLBoolean (*)(EGLDisplay, EGLSurface, EGLnsecsANDROID))cached_real(&fn, "eglPresentationTimeANDROID");
  if (!f) return EGL_TRUE;
  egl_angle_lock();
  EGLBoolean r = f(d, s, ns);
  egl_angle_unlock();
  return r;
}

// Under the lock, with the copy context current. Leaves as the read framebuffer what the copy reads: the pbuffer, or, for a
// multisampled config, its resolve (a blit that flips or scales cannot read a multisampled framebuffer; one that only
// resolves has to keep the rectangle and the size).
static void bind_source(Window *w) {
  L.glBindFramebuffer(0x8CA8 /* GL_READ_FRAMEBUFFER */, 0);
  if (w->samples <= 0) return;
  Resolve *r = &w->resolve;
  if (!r->texture || r->width != w->width || r->height != w->height) {
    resolve_free(r);
    L.glGenTextures(1, &r->texture);
    L.glBindTexture(0x0DE1 /* GL_TEXTURE_2D */, r->texture);
    L.glTexImage2D(0x0DE1, 0, (int)w->color.internal, w->width, w->height, 0, w->color.format, w->color.type, NULL);
    L.glBindTexture(0x0DE1, 0);
    L.glGenFramebuffers(1, &r->framebuffer);
    L.glBindFramebuffer(0x8CA9 /* GL_DRAW_FRAMEBUFFER */, r->framebuffer);
    L.glFramebufferTexture2D(0x8CA9, 0x8CE0 /* GL_COLOR_ATTACHMENT0 */, 0x0DE1, r->texture, 0);
    r->width = w->width;
    r->height = w->height;
  }
  L.glBindFramebuffer(0x8CA9, r->framebuffer);
  L.glBlitFramebuffer(0, 0, w->width, w->height, 0, 0, w->width, w->height, 0x4000 /* GL_COLOR_BUFFER_BIT */, 0x2600 /* GL_NEAREST */);
  L.glBindFramebuffer(0x8CA8, r->framebuffer);
}

// Under the lock, with the copy context current: whether the library's GL has an error pending (and clears them).
static int gl_errors(void) {
  int any = 0;
  // A lost context answers its error until it is reported once: a few rounds are enough to clear what a copy left.
  for (int i = 0; i < 8 && L.glGetError() != 0; i++) any = 1;
  return any;
}

#ifdef IOSURFACE_BUFFERS
// Under the lock, with the window's copy context current: the cache entry of a buffer, made when it is new.
static Cached *cache_entry(Window *w, const apksim_buffer *b) {
  // A buffer of another size or format means the window was resized or reformatted: the ids it handed out before are gone.
  int any = 0;
  for (int i = 0; i < CACHE; i++) any |= w->cache[i].surface != NULL;
  if (any && (w->cache_width != b->width || w->cache_height != b->height || w->cache_format != b->format)) {
    for (int i = 0; i < CACHE; i++) {
      if (w->cache[i].surface) cache_free(w, &w->cache[i]);
    }
  }
  for (int i = 0; i < CACHE; i++) {
    if (w->cache[i].surface && w->cache[i].id == b->id) return &w->cache[i];
  }
  // A window's buffer on the Mac holds BGRA whatever the window's format (nativewindow.h): another one cannot be copied into.
  if (b->format != APKSIM_FORMAT_BGRA_8888) return NULL;
  Cached *c = NULL;
  for (int i = 0; i < CACHE && !c; i++) {
    if (!w->cache[i].surface) c = &w->cache[i];
  }
  if (!c) {
    // More buffers than the cache holds: a queue does not have that many, so the oldest are ones that were replaced.
    c = &w->cache[w->evict++ % CACHE];
    cache_free(w, c);
  }
  EGLint target = 0;
  L.eglGetConfigAttrib(w->display, w->config, EGL_BIND_TO_TEXTURE_TARGET_ANGLE, &target);
  unsigned gl_target = target == EGL_TEXTURE_RECTANGLE_ANGLE ? 0x84F5 /* GL_TEXTURE_RECTANGLE_ANGLE */ : 0x0DE1 /* GL_TEXTURE_2D */;
  // GL_BGRA_EXT is the only internal format ANGLE takes for an 8-bit IOSurface (GL_RGBA is refused): it writes B, G, R, A,
  // which is what a window's buffer holds.
  const EGLint attribs[] = {EGL_WIDTH, b->width, EGL_HEIGHT, b->height, EGL_IOSURFACE_PLANE_ANGLE, 0, EGL_TEXTURE_TARGET,
                            target ? target : EGL_TEXTURE_2D, EGL_TEXTURE_INTERNAL_FORMAT_ANGLE, 0x80E1 /* GL_BGRA_EXT */,
                            EGL_TEXTURE_FORMAT, EGL_TEXTURE_RGBA, EGL_TEXTURE_TYPE_ANGLE, 0x1401 /* GL_UNSIGNED_BYTE */, EGL_NONE};
  c->surface = L.eglCreatePbufferFromClientBuffer(w->display, EGL_IOSURFACE_ANGLE, b->iosurface, w->config, attribs);
  if (!c->surface) return NULL;
  c->id = b->id;
  c->target = gl_target;
  w->cache_width = b->width;
  w->cache_height = b->height;
  w->cache_format = b->format;
  L.glGenTextures(1, &c->texture);
  L.glBindTexture(gl_target, c->texture);
  EGLBoolean bound = L.eglBindTexImage(w->display, c->surface, EGL_BACK_BUFFER);
  L.glBindTexture(gl_target, 0);
  L.glGenFramebuffers(1, &c->framebuffer);
  L.glBindFramebuffer(0x8CA9 /* GL_DRAW_FRAMEBUFFER */, c->framebuffer);
  L.glFramebufferTexture2D(0x8CA9, 0x8CE0 /* GL_COLOR_ATTACHMENT0 */, gl_target, c->texture, 0);
  if (!bound || L.glCheckFramebufferStatus(0x8CA9) != 0x8CD5 /* GL_FRAMEBUFFER_COMPLETE */) {
    cache_free(w, c);
    return NULL;
  }
  return c;
}

// Under the lock, with the copy context current. The buffer is the window's pbuffer, copied in: flipped (the top of the window is
// row 0), and scaled with GL_LINEAR when the buffer is of another size than the pbuffer (a window that was resized: its
// producer, Flutter's engine, makes a new surface for it, so this only has to be something sensible meanwhile).
static void copy_to_iosurface(Window *w, const apksim_buffer *b, Cached *c) {
  int scaled = b->width != w->width || b->height != w->height;
  bind_source(w);
  L.glBindFramebuffer(0x8CA9 /* GL_DRAW_FRAMEBUFFER */, c->framebuffer);
  L.glBlitFramebuffer(0, 0, w->width, w->height, 0, b->height, b->width, 0, 0x4000 /* GL_COLOR_BUFFER_BIT */, scaled ? 0x2601 /* GL_LINEAR */ : 0x2600 /* GL_NEAREST */);
}
#endif

// Copies what the window's pbuffer holds into the buffer the window gave and queues it.
static EGLBoolean swap_window(Window *w) {
  apksim_buffer *buf = NULL;
  int rc = apksim_window_dequeue(w->native, &buf);
  // Every buffer still being read by the window server after the window's wait: this frame is dropped, as a compositor
  // drops one, and the app goes on (a failed swap would make it treat the surface as lost).
  if (rc == -EBUSY) {
    // The time eglPresentationTimeANDROID set was for the dropped frame, not the next.
    w->presentation_ns = 0;
    static _Atomic int said_busy;
    if (!atomic_exchange(&said_busy, 1)) fprintf(stderr, "[apksim] EGL: a window had no free buffer for 100 ms; frames are dropped\n");
    return EGL_TRUE;
  }
  if (rc < 0 || !buf) {
    our_error = rc == -ENODEV ? EGL_BAD_NATIVE_WINDOW : EGL_BAD_ALLOC;
    return EGL_FALSE;
  }
  void *fence = NULL;
  int ok = 0;
  // Held to the end of the copy, fence wait included: the lock below is let go of while the copy context is current.
  pthread_mutex_lock(&w->copy_mutex);
  egl_angle_lock();
  Current now = current_state();
  // What the app drew must reach the GPU before another context reads it (the library does not flush when the current
  // context changes). A copy that reads back on the CPU needs all of it done, and waits for the GPU anyway.
#ifdef IOSURFACE_BUFFERS
  if (now.context) L.glFlush();
#else
  if (now.context) {
    L.glFlush();
    egl_angle_unlock();
    L.glFinish();
    egl_angle_lock();
  }
#endif
  // The copy context shares with the app's current one, so that the fence made here can be waited for there.
  if (w->copy_context && w->copy_share != now.context) drop_copy(w);
  if (!w->copy_context) {
    const EGLint attribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    w->copy_context = L.eglCreateContext(w->display, w->config, now.context, attribs);
    w->copy_share = now.context;
  }
  if (w->copy_context && L.eglMakeCurrent(w->display, w->pbuffer, w->pbuffer, w->copy_context)) {
#ifdef IOSURFACE_BUFFERS
    Cached *c = cache_entry(w, buf);
    if (c) {
      gl_errors();  // what making the entry left is not the copy's
      copy_to_iosurface(w, buf, c);
      // An error means the copy is not what the app drew: the buffer is not shown.
      if (!gl_errors()) {
        if (now.context) fence = L.glFenceSync(0x9117 /* GL_SYNC_GPU_COMMANDS_COMPLETE */, 0);
        L.glFlush();
        ok = 1;
      }
    }
#else
    // The buffer is memory: read the rows (the bottom one first) into it, then turn them over. A buffer of another size than the
    // pbuffer (a window that was resized: its producer makes a new surface, so this only has to be sensible meanwhile) is
    // first scaled with GL_LINEAR into a texture of its size, flipped as it goes.
    int scaled = buf->width != w->width || buf->height != w->height;
    int width = buf->width, height = buf->height;
    size_t row = (size_t)buf->stride * 4;
    unsigned texture = 0, framebuffer = 0;
    gl_errors();
    if (buf->bits && (buf->format == APKSIM_FORMAT_RGBA_8888 || buf->format == APKSIM_FORMAT_RGBX_8888 || buf->format == APKSIM_FORMAT_BGRA_8888)) {
      bind_source(w);
      if (scaled) {
        L.glGenTextures(1, &texture);
        L.glBindTexture(0x0DE1, texture);
        // In the pbuffer's format (see TexFormat). A float config's read-back below as RGBA bytes is refused by GL: such a
        // window's swap fails rather than writing wrong colours.
        L.glTexImage2D(0x0DE1, 0, (int)w->color.internal, width, height, 0, w->color.format, w->color.type, NULL);
        L.glGenFramebuffers(1, &framebuffer);
        L.glBindFramebuffer(0x8CA9 /* GL_DRAW_FRAMEBUFFER */, framebuffer);
        L.glFramebufferTexture2D(0x8CA9, 0x8CE0 /* GL_COLOR_ATTACHMENT0 */, 0x0DE1, texture, 0);
        L.glBlitFramebuffer(0, 0, w->width, w->height, 0, height, width, 0, 0x4000 /* GL_COLOR_BUFFER_BIT */, 0x2601 /* GL_LINEAR */);
        L.glBindFramebuffer(0x8CA8 /* GL_READ_FRAMEBUFFER */, framebuffer);
      }
      L.glPixelStorei(0x0D02 /* GL_PACK_ROW_LENGTH */, buf->stride);
      L.glPixelStorei(0x0D05 /* GL_PACK_ALIGNMENT */, 4);
      L.glReadPixels(0, 0, width, height, 0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, buf->bits);
      L.glPixelStorei(0x0D02, 0);
      if (scaled) {
        L.glBindFramebuffer(0x8CA8, 0);
        L.glDeleteFramebuffers(1, &framebuffer);
        L.glDeleteTextures(1, &texture);
      }
      unsigned char *rows = buf->bits, *tmp = scaled ? NULL : malloc(row);
      if (scaled || tmp) {
        for (int top = 0, bottom = height - 1; !scaled && top < bottom; top++, bottom--) {
          memcpy(tmp, rows + (size_t)top * row, row);
          memcpy(rows + (size_t)top * row, rows + (size_t)bottom * row, row);
          memcpy(rows + (size_t)bottom * row, tmp, row);
        }
        free(tmp);
        if (buf->format == APKSIM_FORMAT_BGRA_8888) {
          for (int y = 0; y < height; y++) {
            unsigned char *p = rows + (size_t)y * row;
            for (int x = 0; x < width; x++, p += 4) {
              unsigned char red = p[0];
              p[0] = p[2];
              p[2] = red;
            }
          }
        }
        ok = 1;
      }
      if (ok && gl_errors()) ok = 0;
    }
#endif
    if (ok && !now.context) {
      // Nothing of the app's to wait on its fence: wait here, with the copy context still current.
      L.glFlush();
      egl_angle_unlock();
      L.glFinish();
      egl_angle_lock();
    }
  }
  restore_state(w->display, now.context, now.draw, now.read);
  egl_angle_unlock();
  if (fence) {
    // The buffer's reader (a layer, a CPU map) does not wait for Metal: the thread that swaps waits for the GPU here, where a
    // device would hand the compositor a fence.
    L.glClientWaitSync(fence, 0, UINT64_MAX);
    egl_angle_lock();
    L.glDeleteSync(fence);
    egl_angle_unlock();
  }
  pthread_mutex_unlock(&w->copy_mutex);
  if (!ok) {
    apksim_window_cancel(w->native, buf);
    our_error = EGL_BAD_ALLOC;
    return EGL_FALSE;
  }
  int64_t at = w->presentation_ns ? w->presentation_ns : APKSIM_TIMESTAMP_AUTO;
  w->presentation_ns = 0;
  // The buffer is the window's again whether or not the queue took it.
  if (apksim_window_queue(w->native, buf, at) < 0) {
    our_error = EGL_BAD_NATIVE_WINDOW;
    return EGL_FALSE;
  }
  return EGL_TRUE;
}

// ---------------------------------------------------------------- AHardwareBuffer images
// An engine's external textures (Flutter's): AHardwareBuffer_fromHardwareBuffer, then eglGetNativeClientBufferANDROID, then
// eglCreateImageKHR(EGL_NATIVE_BUFFER_ANDROID) and glEGLImageTargetTexture2DOES. The buffer itself is the client buffer, as on a
// device; the image is made from the buffer's IOSurface (nativewindow.h's apksim_hardware_buffer_describe).
static EGLClientBuffer w_eglGetNativeClientBufferANDROID(const void *b) {
  begin_call();
  void *surface = NULL;
  int32_t width = 0, height = 0, format = 0;
  if (!b || !import_linked() || apksim_hardware_buffer_describe(b, &surface, &width, &height, &format) < 0) {
    our_error = EGL_BAD_PARAMETER;
    return NULL;
  }
  return (EGLClientBuffer)b;
}

#ifdef __APPLE__
// The Objective-C runtime, used by name so that this library links neither Metal nor needs a .m file. Loaded under the lock by
// the first image made.
static struct {
  int tried, ok;
  void *(*send)(void);  // objc_msgSend, cast to each call's exact type below
  void *descriptor_class;
  void *sel_alloc, *sel_init, *sel_pixel_format, *sel_width, *sel_height, *sel_usage, *sel_new_texture, *sel_release;
} objc;

static int objc_load(void) {
  if (objc.tried) return objc.ok;
  objc.tried = 1;
  void *(*get_class)(const char *) = dlsym(RTLD_DEFAULT, "objc_getClass");
  void *(*selector)(const char *) = dlsym(RTLD_DEFAULT, "sel_registerName");
  objc.send = dlsym(RTLD_DEFAULT, "objc_msgSend");
  // ANGLE has Metal loaded already; this is for a process that reaches here before it does.
  if (!dlopen("/System/Library/Frameworks/Metal.framework/Metal", RTLD_LAZY) || !get_class || !selector || !objc.send) return 0;
  objc.descriptor_class = get_class("MTLTextureDescriptor");
  if (!objc.descriptor_class) return 0;
  objc.sel_alloc = selector("alloc");
  objc.sel_init = selector("init");
  objc.sel_pixel_format = selector("setPixelFormat:");
  objc.sel_width = selector("setWidth:");
  objc.sel_height = selector("setHeight:");
  objc.sel_usage = selector("setUsage:");
  objc.sel_new_texture = selector("newTextureWithDescriptor:iosurface:plane:");
  objc.sel_release = selector("release");
  return objc.ok = 1;
}

static void objc_release(void *object) { ((void (*)(void *, void *))objc.send)(object, objc.sel_release); }

// A +1 MTLTexture of `device` over an IOSurface (its first plane, BGRA8Unorm), or NULL. The texture shows what the CPU writes
// into the surface, and keeps the surface alive. alloc/init and new... return owned objects: nothing here is autoreleased, which
// matters on a thread without an autorelease pool.
static void *metal_texture(void *device, void *iosurface, int width, int height) {
  if (!objc_load()) return NULL;
  void *(*msg)(void *, void *) = (void *(*)(void *, void *))objc.send;
  void *desc = msg(msg(objc.descriptor_class, objc.sel_alloc), objc.sel_init);
  if (!desc) return NULL;
  ((void (*)(void *, void *, unsigned long))objc.send)(desc, objc.sel_pixel_format, 80 /* MTLPixelFormatBGRA8Unorm */);
  ((void (*)(void *, void *, unsigned long))objc.send)(desc, objc.sel_width, (unsigned long)width);
  ((void (*)(void *, void *, unsigned long))objc.send)(desc, objc.sel_height, (unsigned long)height);
  ((void (*)(void *, void *, unsigned long))objc.send)(desc, objc.sel_usage, 1 /* MTLTextureUsageShaderRead */);
  // The descriptor's default storage mode: an IOSurface texture is not Managed on Apple silicon.
  void *texture = ((void *(*)(void *, void *, void *, void *, unsigned long))objc.send)(device, objc.sel_new_texture, desc, iosurface, 0);
  objc_release(desc);
  return texture;
}

// ANGLE's own Metal device for a display (the texture must be of the device the image is made on), found once per display.
// Under the lock.
static void *metal_device(EGLDisplay d) {
  static struct { EGLDisplay display; void *device; } cache[4];
  size_t free_slot = sizeof cache / sizeof cache[0];
  for (size_t i = 0; i < sizeof cache / sizeof cache[0]; i++) {
    if (cache[i].display == d) return cache[i].device;
    if (!cache[i].display && free_slot > i) free_slot = i;
  }
  static void *volatile display_fn, *volatile device_fn;
  EGLBoolean (*query_display)(EGLDisplay, EGLint, EGLAttrib *) = (EGLBoolean (*)(EGLDisplay, EGLint, EGLAttrib *))cached_real(&display_fn, "eglQueryDisplayAttribEXT");
  EGLBoolean (*query_device)(void *, EGLint, EGLAttrib *) = (EGLBoolean (*)(void *, EGLint, EGLAttrib *))cached_real(&device_fn, "eglQueryDeviceAttribEXT");
  EGLAttrib egl_device = 0, metal = 0;
  if (!query_display || !query_device || !query_display(d, EGL_DEVICE_EXT, &egl_device) || !egl_device ||
      !query_device((void *)egl_device, EGL_METAL_DEVICE_ANGLE, &metal) || !metal) {
    return NULL;
  }
  if (free_slot < sizeof cache / sizeof cache[0]) {
    cache[free_slot].display = d;
    cache[free_slot].device = (void *)metal;
  }
  return (void *)metal;
}
#endif

// An EGLImage of an AHardwareBuffer.
static EGLImage native_buffer_image(EGLDisplay d, EGLClientBuffer b) {
  void *surface = NULL;
  int32_t width = 0, height = 0, format = 0;
  // A pointer that is no buffer of ours (an ANativeWindowBuffer of other code) is no image source.
  if (!b || !import_linked() || apksim_hardware_buffer_describe(b, &surface, &width, &height, &format) < 0 || !surface) {
    our_error = EGL_BAD_PARAMETER;
    return NULL;
  }
#ifdef __APPLE__
  static void *volatile create_fn;
  EGLImage (*create)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLint *) =
      (EGLImage (*)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLint *))cached_real(&create_fn, "eglCreateImageKHR");
  if (!create || atomic_load(&state) != LOADED) {
    no_library();
    return NULL;
  }
  // The buffer's IOSurface as a Metal texture of ANGLE's device, which ANGLE then takes as an image. The attributes (a device's
  // accepts only EGL_IMAGE_PRESERVED_KHR) are not passed on: ANGLE's image keeps its texture whatever they say.
  egl_angle_lock();
  EGLImage image = NULL;
  void *device = metal_device(d);
  void *texture = device ? metal_texture(device, surface, width, height) : NULL;
  if (texture) {
    image = create(d, EGL_NO_CONTEXT, EGL_METAL_TEXTURE_ANGLE, texture, NULL);
    // ANGLE's Metal image retains the texture it is given, so ours is let go of now; the image's lifetime is ANGLE's.
    objc_release(texture);
  }
  egl_angle_unlock();
  if (!device) our_error = EGL_BAD_ACCESS;
  else if (!texture) our_error = EGL_BAD_ALLOC;
  return image;
#else
  // Mesa takes an image of a dma-buf (EGL_LINUX_DMA_BUF_EXT), which a window's or a buffer's plain memory is not.
  our_error = EGL_BAD_PARAMETER;
  return NULL;
#endif
}

// eglCreateImage and eglCreateImageKHR: EGL_NATIVE_BUFFER_ANDROID is ours, every other target the library's.
static EGLImage w_eglCreateImageKHR(EGLDisplay d, EGLContext c, EGLenum t, EGLClientBuffer b, const EGLint *a) {
  begin_call();
  if (t == EGL_NATIVE_BUFFER_ANDROID) return native_buffer_image(d, b);
  static void *volatile fn;
  EGLImage (*f)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLint *) =
      (EGLImage (*)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLint *))cached_real(&fn, "eglCreateImageKHR");
  if (!f) {
    no_library();
    return NULL;
  }
  egl_angle_lock();
  EGLImage r = f(d, c, t, b, a);
  egl_angle_unlock();
  return r;
}
static EGLImage w_eglCreateImage(EGLDisplay d, EGLContext c, EGLenum t, EGLClientBuffer b, const EGLAttrib *a) {
  begin_call();
  if (t == EGL_NATIVE_BUFFER_ANDROID) return native_buffer_image(d, b);
  static void *volatile fn;
  EGLImage (*f)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLAttrib *) =
      (EGLImage (*)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLAttrib *))cached_real(&fn, "eglCreateImage");
  if (!f) {
    no_library();
    return NULL;
  }
  egl_angle_lock();
  EGLImage r = f(d, c, t, b, a);
  egl_angle_unlock();
  return r;
}

static EGLBoolean swap_buffers(EGLDisplay d, EGLSurface s) {
  begin_call();
  if (!L.eglSwapBuffers) {
    no_library();
    return EGL_FALSE;
  }
  Window *w = find_window(s);
  if (w) {
    EGLBoolean r = swap_window(w);
    window_unref(w);
    return r;
  }
  egl_angle_lock();
  EGLBoolean r = L.eglSwapBuffers(d, s);
  egl_angle_unlock();
  return r;
}
static EGLBoolean w_eglSwapBuffers(EGLDisplay d, EGLSurface s) { return swap_buffers(d, s); }
// The damage region is ignored: a pbuffer is copied whole.
static EGLBoolean w_eglSwapBuffersWithDamageKHR(EGLDisplay d, EGLSurface s, EGLint *rects, EGLint n) { return swap_buffers(d, s); }
static EGLBoolean w_eglSwapBuffersWithDamageEXT(EGLDisplay d, EGLSurface s, EGLint *rects, EGLint n) { return swap_buffers(d, s); }

// ---------------------------------------------------------------- names
// eglGetProcAddress and the Java bindings: ours first, then GL's, then the extensions the census does not list; and only
// where the library has such a function (an extension it lacks must not look supported).
static void *extra_proc(const char *n) {
  static const struct { const char *proc; void *fn; } extra_table[] = {
      {"eglGetPlatformDisplayEXT", (void *)w_eglGetPlatformDisplayEXT},
      {"eglCreatePlatformWindowSurfaceEXT", (void *)w_eglCreatePlatformWindowSurfaceEXT},
      {"eglSwapBuffersWithDamageEXT", (void *)w_eglSwapBuffersWithDamageEXT},
  };
  for (size_t i = 0; i < sizeof extra_table / sizeof extra_table[0]; i++) {
    if (!strcmp(n, extra_table[i].proc)) return extra_table[i].fn;
  }
  return NULL;
}

// Whether a name of ours may be handed out: the loaded library has it too (an extension it lacks must not look supported), or
// it needs nothing of the library (the AHardwareBuffer to client buffer step).
static int offered(const char *n) {
  return egl_angle_real(n) || (atomic_load(&state) == LOADED && !strcmp(n, "eglGetNativeClientBufferANDROID"));
}

static void *our_proc(const char *n) {
  if (!n || (strncmp(n, "egl", 3) && strncmp(n, "gl", 2))) return NULL;
  void *p = egl_lookup(n);
  if (!p) p = gles_ext_proc(n);
  if (!p) p = extra_proc(n);
  return p && offered(n) ? p : NULL;
}

// Java's downcalls (FFM) use the host's calling convention, ELF code AAPCS64: they differ for GLES functions with narrow
// or stack-passed arguments on the Mac (gles_procs.c). So a GL name answers its host-ABI wrapper; the EGL wrappers take at
// most 6 arguments, none narrow, so the same ones serve both.
const void *egl_angle_proc(const char *n) {
  if (!n || (strncmp(n, "egl", 3) && strncmp(n, "gl", 2))) return NULL;
  void *p = n[0] == 'e' ? our_proc(n) : gles_host_proc(n);
  return p && offered(n) ? p : NULL;
}

static void *w_eglGetProcAddress(const char *n) {
  begin_call();
  if (!egl_angle_open(NULL)) return NULL;
  void *p = our_proc(n);
  // The library's own function is not serialized: that is the app's choice of a name this file does not wrap.
  return p ? p : n && L.eglGetProcAddress ? L.eglGetProcAddress(n) : NULL;
}

// What an ELF library's imports are bound to (libEGL.so; libGLESv2.so and libGLESv3.so through gles_lookup). The names are the
// NDK's: scripts/native-census.py reads this table.
void *egl_lookup(const char *name) {
  static const struct { const char *name; void *fn; } egl_table[] = {
#define E(n, f) {n, (void *)f}
      E("eglBindAPI", w_eglBindAPI), E("eglBindTexImage", w_eglBindTexImage), E("eglChooseConfig", w_eglChooseConfig),
      E("eglClientWaitSync", w_eglClientWaitSync), E("eglClientWaitSyncKHR", w_eglClientWaitSyncKHR),
      E("eglCopyBuffers", w_eglCopyBuffers), E("eglCreateContext", w_eglCreateContext), E("eglCreateImage", w_eglCreateImage),
      E("eglCreateImageKHR", w_eglCreateImageKHR), E("eglCreateNativeClientBufferANDROID", w_eglCreateNativeClientBufferANDROID),
      E("eglCreatePbufferFromClientBuffer", w_eglCreatePbufferFromClientBuffer),
      E("eglCreatePbufferSurface", w_eglCreatePbufferSurface), E("eglCreatePixmapSurface", w_eglCreatePixmapSurface),
      E("eglCreatePlatformPixmapSurface", w_eglCreatePlatformPixmapSurface),
      E("eglCreatePlatformWindowSurface", w_eglCreatePlatformWindowSurface), E("eglCreateSync", w_eglCreateSync),
      E("eglCreateSyncKHR", w_eglCreateSyncKHR), E("eglCreateWindowSurface", w_eglCreateWindowSurface),
      E("eglDestroyContext", w_eglDestroyContext), E("eglDestroyImage", w_eglDestroyImage),
      E("eglDestroyImageKHR", w_eglDestroyImageKHR), E("eglDestroySurface", w_eglDestroySurface),
      E("eglDestroySync", w_eglDestroySync), E("eglDestroySyncKHR", w_eglDestroySyncKHR),
      E("eglGetConfigAttrib", w_eglGetConfigAttrib), E("eglGetConfigs", w_eglGetConfigs),
      E("eglGetCurrentContext", w_eglGetCurrentContext), E("eglGetCurrentDisplay", w_eglGetCurrentDisplay),
      E("eglGetCurrentSurface", w_eglGetCurrentSurface), E("eglGetDisplay", w_eglGetDisplay), E("eglGetError", w_eglGetError),
      E("eglGetNativeClientBufferANDROID", w_eglGetNativeClientBufferANDROID),
      E("eglGetPlatformDisplay", w_eglGetPlatformDisplay), E("eglGetProcAddress", w_eglGetProcAddress),
      E("eglGetSyncAttrib", w_eglGetSyncAttrib), E("eglGetSyncAttribKHR", w_eglGetSyncAttribKHR),
      E("eglInitialize", w_eglInitialize), E("eglMakeCurrent", w_eglMakeCurrent),
      E("eglPresentationTimeANDROID", w_eglPresentationTimeANDROID), E("eglQueryAPI", w_eglQueryAPI),
      E("eglQueryContext", w_eglQueryContext), E("eglQueryString", w_eglQueryString), E("eglQuerySurface", w_eglQuerySurface),
      E("eglReleaseTexImage", w_eglReleaseTexImage), E("eglReleaseThread", w_eglReleaseThread),
      E("eglSignalSyncKHR", w_eglSignalSyncKHR), E("eglSurfaceAttrib", w_eglSurfaceAttrib),
      E("eglSwapBuffers", w_eglSwapBuffers), E("eglSwapBuffersWithDamageKHR", w_eglSwapBuffersWithDamageKHR),
      E("eglSwapInterval", w_eglSwapInterval), E("eglTerminate", w_eglTerminate), E("eglWaitClient", w_eglWaitClient),
      E("eglWaitGL", w_eglWaitGL), E("eglWaitNative", w_eglWaitNative), E("eglWaitSync", w_eglWaitSync),
      E("eglWaitSyncKHR", w_eglWaitSyncKHR),
#undef E
  };
  if (strncmp(name, "egl", 3) && strncmp(name, "gl", 2)) return NULL;  // not an EGL or GL name: skip the table walk
  for (size_t i = 0; i < sizeof egl_table / sizeof egl_table[0]; i++) {
    if (!strcmp(name, egl_table[i].name)) return egl_table[i].fn;
  }
  return gles_lookup(name);
}

// ---------------------------------------------------------------- Java: dev.apksim.gl.Gl
JNIEXPORT jstring JNICALL Java_dev_apksim_gl_Gl_00024Native_open(JNIEnv *env, jclass c, jstring dir) {
  const char *path = dir ? (*env)->GetStringUTFChars(env, dir, NULL) : NULL;
  const char *opened = egl_angle_open(path);
  if (path) (*env)->ReleaseStringUTFChars(env, dir, path);
  return opened ? (*env)->NewStringUTF(env, opened) : NULL;
}

JNIEXPORT jlong JNICALL Java_dev_apksim_gl_Gl_00024Native_proc(JNIEnv *env, jclass c, jstring name) {
  if (!name) return 0;
  const char *n = (*env)->GetStringUTFChars(env, name, NULL);
  if (!n) return 0;
  jlong address = (jlong)(uintptr_t)egl_angle_proc(n);
  (*env)->ReleaseStringUTFChars(env, name, n);
  return address;
}
