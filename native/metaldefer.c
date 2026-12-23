// Mac only. ANGLE's Metal backend compiles each program's two MSL shaders inside glLinkProgram, one at a time, with
// -[MTLDevice newLibraryWithSource:options:error:]: an app that links a hundred programs before its first frame (Flutter's
// Impeller) waited seconds for them on its first launch. Here that call, made inside glLinkProgram (egl_angle.c), answers at
// once with a stand-in library and gives the source to Metal's asynchronous compile, which runs several at a time. Any use of
// the stand-in waits for its own compile: ANGLE asks a library for its function at the first draw with the program.
//
// This moves one failure: GL_LINK_STATUS is answered before Metal has compiled, so a source Metal refused (a fault in
// ANGLE's translator: the GLSL compiler had accepted the shader) says it linked, and its draws get GL_INVALID_OPERATION;
// Metal's error is printed.
#include <Block.h>
#include <CoreFoundation/CoreFoundation.h>
#include <dispatch/dispatch.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>

#include "egl_angle.h"

typedef struct {
  dispatch_group_t done;
  id library;           // retained; set before `done` is left
  _Atomic int holders;  // the stand-in, and the compile until it ends
} Compile;

typedef id (*CompileNow)(id, SEL, id, id, id *);

static __thread int deferring;
static CompileNow compile_now;
static SEL sel_compile_later;
static Class stand_in;

static id send(id object, const char *selector) { return ((id(*)(id, SEL))objc_msgSend)(object, sel_registerName(selector)); }

static void drop(Compile *c) {
  if (atomic_fetch_sub(&c->holders, 1) != 1) return;
  if (c->library) send(c->library, "release");
  dispatch_release(c->done);
  free(c);
}

static Compile *compile_of(id self) { return *(Compile **)object_getIndexedIvars(self); }

static id the_library(id self) {
  Compile *c = compile_of(self);
  dispatch_group_wait(c->done, DISPATCH_TIME_FOREVER);
  return c->library;
}

static id forward(id self, SEL cmd, SEL selector) { return the_library(self); }

static BOOL responds(id self, SEL cmd, SEL selector) {
  return class_respondsToSelector(stand_in, selector) ||
         ((BOOL(*)(id, SEL, SEL))objc_msgSend)(the_library(self), cmd, selector);
}

static BOOL conforms(id self, SEL cmd, Protocol *protocol) {
  return ((BOOL(*)(id, SEL, Protocol *))objc_msgSend)(the_library(self), cmd, protocol);
}

static void dealloc(id self, SEL cmd) {
  drop(compile_of(self));
  struct objc_super up = {self, class_getSuperclass(stand_in)};
  ((void (*)(struct objc_super *, SEL))objc_msgSendSuper)(&up, cmd);
}

// A library standing for the one `source` compiles to (+1, as the call it answers gives), or nil.
static id compile_later(id device, SEL now, id source, id options) {
  Compile *c = calloc(1, sizeof *c);
  id library = c ? class_createInstance(stand_in, sizeof c) : nil;
  if (!library) {
    free(c);
    return nil;
  }
  c->done = dispatch_group_create();
  atomic_init(&c->holders, 2);
  *(Compile **)object_getIndexedIvars(library) = c;
  // The caller's string may borrow its bytes (ANGLE's do), and it frees them when this returns.
  CFMutableStringRef copy = CFStringCreateMutableCopy(NULL, 0, (CFStringRef)source);
  id own_options = options ? send(options, "copy") : nil;
  dispatch_group_enter(c->done);
  void (^ended)(id, id) = ^(id compiled, id error) {
    if (compiled) {
      c->library = send(compiled, "retain");
    } else {
      const char *why = error ? (const char *)send(send(error, "localizedDescription"), "UTF8String") : NULL;
      fprintf(stderr, "[apksim] GLES: a shader did not compile for Metal: %s\n", why ? why : "no reason given");
      // An empty library in its place: ANGLE finds no function in it and fails the draw.
      c->library = compile_now(device, now, (id)CFSTR("\n"), nil, NULL);
    }
    dispatch_group_leave(c->done);
    drop(c);
  };
  ((void (*)(id, SEL, id, id, void (^)(id, id)))objc_msgSend)(device, sel_compile_later, (id)copy, own_options, ended);
  if (own_options) send(own_options, "release");
  CFRelease(copy);
  return library;
}

static id new_library(id self, SEL cmd, id source, id options, id *error) {
  if (!deferring || !source) return compile_now(self, cmd, source, options, error);
  deferring = 0;  // Metal's asynchronous compile may come back through this method
  id library = compile_later(self, cmd, source, options);
  deferring = 1;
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
  class_addMethod(stand_in, sel_registerName("forwardingTargetForSelector:"), (IMP)forward, "@@::");
  class_addMethod(stand_in, sel_registerName("respondsToSelector:"), (IMP)responds, "B@::");
  class_addMethod(stand_in, sel_registerName("conformsToProtocol:"), (IMP)conforms, "B@:@");
  class_addMethod(stand_in, sel_registerName("dealloc"), (IMP)dealloc, "v@:");
  objc_registerClassPair(stand_in);
  compile_now = (CompileNow)method_getImplementation(now);
  method_setImplementation(now, (IMP)new_library);
}

void apksim_metal_defer(int on) { deferring = on; }
