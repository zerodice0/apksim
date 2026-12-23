// Calls native/metaldefer.c as ANGLE does, on the Mac's own Metal device (scripts/metaldefer-check.sh builds it and runs
// one case a process: a case that ends the process fails alone).
//   metaldefer-check compile|many|released|refused|cache
#import <Metal/Metal.h>
#include <objc/runtime.h>
#include <stdatomic.h>
#include <unistd.h>

#include "egl_angle.h"
#include "shadercache.h"

static int failures;
static const char *which;

static void check(int ok, const char *what) {
  if (!ok) {
    fprintf(stderr, "metaldefer-check %s: FAILED: %s\n", which, what);
    failures++;
  }
}

// ---------------------------------------------------------------- Metal's two compiles, watched and made to fail
typedef id (*Now)(id, SEL, NSString *, MTLCompileOptions *, NSError **);
typedef void (*Later)(id, SEL, NSString *, MTLCompileOptions *, MTLNewLibraryCompletionHandler);
static Now metal_now;
static Later metal_later;
static int fail_all;                    // both compiles answer an error, as with Metal's compiler gone
static dispatch_semaphore_t held;       // while set, an asynchronous compile's answer waits for it
static atomic_int started, ended;       // asynchronous compiles

static NSError *gone(void) { return [NSError errorWithDomain:@"check" code:1 userInfo:@{NSLocalizedDescriptionKey : @"no compiler"}]; }

static id now_or_fail(id self, SEL cmd, NSString *source, MTLCompileOptions *options, NSError **error) {
  if (!fail_all) return metal_now(self, cmd, source, options, error);
  if (error) *error = gone();
  return nil;
}

static void later_watched(id self, SEL cmd, NSString *source, MTLCompileOptions *options, MTLNewLibraryCompletionHandler handler) {
  atomic_fetch_add(&started, 1);
  dispatch_semaphore_t wait = held;
  MTLNewLibraryCompletionHandler answered = ^(id<MTLLibrary> library, NSError *error) {
    handler(library, error);
    atomic_fetch_add(&ended, 1);
  };
  MTLNewLibraryCompletionHandler watched = !wait ? answered : ^(id<MTLLibrary> library, NSError *error) {
    // Metal answers a source it has cached on the calling thread, which must not wait here.
    dispatch_async(dispatch_get_global_queue(0, 0), ^{
      dispatch_semaphore_wait(wait, DISPATCH_TIME_FOREVER);
      answered(library, error);
    });
  };
  if (!fail_all) {
    metal_later(self, cmd, source, options, watched);
    return;
  }
  dispatch_async(dispatch_get_global_queue(0, 0), ^{ watched(nil, gone()); });
}

static IMP replace(id device, SEL selector, IMP with) {
  Method m = class_getInstanceMethod(object_getClass(device), selector);
  return m ? method_setImplementation(m, with) : NULL;
}

static void all_ended(void) {
  while (atomic_load(&ended) < atomic_load(&started)) usleep(1000);
}

// ---------------------------------------------------------------- sources and what a library gives
static uint32_t nonce;  // Metal keeps what it compiled on disk: every run's sources are new

static NSString *good(int i) {
  return [NSString stringWithFormat:@"#include <metal_stdlib>\nusing namespace metal;\nconstant int k [[function_constant(0)]];\n"
                                    @"kernel void f(device int *out [[buffer(0)]]) { out[0] = k + %d; }\n"
                                    @"kernel void plain(device int *out [[buffer(0)]]) { out[0] = %d; }\n// %u\n", i, i, nonce];
}

static NSString *broken(int i) { return [NSString stringWithFormat:@"kernel void f( { not Metal %d %u\n", i, nonce]; }

static id<MTLLibrary> linked(id<MTLDevice> device, NSString *source) {
  NSError *error = nil;
  apksim_metal_defer(1);
  id<MTLLibrary> library = [device newLibraryWithSource:source options:[MTLCompileOptions new] error:&error];
  apksim_metal_defer(0);
  return library;
}

static int stands_in(id library) { return library && !strcmp(object_getClassName(library), "ApksimDeferredLibrary"); }

// Both ways of asking, and a pipeline of each function: they are Metal's.
static int gives_functions(id<MTLDevice> device, id<MTLLibrary> library) {
  MTLFunctionConstantValues *values = [MTLFunctionConstantValues new];
  int k = 7;
  [values setConstantValue:&k type:MTLDataTypeInt atIndex:0];
  NSError *error = nil;
  id<MTLFunction> plain = [library newFunctionWithName:@"plain"];
  id<MTLFunction> special = [library newFunctionWithName:@"f" constantValues:values error:&error];
  return plain && special && [device newComputePipelineStateWithFunction:plain error:&error] &&
         [device newComputePipelineStateWithFunction:special error:&error];
}

static int gives_none(id<MTLLibrary> library) {
  NSError *error = nil;
  id<MTLFunction> plain = [library newFunctionWithName:@"plain"];
  id<MTLFunction> special = [library newFunctionWithName:@"f" constantValues:[MTLFunctionConstantValues new] error:&error];
  return !plain && !special && error.localizedDescription.length > 0;
}

// ---------------------------------------------------------------- the disk cache's entries
static const char value[64] = "a program's binary";

static void store(int key) { apksim_shader_cache_set(&key, sizeof key, value, sizeof value); }
static int cached(int key) { return apksim_shader_cache_get(&key, sizeof key, NULL, 0) == (long)sizeof value; }

