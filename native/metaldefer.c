// Mac only. ANGLE's Metal backend compiles each program's two MSL shaders inside glLinkProgram, one at a time, with
// -[MTLDevice newLibraryWithSource:options:error:]: an app that links a hundred programs before its first frame (Flutter's
// Impeller) waited seconds for them on its first launch. Here that call, made inside glLinkProgram (egl_angle.c), answers at
// once with a stand-in library and gives the source to Metal's asynchronous compile, which runs several at a time. Any use of
// the stand-in waits for its own compile: ANGLE asks a library for its function at the first draw with the program.
//
// This moves one failure: GL_LINK_STATUS is answered before Metal has compiled, so a source Metal refused (a fault in
// ANGLE's translator: the GLSL compiler had accepted the shader) says it linked, with an empty info log, and its draws get
// GL_INVALID_OPERATION; Metal's error is printed, and the stand-in has no functions. The program's binary in the disk cache
// (shadercache.c) holds that source: the files a link stored or loaded are removed when Metal refuses one of its sources,
// so that a later launch translates the program again.
#include <Block.h>
#include <CoreFoundation/CoreFoundation.h>
#include <dispatch/dispatch.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "egl_angle.h"

typedef struct File {
  struct File *next;
  char path[];
} File;

// One glLinkProgram. The cache's store and the compiles' ends come in either order: the later one removes the file.
typedef struct {
  _Atomic int holders;  // the linking thread, and each compile until it ends
  int refused;          // Metal refused one of its sources; under files_mutex, as the list
  File *files;
} Link;

typedef struct {
  dispatch_group_t done;
  id library;           // retained, nil when Metal refused the source; set, as error is, before `done` is left
  id error;             // retained: why it was refused
  Link *link;           // until the compile ends
  _Atomic int holders;  // the stand-in, and the compile until it ends
} Compile;

typedef id (*CompileNow)(id, SEL, id, id, id *);

static __thread Link *linking;  // the thread's glLinkProgram, while it is in one
static pthread_mutex_t files_mutex = PTHREAD_MUTEX_INITIALIZER;
static CompileNow compile_now;
static SEL sel_compile_later;
static Class stand_in;

static id send(id object, const char *selector) { return ((id(*)(id, SEL))objc_msgSend)(object, sel_registerName(selector)); }

static void release_link(Link *link) {
  if (atomic_fetch_sub(&link->holders, 1) != 1) return;
  for (File *f = link->files, *next; f; f = next) {
    next = f->next;
    free(f);
  }
  free(link);
}

static void refuse(Link *link) {
  pthread_mutex_lock(&files_mutex);
  link->refused = 1;
  for (File *f = link->files; f; f = f->next) unlink(f->path);
  pthread_mutex_unlock(&files_mutex);
}

void apksim_metal_defer_file(const char *path) {
  Link *link = linking;
  if (!link) return;
  size_t n = strlen(path) + 1;
  File *file = malloc(sizeof *file + n);
  if (!file) return;
  memcpy(file->path, path, n);
  pthread_mutex_lock(&files_mutex);
  if (link->refused) unlink(path);
  file->next = link->files;
  link->files = file;
  pthread_mutex_unlock(&files_mutex);
}

static void drop(Compile *c) {
  if (atomic_fetch_sub(&c->holders, 1) != 1) return;
  if (c->library) send(c->library, "release");
  if (c->error) send(c->error, "release");
  dispatch_release(c->done);
  free(c);
}

static Compile *compile_of(id self) { return *(Compile **)object_getIndexedIvars(self); }

static Compile *compiled(id self) {
  Compile *c = compile_of(self);
  dispatch_group_wait(c->done, DISPATCH_TIME_FOREVER);
  return c;
}

// The two ways ANGLE asks a library for a function, answered here because a refused source has none (and no library to ask).
static id function_named(id self, SEL cmd, id name) {
  return ((id(*)(id, SEL, id))objc_msgSend)(compiled(self)->library, cmd, name);
}

static id function_specialised(id self, SEL cmd, id name, id values, id *error) {
  Compile *c = compiled(self);
  if (c->library) return ((id(*)(id, SEL, id, id, id *))objc_msgSend)(c->library, cmd, name, values, error);
  if (error) *error = c->error;  // the stand-in's, which outlives the caller's use of it
  return nil;
}

static id forward(id self, SEL cmd, SEL selector) { return compiled(self)->library; }

static BOOL responds(id self, SEL cmd, SEL selector) {
  return class_respondsToSelector(stand_in, selector) ||
         ((BOOL(*)(id, SEL, SEL))objc_msgSend)(compiled(self)->library, cmd, selector);
}

static BOOL conforms(id self, SEL cmd, Protocol *protocol) {
  return ((BOOL(*)(id, SEL, Protocol *))objc_msgSend)(compiled(self)->library, cmd, protocol);
}

static void dealloc(id self, SEL cmd) {
  drop(compile_of(self));
  struct objc_super up = {self, class_getSuperclass(stand_in)};
  ((void (*)(struct objc_super *, SEL))objc_msgSendSuper)(&up, cmd);
}

// A library standing for the one `source` compiles to (+1, as the call it answers gives), or nil.
static id compile_later(id device, Link *link, id source, id options) {
  Compile *c = calloc(1, sizeof *c);
  id library = c ? class_createInstance(stand_in, sizeof c) : nil;
  if (!library) {
    free(c);
    return nil;
  }
  c->done = dispatch_group_create();
  c->link = link;
  atomic_fetch_add(&link->holders, 1);
  atomic_init(&c->holders, 2);
  *(Compile **)object_getIndexedIvars(library) = c;
  // The caller's string may borrow its bytes (ANGLE's do), and it frees them when this returns.
  CFMutableStringRef copy = CFStringCreateMutableCopy(NULL, 0, (CFStringRef)source);
  id own_options = options ? send(options, "copy") : nil;
  dispatch_group_enter(c->done);
  void (^ended)(id, id) = ^(id made, id error) {
    if (made) {
      c->library = send(made, "retain");
    } else {
      const char *why = error ? (const char *)send(send(error, "localizedDescription"), "UTF8String") : NULL;
      fprintf(stderr, "[apksim] GLES: a shader did not compile for Metal: %s\n", why ? why : "no reason given");
      c->error = send(error, "retain");
      refuse(c->link);  // before `done`: the file is gone by the time a draw fails
    }
    release_link(c->link);
    dispatch_group_leave(c->done);
    drop(c);
  };
  ((void (*)(id, SEL, id, id, void (^)(id, id)))objc_msgSend)(device, sel_compile_later, (id)copy, own_options, ended);
  if (own_options) send(own_options, "release");
  CFRelease(copy);
  return library;
}

static id new_library(id self, SEL cmd, id source, id options, id *error) {
  Link *link = linking;
  if (!link || !source) return compile_now(self, cmd, source, options, error);
  linking = NULL;  // Metal's asynchronous compile may come back through this method
  id library = compile_later(self, link, source, options);
  linking = link;
  if (!library) return compile_now(self, cmd, source, options, error);
  if (error) *error = nil;
  return library;
}

void apksim_metal_defer_install(void *device) {
  if (compile_now || !device) return;
  Class cls = object_getClass((id)device);
  Method now = class_getInstanceMethod(cls, sel_registerName("newLibraryWithSource:options:error:"));
  sel_compile_later = sel_registerName("newLibraryWithSource:options:completionHandler:");
  Class object = objc_getClass("NSObject");
  if (!now || !class_getInstanceMethod(cls, sel_compile_later) || !object) return;
  stand_in = objc_allocateClassPair(object, "ApksimDeferredLibrary", 0);
  if (!stand_in) return;
  class_addMethod(stand_in, sel_registerName("newFunctionWithName:"), (IMP)function_named, "@@:@");
  class_addMethod(stand_in, sel_registerName("newFunctionWithName:constantValues:error:"), (IMP)function_specialised, "@@:@@^@");
  class_addMethod(stand_in, sel_registerName("forwardingTargetForSelector:"), (IMP)forward, "@@::");
  class_addMethod(stand_in, sel_registerName("respondsToSelector:"), (IMP)responds, "B@::");
  class_addMethod(stand_in, sel_registerName("conformsToProtocol:"), (IMP)conforms, "B@:@");
  class_addMethod(stand_in, sel_registerName("dealloc"), (IMP)dealloc, "v@:");
  objc_registerClassPair(stand_in);
  compile_now = (CompileNow)method_getImplementation(now);
  method_setImplementation(now, (IMP)new_library);
}

void apksim_metal_defer(int on) {
  if (on) {
    linking = calloc(1, sizeof *linking);
    if (linking) atomic_init(&linking->holders, 1);
  } else if (linking) {
    release_link(linking);
    linking = NULL;
  }
}