// ---------------------------------------------------------------- cases
static void compile_case(id<MTLDevice> device) {
  id<MTLLibrary> library = linked(device, good(1));
  check(stands_in(library), "inside a link a stand-in is answered");
  check(gives_functions(device, library), "the stand-in gives functions, specialised ones too");
  check([library respondsToSelector:@selector(functionNames)] && library.functionNames.count == 2,
        "the stand-in passes other messages to the library");

  NSError *error = nil;
  id<MTLLibrary> direct = [device newLibraryWithSource:good(2) options:nil error:&error];
  check(direct && !stands_in(direct), "outside a link the library itself is answered");
  apksim_metal_defer(1);
  dispatch_semaphore_t other = dispatch_semaphore_create(0);
  __block id<MTLLibrary> elsewhere = nil;
  [NSThread detachNewThreadWithBlock:^{
    elsewhere = [device newLibraryWithSource:good(3) options:nil error:NULL];
    dispatch_semaphore_signal(other);
  }];
  dispatch_semaphore_wait(other, DISPATCH_TIME_FOREVER);
  apksim_metal_defer(0);
  check(elsewhere && !stands_in(elsewhere), "another thread's compile is not put off by this thread's link");
}

// Programs linked one after another, a source in three refused, all asked afterwards.
static void many_case(id<MTLDevice> device) {
  enum { N = 60 };
  NSMutableArray *libraries = [NSMutableArray array];
  for (int i = 0; i < N; i++) [libraries addObject:linked(device, i % 3 ? good(100 + i) : broken(100 + i))];
  int right = 0;
  for (int i = N - 1; i >= 0; i--) right += i % 3 ? gives_functions(device, libraries[i]) : gives_none(libraries[i]);
  check(right == N, "each of many programs gets its own answer");
}

// A program deleted (its context destroyed) before Metal has compiled it.
static void released_case(id<MTLDevice> device) {
  held = dispatch_semaphore_create(0);
  @autoreleasepool {
    for (int i = 0; i < 20; i++) linked(device, i % 3 ? good(200 + i) : broken(200 + i));
  }
  check(atomic_load(&ended) == 0, "the libraries are let go of before their compiles end");
  for (int i = 0; i < 20; i++) dispatch_semaphore_signal(held);
  all_ended();
  held = nil;
  check(gives_functions(device, linked(device, good(300))), "a program after them still compiles");
}

// Metal refuses a source and then everything: the process goes on, and the library has no functions.
static void refused_case(id<MTLDevice> device) {
  id<MTLLibrary> library = linked(device, broken(1));
  check(stands_in(library), "a broken source links");
  check(gives_none(library), "a refused source has no functions, and says why");
  fail_all = 1;
  library = linked(device, good(2));
  check(gives_none(library), "with no compile working there are no functions, and no abort");
}

static void cache_case(id<MTLDevice> device) {
  held = dispatch_semaphore_create(0);  // the store comes first
  apksim_metal_defer(1);
  id<MTLLibrary> library = [device newLibraryWithSource:good(1) options:nil error:NULL];
  id<MTLLibrary> refused = [device newLibraryWithSource:broken(1) options:nil error:NULL];
  store(1);
  apksim_metal_defer(0);
  check(cached(1), "an entry is there while Metal compiles");
  dispatch_semaphore_signal(held);
  dispatch_semaphore_signal(held);
  all_ended();
  held = nil;
  check(!cached(1), "the entry of a program with a refused source is removed");
  check(gives_functions(device, library) && gives_none(refused), "its other source compiled");

  apksim_metal_defer(1);  // Metal's answer comes first
  refused = [device newLibraryWithSource:broken(2) options:nil error:NULL];
  check(gives_none(refused), "the source is refused before the store");
  store(2);
  apksim_metal_defer(0);
  check(!cached(2), "an entry stored after the refusal is removed");

  store(3);  // as a launch that ended before Metal answered leaves it
  apksim_metal_defer(1);
  check(cached(3), "a broken program's entry is loaded");
  refused = [device newLibraryWithSource:broken(3) options:nil error:NULL];
  apksim_metal_defer(0);
  all_ended();
  check(!cached(3), "an entry loaded for a program with a refused source is removed");

  apksim_metal_defer(1);
  library = [device newLibraryWithSource:good(4) options:nil error:NULL];
  store(4);
  apksim_metal_defer(0);
  refused = linked(device, broken(5));
  store(6);  // outside a link
  all_ended();
  check(cached(4), "a program that compiled keeps its entry beside a refused one");
  check(cached(6), "an entry stored outside a link stays");
}

int main(int argc, char **argv) {
  static const struct { const char *name; void (*run)(id<MTLDevice>); } cases[] = {
      {"compile", compile_case}, {"many", many_case}, {"released", released_case}, {"refused", refused_case}, {"cache", cache_case}};
  which = argc == 2 ? argv[1] : "";
  nonce = arc4random();
  alarm(120);  // a compile nobody answers
  @autoreleasepool {
    id<MTLDevice> device = MTLCreateSystemDefaultDevice();
    if (!device) {
      fprintf(stderr, "metaldefer-check: no Metal device\n");
      return 1;
    }
    metal_now = (Now)replace(device, @selector(newLibraryWithSource:options:error:), (IMP)now_or_fail);
    metal_later = (Later)replace(device, @selector(newLibraryWithSource:options:completionHandler:), (IMP)later_watched);
    apksim_metal_defer_install((__bridge void *)device);
    if (apksim_shader_cache_open(argv[0])) apksim_shader_cache_watch(apksim_metal_defer_file);  // as egl_angle.c does
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; i++) {
      if (!strcmp(which, cases[i].name)) {
        cases[i].run(device);
        return failures != 0;
      }
    }
  }
  return 2;
}
