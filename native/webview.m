// android.webkit.WebView over the Mac's WKWebView (dev.apksim.web.WebNative / WebHost; docs/internals/webview.md).
//
// Each page is a WKWebView in an off-screen window of its own. Every call from Java copies its arguments and queues a
// block on the Cocoa main thread's run loop, so the Android main thread never waits for WebKit and the order of calls
// is kept. Callbacks into Java (WebHost's static methods) come from that thread too and only post work elsewhere.
// Frames are snapshots of the view, drawn into buffers of the page's native window (nativewindow.h) on a queue of the
// page's own, and an unchanged snapshot is cancelled instead of queued. The last queued frame is kept too: a view that
// is drawn into a canvas and not into the window reads it (readFrame).
//
// Not the GCD main queue: simwindow.m's [NSApp run] never returns from a block queued there. Blocks and timers go on
// the main run loop in the common modes instead, which NSApp's own event loop and the launcher's park loop both run.
#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
#import <IOSurface/IOSurface.h>
#import <QuartzCore/QuartzCore.h>
#include <dlfcn.h>
#include <jni.h>
#include <math.h>
#include <objc/message.h>
#include <pthread.h>
#include <stdatomic.h>
#include "nativewindow.h"

// ---- Plumbing ---------------------------------------------------------------------------------------------------

static void onMain(dispatch_block_t block) {
  CFRunLoopRef main = CFRunLoopGetMain();
  CFRunLoopPerformBlock(main, kCFRunLoopCommonModes, block);
  CFRunLoopWakeUp(main);
}

static double nowMs(void) { return CACurrentMediaTime() * 1000.0; }

static pthread_mutex_t gLock = PTHREAD_MUTEX_INITIALIZER;  // gPages, gTokens, gNextToken; and a page's `lock` nests inside

// The window functions of libelfloader, found at first use: it is loaded (by NativeWindows) before any window exists.
static struct {
  void (*acquire)(ANativeWindow *);
  void (*release)(ANativeWindow *);
  int (*dequeue)(ANativeWindow *, apksim_buffer **);
  int (*queue)(ANativeWindow *, apksim_buffer *, int64_t);
  int (*cancel)(ANativeWindow *, apksim_buffer *);
  BOOL ok;
} W;

static BOOL windowApi(void) {
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    W.acquire = dlsym(RTLD_DEFAULT, "apksim_window_acquire");
    W.release = dlsym(RTLD_DEFAULT, "apksim_window_release");
    W.dequeue = dlsym(RTLD_DEFAULT, "apksim_window_dequeue");
    W.queue = dlsym(RTLD_DEFAULT, "apksim_window_queue");
    W.cancel = dlsym(RTLD_DEFAULT, "apksim_window_cancel");
    W.ok = W.acquire && W.release && W.dequeue && W.queue && W.cancel;
    if (!W.ok) NSLog(@"webview: apksim_window_* not found (libelfloader not loaded): pages draw no frames");
  });
  return W.ok;
}

// ---- JNI --------------------------------------------------------------------------------------------------------

static JavaVM *gVM;
static jclass gHost;  // dev.apksim.web.WebHost, a global reference
static jmethodID mEvent, mNavigation, mDownload, mConsole, mDialog, mBridge, mEvaluated, mCookies;
static NSString *gTmpDir;  // java.io.tmpdir: the one place the launcher's sandbox lets this process write

static NSString *NS(JNIEnv *env, jstring s) {
  if (!s) return nil;
  const jchar *c = (*env)->GetStringChars(env, s, NULL);
  if (!c) return nil;
  NSString *r = [NSString stringWithCharacters:(const unichar *)c length:(NSUInteger)(*env)->GetStringLength(env, s)];
  (*env)->ReleaseStringChars(env, s, c);
  return r;
}

static jstring JS(JNIEnv *env, NSString *s) {
  if (!s) return NULL;
  NSUInteger n = s.length;
  unichar *buf = malloc((n ? n : 1) * sizeof(unichar));
  [s getCharacters:buf range:NSMakeRange(0, n)];
  jstring r = (*env)->NewString(env, (const jchar *)buf, (jsize)n);
  free(buf);
  return r;
}

// Resolves the host class and its methods from a JNI call Java made (so FindClass uses WebNative's class loader).
static void ensureJni(JNIEnv *env) {
  if (gHost) return;
  JavaVM *vm = NULL;
  if ((*env)->GetJavaVM(env, &vm) != JNI_OK) return;
  jclass local = (*env)->FindClass(env, "dev/apksim/web/WebHost");
  if (!local) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); return; }
  jclass host = (*env)->NewGlobalRef(env, local);
  (*env)->DeleteLocalRef(env, local);
#define M(var, name, sig) var = (*env)->GetStaticMethodID(env, host, name, sig)
  M(mEvent, "event", "(JILjava/lang/String;Ljava/lang/String;II)V");
  M(mNavigation, "navigation", "(JJLjava/lang/String;ZZLjava/lang/String;)V");
  M(mDownload, "download", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V");
  M(mConsole, "console", "(JILjava/lang/String;Ljava/lang/String;I)V");
  M(mDialog, "dialog", "(JJILjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
  M(mBridge, "bridgeCall", "(JJLjava/lang/String;)V");
  M(mEvaluated, "evaluated", "(JILjava/lang/String;)V");
  M(mCookies, "cookiesChanged", "([Ljava/lang/String;)V");
#undef M
  if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); return; }
  jclass sys = (*env)->FindClass(env, "java/lang/System");
  jmethodID prop = sys ? (*env)->GetStaticMethodID(env, sys, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;") : NULL;
  if (prop) {
    jstring key = (*env)->NewStringUTF(env, "java.io.tmpdir");
    jstring v = (jstring)(*env)->CallStaticObjectMethod(env, sys, prop, key);
    if (!(*env)->ExceptionCheck(env)) gTmpDir = NS(env, v);
  }
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  gVM = vm;
  gHost = host;  // set last: callbacks check it
}

// The Cocoa main thread's environment, attached on its first callback.
static JNIEnv *cbEnv(void) {
  JNIEnv *env = NULL;
  if (!gHost) return NULL;
  if ((*gVM)->GetEnv(gVM, (void **)&env, JNI_VERSION_1_8) == JNI_OK) return env;
  JavaVMAttachArgs args = {JNI_VERSION_1_8, "apksim-webview-main", NULL};
  if ((*gVM)->AttachCurrentThreadAsDaemon(gVM, (void **)&env, &args) == JNI_OK) return env;
  return NULL;
}

static BOOL hostUp(void) { return cbEnv() != NULL; }

static void endCall(JNIEnv *env) {
  if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); }
  (*env)->PopLocalFrame(env, NULL);
}

// ---- State ------------------------------------------------------------------------------------------------------

enum { TK_NAV = 1, TK_BRIDGE, TK_ALERT, TK_CONFIRM, TK_PROMPT };

@class WPage;

// A completion handler WebKit is waiting on, answered by Java through a token.
@interface WToken : NSObject {
 @public
  int64_t token;
  int kind;
  id block;
  WKWebpagePreferences *prefs;
  WPage *page;
}
@end
@implementation WToken
@end

@interface WCookieObserver : NSObject <WKHTTPCookieStoreObserver>
@end

@interface WHook : NSObject <WKScriptMessageHandler>
@property(weak) WPage *page;
@end

@interface WPage : NSObject <WKNavigationDelegate, WKUIDelegate> {
 @public
  jlong handle;
  // Read by report() from any thread, written on the main thread under `lock`.
  pthread_mutex_t lock;
  NSString *urlStr;
  int w, h;
  float density;
  BOOL active;
  long frames;
  BOOL dead;
  // The last frame queued (under `lock`): its image, the device rows of it above the slice and its number; and whether
  // Java is told of every frame (a view drawn into canvases), not the window's first one alone.
  CGImageRef frameImage;
  double frameOffY;
  long long frameNumber;
  BOOL everyFrame;
  // The main thread's own.
  WKWebView *wv;
  NSWindow *win;
  WKUserContentController *ucc;
  WKPreferences *netPrefs;  // the configuration's, kept to change what the page may do on the network
  WKContentWorld *world;
  WHook *nativeHook;
  NSString *interfaces;
  BOOL jsEnabled;
  int loadNumber;           // the app's last load begun here (WebPage.loads), sent with each navigation's start and commit
  int appNavCount;          // loads the app started whose main-frame policy decision has not come yet
  double appNavAt;
  BOOL popupGesture;        // the next decision is of a window a page opened (window.open, target=_blank)
  NSString *askedPopupURL;  // a new-window navigation Java was asked about and allowed
  double askedPopupAt;
  BOOL stopRequested;
  BOOL downloadCancelled;  // the last load was cancelled because it is a download
  NSString *pendingURL;
  NSString *lastTitle;  // the title last reported, so the one known at a load's end goes out before FINISHED
  BOOL rulesOn;
  BOOL dnsPrefetchDefault, pcDefault;
  BOOL wrapApplied, wrapOffPending;
  BOOL wrap;       // the view's height is not fixed by its parent: the page's layout must not follow it
  BOOL visSet;     // setVisible was called: snapshots take the slice below
  int visTop, visH;  // device px from the view's top
  BOOL historyPending;
  NSString *lastHistUrl, *lastHistText;
  int lastHistBack, lastHistFwd;
  int lastCW, lastCH, lastSX, lastSY;
  // The frames whose focused element is a password field, by the id their script made: a recording leaves out what is
  // typed while there is one. And whether the last frame to report had an editable element focused.
  NSMutableSet<NSString *> *passwordFrames;
  BOOL editableFocus;
  // frames
  ANativeWindow *window;
  BOOL inflight;
  unsigned snapGen;
  double lastStart, boostUntil, timerDue;
  CFRunLoopTimerRef timer;
  BOOL firstFramePending;
  dispatch_queue_t copyQueue;
  uint64_t lastHash;  // copyQueue's own
  BOOL haveHash;
  int lastBW, lastBH;
  // fling
  CFRunLoopTimerRef flingTimer;
  float fvx, fvy, fx, fy;
  double flingLast, flingStart;
  float fracX, fracY;
  NSInteger eventNo;
}
@end

static NSMutableArray<WPage *> *gPages;
static NSMutableDictionary<NSNumber *, WPage *> *gById;  // live pages by handle; handles are never reused
static int64_t gNextId = 1;
static NSMutableDictionary<NSNumber *, WToken *> *gTokens;
static int64_t gNextToken = 1;
static BOOL gOffline;  // main thread
static WKContentRuleList *gRules;
static BOOL gRulesCompiling;
static int gCookieOps;  // cookie operations queued or running
static NSMutableArray<dispatch_block_t> *gPendingLoads;
static WKWebsiteDataStore *gStore;
static WCookieObserver *gCookieObs;
static NSString *gBridgeMarker;

// The page of a handle, nil for one that was never made or is destroyed: Java may still call with such a handle.
static WPage *PG(jlong h) {
  pthread_mutex_lock(&gLock);
  WPage *p = gById[@(h)];
  pthread_mutex_unlock(&gLock);
  return p;
}

#define PAGE(h) WPage *p = PG(h); if (!p) return

static BOOL isDead(WPage *p) {
  pthread_mutex_lock(&p->lock);
  BOOL d = p->dead;
  pthread_mutex_unlock(&p->lock);
  return d;
}

static NSArray<WPage *> *pagesCopy(void) {
  pthread_mutex_lock(&gLock);
  NSArray *a = [gPages copy];
  pthread_mutex_unlock(&gLock);
  return a;
}

static WToken *newToken(WPage *p, int kind, id block, WKWebpagePreferences *prefs) {
  WToken *t = [WToken new];
  t->kind = kind;
  t->block = block;
  t->prefs = prefs;
  t->page = p;
  pthread_mutex_lock(&gLock);
  t->token = gNextToken++;
  gTokens[@(t->token)] = t;
  pthread_mutex_unlock(&gLock);
  return t;
}

static WToken *takeToken(jlong token) {
  pthread_mutex_lock(&gLock);
  WToken *t = gTokens[@(token)];
  if (t) [gTokens removeObjectForKey:@(token)];
  pthread_mutex_unlock(&gLock);
  return t;
}

// Answers a handler on the main thread: the reply Java gave, or the default of a page that is gone (`reply` nil).
static void answer(WToken *t, BOOL ok, NSString *text) {
  switch (t->kind) {
    case TK_NAV: {
      WKNavigationActionPolicy pol = ok ? WKNavigationActionPolicyAllow : WKNavigationActionPolicyCancel;
      ((void (^)(WKNavigationActionPolicy, WKWebpagePreferences *))t->block)(pol, t->prefs);
      break;
    }
    case TK_BRIDGE:
    case TK_PROMPT:
      ((void (^)(NSString *))t->block)(ok ? text : nil);
      break;
    case TK_ALERT:
      ((void (^)(void))t->block)();
      break;
    case TK_CONFIRM:
      ((void (^)(BOOL))t->block)(ok);
      break;
  }
}

// ---- Callbacks into Java ----------------------------------------------------------------------------------------

static void hostEvent(WPage *p, int kind, NSString *url, NSString *text, int a, int b) {
  if (!gHost || isDead(p)) return;
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mEvent, p->handle, (jint)kind, JS(env, url), JS(env, text), (jint)a, (jint)b);
  endCall(env);
}

static void hostNavigation(WPage *p, int64_t token, NSString *url, BOOL mainFrame, BOOL gesture, NSString *method) {
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mNavigation, p->handle, (jlong)token, JS(env, url), (jboolean)mainFrame,
                               (jboolean)gesture, JS(env, method));
  endCall(env);
}

static void hostDownload(WPage *p, NSString *url, NSString *ua, NSString *disp, NSString *mime, long long length) {
  if (isDead(p)) return;
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mDownload, p->handle, JS(env, url), JS(env, ua), JS(env, disp), JS(env, mime),
                               (jlong)length);
  endCall(env);
}

static void hostConsole(WPage *p, int level, NSString *msg, NSString *src, int line) {
  if (isDead(p)) return;
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mConsole, p->handle, (jint)level, JS(env, msg), JS(env, src), (jint)line);
  endCall(env);
}

static void hostDialog(WPage *p, int64_t token, int kind, NSString *msg, NSString *def, NSString *url) {
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mDialog, p->handle, (jlong)token, (jint)kind, JS(env, msg), JS(env, def),
                               JS(env, url));
  endCall(env);
}

static void hostBridge(WPage *p, int64_t token, NSString *call) {
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mBridge, p->handle, (jlong)token, JS(env, call));
  endCall(env);
}

static void hostEvaluated(WPage *p, int id, NSString *json) {
  if (isDead(p)) return;
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, 8);
  (*env)->CallStaticVoidMethod(env, gHost, mEvaluated, p->handle, (jint)id, JS(env, json));
  endCall(env);
}

static void hostCookies(NSArray<NSString *> *flat) {
  if (!gHost) return;
  JNIEnv *env = cbEnv();
  if (!env) return;
  (*env)->PushLocalFrame(env, (jint)flat.count + 8);
  jclass sc = (*env)->FindClass(env, "java/lang/String");
  jobjectArray arr = (*env)->NewObjectArray(env, (jsize)flat.count, sc, NULL);
  for (NSUInteger i = 0; arr && i < flat.count; i++) (*env)->SetObjectArrayElement(env, arr, (jsize)i, JS(env, flat[i]));
  if (arr) (*env)->CallStaticVoidMethod(env, gHost, mCookies, arr);
  endCall(env);
}

// ---- Frames -----------------------------------------------------------------------------------------------------

static void snapshotTick(WPage *p);

// Interval of back-to-back snapshots after a boost, then every 250 ms for 5 s, then once a second.
static double intervalNow(WPage *p) {
  double now = nowMs();
  if (now < p->boostUntil) return 8;
  if (now < p->boostUntil + 5000) return 250;
  return 1000;
}

// Fires the page's timer in `delay` ms unless it is already due sooner.
static void armTimer(WPage *p, double delay) {
  if (p->dead || !p->active || !p->window || !p->wv) return;
  double due = nowMs() + delay;
  if (p->timer && p->timerDue <= due + 0.5 && p->timerDue > nowMs() - 1) return;
  if (!p->timer) {
    __weak WPage *wp = p;
    p->timer = CFRunLoopTimerCreateWithHandler(NULL, CFAbsoluteTimeGetCurrent() + 3600, 3600, 0, 0,
                                               ^(CFRunLoopTimerRef t) { WPage *q = wp; if (q) snapshotTick(q); });
    CFRunLoopAddTimer(CFRunLoopGetMain(), p->timer, kCFRunLoopCommonModes);
  }
  p->timerDue = due;
  CFRunLoopTimerSetNextFireDate(p->timer, CFAbsoluteTimeGetCurrent() + delay / 1000.0);
}

static void disarmTimer(WPage *p) {
  if (p->timer) {
    CFRunLoopTimerInvalidate(p->timer);
    CFRelease(p->timer);
    p->timer = NULL;
  }
  p->timerDue = 0;
}

static void boost(WPage *p) {
  p->boostUntil = nowMs() + 1000;
  if (p->inflight) return;
  double wait = p->lastStart + 8 - nowMs();
  armTimer(p, wait > 0 ? wait : 0);
}

static uint64_t hashRows(const uint8_t *base, size_t bpr, size_t rowBytes, size_t rows) {
  uint64_t h = 0x9E3779B97F4A7C15ull;
  size_t n = rowBytes / 8;
  for (size_t r = 0; r < rows; r++) {
    const uint64_t *q = (const uint64_t *)(base + r * bpr);
    for (size_t i = 0; i < n; i++) {
      h = (h ^ q[i]) * 0xFF51AFD7ED558CCDull;
      h = (h << 31) | (h >> 33);
    }
  }
  return h;
}

// Draws `cg` into bw x bh of B, G, R, A pixels. `offY`: device rows of `cg` above the frame's first row (a snapshot starts
// at a whole step of points, a slice may not). A snapshot covers its frame (snapshot()) and is drawn at its own size, so
// that no row or column is resampled where the density has a step (pointStep: without one, as at 1.33125, stripes may
// sit a pixel off), those past the frame falling outside the pixels. An image that does not cover it (one of the view's
// size before a resize) is stretched over all of the pixels, so that none is left empty.
static BOOL drawFrame(void *base, size_t bw, size_t bh, size_t bpr, CGImageRef cg, double offY) {
  static CGColorSpaceRef cs;
  static dispatch_once_t once;
  dispatch_once(&once, ^{ cs = CGColorSpaceCreateWithName(kCGColorSpaceSRGB); });
  CGContextRef ctx = CGBitmapContextCreate(base, bw, bh, 8, bpr, cs, kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);
  if (!ctx) return NO;
  CGContextSetBlendMode(ctx, kCGBlendModeCopy);
  CGContextSetInterpolationQuality(ctx, kCGInterpolationHigh);
  size_t iw = CGImageGetWidth(cg), ih = CGImageGetHeight(cg);
  if (iw >= bw && ih >= offY + bh) {
    CGContextDrawImage(ctx, CGRectMake(0, (double)bh - ih + offY, iw, ih), cg);  // CG's y runs upwards
  } else {
    CGContextDrawImage(ctx, CGRectMake(0, 0, bw, bh), cg);
  }
  CGContextRelease(ctx);
  return YES;
}

// The frame kept for readFrame: `cg` (retained here) or none.
static void keepFrame(WPage *p, CGImageRef cg, double offY) {
  pthread_mutex_lock(&p->lock);
  CGImageRef old = p->frameImage;
  p->frameImage = cg && !p->dead ? CGImageRetain(cg) : NULL;
  p->frameOffY = offY;
  if (p->frameImage) p->frameNumber++;
  pthread_mutex_unlock(&p->lock);
  CGImageRelease(old);
}

// On the page's copy queue: draws `cg` into a buffer of the window and queues it unless it equals the last one queued.
static BOOL copyFrame(WPage *p, CGImageRef cg, ANativeWindow *win, double offY) {
  apksim_buffer *buf = NULL;
  if (W.dequeue(win, &buf) < 0 || !buf) return NO;
  IOSurfaceRef s = (IOSurfaceRef)buf->iosurface;
  if (!s || buf->format != APKSIM_FORMAT_BGRA_8888) { W.cancel(win, buf); return NO; }
  IOSurfaceLock(s, 0, NULL);
  uint8_t *base = IOSurfaceGetBaseAddress(s);
  size_t bpr = IOSurfaceGetBytesPerRow(s);
  size_t bw = (size_t)buf->width, bh = (size_t)buf->height;
  if (!drawFrame(base, bw, bh, bpr, cg, offY)) { IOSurfaceUnlock(s, 0, NULL); W.cancel(win, buf); return NO; }
  uint64_t hash = hashRows(base, bpr, bw * 4, bh);
  IOSurfaceUnlock(s, 0, NULL);
  BOOL same = p->haveHash && hash == p->lastHash && p->lastBW == buf->width && p->lastBH == buf->height;
  if (same) { W.cancel(win, buf); return NO; }
  p->lastHash = hash;
  p->haveHash = YES;
  p->lastBW = buf->width;
  p->lastBH = buf->height;
  keepFrame(p, cg, offY);  // before the queue: the view's redraw that a queued frame asks for reads this one
  return W.queue(win, buf, APKSIM_TIMESTAMP_AUTO) >= 0;
}

// The smallest number of points that is a whole number of device px at this density (8 at 2.625, 2 at 3.5); 1 when
// there is none up to 32. WebKit makes a snapshot's image a whole number of px and scales the content into it.
static CGFloat pointStep(CGFloat d) {
  for (int k = 1; k <= 32; k++)
    if (fabs(k * d - round(k * d)) < 1e-4) return k;
  return 1;
}

static void snapshot(WPage *p) {
  if (p->inflight || p->dead || !p->active || !p->window || !p->wv) return;
  NSSize size = p->wv.frame.size;
  if (size.width < 1 || size.height < 1) return;
  // The whole view, or only the slice on screen. The rect and the width asked for reach over what the frame needs (past
  // the view's edge if need be), in steps that are whole in points and in device px: WebKit truncates them to whole
  // points and scales the content into whole px, and either would leave rows of the frame empty or resampled. The width
  // in points is the rect's own, so that the image is in device px. drawFrame crops what is over.
  CGFloat d = p->density > 0 ? p->density : 1, step = pointStep(d);
  CGFloat t = 0, b = size.height;
  if (p->visSet) {
    t = MIN(MAX(p->visTop / d, 0), size.height);
    b = MIN((p->visTop + p->visH) / d, size.height);
    if (b <= t) { p->lastStart = nowMs(); return; }  // nothing is visible
  }
  CGFloat top = floor(t / step) * step, height = ceil((b - top) / step - 1e-6) * step;
  CGFloat width = ceil(size.width / step - 1e-6) * step;
  double offY = p->visSet ? MAX(floor(p->visTop - top * d + 1e-4), 0) : 0;
  WKSnapshotConfiguration *conf = [WKSnapshotConfiguration new];
  conf.rect = CGRectMake(0, top, width, height);
  conf.snapshotWidth = @(width);
  p->inflight = YES;
  p->lastStart = nowMs();
  unsigned gen = ++p->snapGen;
  [p->wv takeSnapshotWithConfiguration:conf
                     completionHandler:^(NSImage *img, NSError *err) {
    if (gen != p->snapGen) return;  // the watchdog gave up on this one
    CGImageRef cg = img ? [img CGImageForProposedRect:NULL context:nil hints:nil] : NULL;
    ANativeWindow *win = p->window;
    if (!cg || !win || p->dead) {
      p->inflight = NO;
      armTimer(p, 0);
      return;
    }
    W.acquire(win);
    CGImageRetain(cg);
    dispatch_async(p->copyQueue, ^{
      BOOL queued = copyFrame(p, cg, win, offY);
      CGImageRelease(cg);
      W.release(win);
      onMain(^{
        if (gen != p->snapGen) return;
        p->inflight = NO;
        if (queued) {
          pthread_mutex_lock(&p->lock);
          p->frames++;
          BOOL every = p->everyFrame;
          pthread_mutex_unlock(&p->lock);
          if (p->firstFramePending || every) {
            p->firstFramePending = NO;
            hostEvent(p, 11, nil, nil, 0, 0);
          }
        }
        armTimer(p, 0);
      });
    });
  }];
}

static void snapshotTick(WPage *p) {
  p->timerDue = 0;
  if (p->dead || !p->active || !p->window || !p->wv) return;
  CFRunLoopTimerSetNextFireDate(p->timer, CFAbsoluteTimeGetCurrent() + 3600);
  double now = nowMs();
  if (p->inflight) {
    if (now - p->lastStart > 3000) { p->inflight = NO; p->snapGen++; }
    else { armTimer(p, 100); return; }
  }
  double interval = intervalNow(p);
  double elapsed = now - p->lastStart;
  if (elapsed >= interval - 0.5) snapshot(p);
  else armTimer(p, interval - elapsed);
}

// ---- Scripts ----------------------------------------------------------------------------------------------------

#define SRC(...) @ #__VA_ARGS__

// Native's own, in an isolated world: focus of editable elements, content size and scroll position (throttled), and
// signs that the page is changing (DOM mutations, animations, transitions, media) so snapshots speed up.
static NSString *nativeScript(void) {
  return SRC(
    (function () {
      var h = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.apksimNative;
      if (!h) return;
      function post(o) { try { h.postMessage(o); } catch (e) {} }
      var isTop = false;
      try { isTop = window.top === window; } catch (e) {}
      var focused = 0, frame = Math.random().toString(36).slice(2), watched = new WeakSet();
      // Fields that have been password fields: shown as text ("show password") they still hold one.
      var secret = new WeakSet();
      function mutated(records) {
        for (var i = 0; i < records.length; i++) {
          var r = records[i];
          if (r.attributeName === 'type' && String(r.oldValue).toLowerCase() === 'password') secret.add(r.target);
        }
        focusCheck();
      }
      function isEditable(el) {
        if (!el || el.nodeType !== 1) return false;
        var t = el.tagName;
        if (t === 'TEXTAREA') return !el.readOnly && !el.disabled;
        if (t === 'INPUT') {
          var ty = (el.type || 'text').toLowerCase();
          return !el.readOnly && !el.disabled && ['button', 'checkbox', 'radio', 'submit', 'reset', 'image', 'file', 'range', 'color', 'hidden'].indexOf(ty) < 0;
        }
        return !!el.isContentEditable;
      }
      function focusCheck() {
        var a = document.activeElement;
        while (a && a.shadowRoot && a.shadowRoot.activeElement) {
          if (!watched.has(a.shadowRoot)) {  // a type change in there is not the document's mutation
            watched.add(a.shadowRoot);
            new MutationObserver(mutated).observe(a.shadowRoot,
              {subtree: true, childList: true, attributes: true, attributeOldValue: true});
          }
          a = a.shadowRoot.activeElement;
        }
        if (a && (a.tagName === 'IFRAME' || a.tagName === 'FRAME')) {
          // The frame reports its own field. This document's has lost the focus, and is reported again when it is back.
          if (focused) { focused = 0; post({k: 'focus', v: 0, f: frame, away: 1}); }
          return;
        }
        if (a && a.tagName === 'INPUT' && a.type === 'password') secret.add(a);
        var v = !isEditable(a) ? 0 : secret.has(a) ? 2 : 1;
        if (v !== focused) { focused = v; post({k: 'focus', v: v, f: frame}); }
      }
      var lastM = "", mTimer = 0, mLast = 0;
      function metrics() {
        mTimer = 0; mLast = Date.now();
        if (!isTop) return;
        var de = document.documentElement, b = document.body;
        var w = Math.max(de ? de.scrollWidth : 0, b ? b.scrollWidth : 0);
        var hh = Math.max(de ? de.scrollHeight : 0, b ? b.scrollHeight : 0);
        var x = Math.round(window.pageXOffset || 0), y = Math.round(window.pageYOffset || 0);
        var s = w + ',' + hh + ',' + x + ',' + y;
        if (s !== lastM) { lastM = s; post({k: 'm', w: w, h: hh, x: x, y: y}); }
      }
      function sched() {
        if (mTimer) return;
        var d = 100 - (Date.now() - mLast);
        mTimer = setTimeout(metrics, d > 0 ? d : 0);
      }
      var dTimer = 0, dLast = 0;
      function dom() {
        var now = Date.now();
        if (now - dLast >= 50) { dLast = now; post({k: 'dom'}); }
        else if (!dTimer) {
          dTimer = setTimeout(function () { dTimer = 0; dLast = Date.now(); post({k: 'dom'}); }, 50 - (now - dLast));
        }
      }
      var live = 0, liveTimer = 0;
      function liveChange(d) {
        live = Math.max(0, live + d);
        if (live > 0 && !liveTimer) liveTimer = setInterval(function () { if (live <= 0) { clearInterval(liveTimer); liveTimer = 0; } else dom(); }, 100);
        dom();
      }
      try {
        new MutationObserver(function (records) { mutated(records); dom(); sched(); }).observe(document,
          {subtree: true, childList: true, attributes: true, attributeOldValue: true, characterData: true});
      } catch (e) {}
      var w = window;
      document.addEventListener("apksim-console", function (e) {
        try { var o = JSON.parse(e.detail); o.k = "console"; post(o); } catch (x) {}
      }, true);
      w.addEventListener('focusin', function () { setTimeout(focusCheck, 0); }, true);
      w.addEventListener('focusout', function () { setTimeout(focusCheck, 0); }, true);
      // A page gone back to comes as it was, its field focused, with no focus event.
      w.addEventListener('pageshow', function () { setTimeout(focusCheck, 0); }, true);
      w.addEventListener('pagehide', function () {  // a frame that goes takes its field with it
        if (focused) { focused = 0; post({k: 'focus', v: 0, f: frame, away: 1}); }
      }, true);
      w.addEventListener('scroll', function () { dom(); sched(); }, true);
      w.addEventListener('resize', function () { dom(); sched(); }, true);
      w.addEventListener('load', function () { sched(); focusCheck(); dom(); }, true);
      w.addEventListener('DOMContentLoaded', function () { sched(); focusCheck(); dom(); }, true);
      w.addEventListener('input', dom, true);
      w.addEventListener('change', dom, true);
      w.addEventListener('animationstart', function () { liveChange(1); }, true);
      w.addEventListener('animationend', function () { liveChange(-1); }, true);
      w.addEventListener('animationcancel', function () { liveChange(-1); }, true);
      w.addEventListener('transitionrun', function () { liveChange(1); }, true);
      w.addEventListener('transitionend', function () { liveChange(-1); }, true);
      w.addEventListener('transitioncancel', function () { liveChange(-1); }, true);
      w.addEventListener('playing', function () { liveChange(1); }, true);
      w.addEventListener('pause', function () { liveChange(-1); }, true);
      w.addEventListener('ended', function () { liveChange(-1); }, true);
      sched();
    })();
  );
}

// In the page's own world: console.* reaches WebChromeClient.onConsoleMessage. It registers no message handler there
// (WebKit would then show the page a window.webkit, which an Android device's does not have): it fires an event on the
// document that the isolated world's script above forwards.
static NSString *consoleScript(void) {
  return SRC(
    (function () {
      var doc = document, CE = window.CustomEvent;
      var fire = doc.dispatchEvent.bind(doc);
      function send(o) { fire(new CE("apksim-console", {detail: JSON.stringify(o)})); }
      function str(v) {
        if (typeof v === 'string') return v;
        if (v instanceof Error) return v.stack ? String(v.stack) : String(v);
        try { if (v && typeof v === 'object') return JSON.stringify(v); } catch (e) {}
        try { return String(v); } catch (e) { return '[object]'; }
      }
      function where() {
        try {
          var s = (new Error()).stack.split('\n');
          var m = /^(?:.*@)?(.*?):([0-9]+):[0-9]+$/.exec(s[2] || "");
          if (m) return {s: m[1], n: parseInt(m[2], 10)};
        } catch (e) {}
        return {s: location.href, n: 0};
      }
      ['log', 'debug', 'info', 'warn', 'error'].forEach(function (name, level) {
        var orig = console[name];
        if (typeof orig !== 'function') return;
        console[name] = function () {
          try {
            var a = [];
            for (var i = 0; i < arguments.length; i++) a.push(str(arguments[i]));
            var l = where();
            send({l: level, m: a.join(' '), s: l.s, n: l.n});
          } catch (e) {}
          return orig.apply(this, arguments);
        };
      });
      window.addEventListener('error', function (e) {
        try { send({l: 4, m: 'Uncaught ' + (e.message || ""), s: e.filename || location.href, n: e.lineno | 0}); } catch (x) {}
      });
    })();
  );
}

// Adds the scripts again after removeAllUserScripts (native's own first, then Java's interfaces).
static void installScripts(WPage *p) {
  [p->ucc removeAllUserScripts];
  [p->ucc addUserScript:[[WKUserScript alloc] initWithSource:nativeScript() injectionTime:WKUserScriptInjectionTimeAtDocumentStart
                                            forMainFrameOnly:NO inContentWorld:p->world]];
  [p->ucc addUserScript:[[WKUserScript alloc] initWithSource:consoleScript() injectionTime:WKUserScriptInjectionTimeAtDocumentStart
                                            forMainFrameOnly:NO inContentWorld:WKContentWorld.pageWorld]];
  if (p->interfaces.length)
    [p->ucc addUserScript:[[WKUserScript alloc] initWithSource:p->interfaces injectionTime:WKUserScriptInjectionTimeAtDocumentStart
                                              forMainFrameOnly:NO]];
}

// ---- JSON of evaluateJavaScript's results -----------------------------------------------------------------------

static void jsonString(NSMutableString *out, NSString *s) {
  [out appendString:@"\""];
  NSUInteger n = s.length;
  for (NSUInteger i = 0; i < n; i++) {
    unichar c = [s characterAtIndex:i];
    switch (c) {
      case '"': [out appendString:@"\\\""]; break;
      case '\\': [out appendString:@"\\\\"]; break;
      case '\n': [out appendString:@"\\n"]; break;
      case '\r': [out appendString:@"\\r"]; break;
      case '\t': [out appendString:@"\\t"]; break;
      case '\b': [out appendString:@"\\b"]; break;
      case '\f': [out appendString:@"\\f"]; break;
      default:
        if (c < 0x20) [out appendFormat:@"\\u%04x", c];
        else [out appendFormat:@"%C", c];
    }
  }
  [out appendString:@"\""];
}

static void jsonValue(NSMutableString *out, id v, int depth) {
  if (!v || v == [NSNull null] || depth > 64) {
    [out appendString:@"null"];
  } else if ([v isKindOfClass:[NSString class]]) {
    jsonString(out, v);
  } else if ([v isKindOfClass:[NSNumber class]]) {
    NSNumber *n = v;
    if (CFGetTypeID((__bridge CFTypeRef)n) == CFBooleanGetTypeID()) {
      [out appendString:n.boolValue ? @"true" : @"false"];
    } else if (CFNumberIsFloatType((__bridge CFNumberRef)n)) {
      double d = n.doubleValue;
      if (!isfinite(d)) { [out appendString:@"null"]; return; }
      if (d == 0) { [out appendString:@"0"]; return; }
      char b[40];
      for (int prec = 15; prec <= 17; prec++) {  // the shortest text that reads back as d
        snprintf(b, sizeof b, "%.*g", prec, d);
        if (strtod(b, NULL) == d) break;
      }
      [out appendFormat:@"%s", b];
    } else if (strcmp(n.objCType, "Q") == 0) {
      [out appendFormat:@"%llu", n.unsignedLongLongValue];
    } else {
      [out appendFormat:@"%lld", n.longLongValue];
    }
  } else if ([v isKindOfClass:[NSArray class]]) {
    [out appendString:@"["];
    BOOL first = YES;
    for (id e in (NSArray *)v) {
      if (!first) [out appendString:@","];
      first = NO;
      jsonValue(out, e, depth + 1);
    }
    [out appendString:@"]"];
  } else if ([v isKindOfClass:[NSDictionary class]]) {
    [out appendString:@"{"];
    BOOL first = YES;
    NSDictionary *d = v;
    for (id k in [d.allKeys sortedArrayUsingComparator:^NSComparisonResult(id a, id b) {
           return [[a description] compare:[b description]];
         }]) {
      if (!first) [out appendString:@","];
      first = NO;
      jsonString(out, [k description]);
      [out appendString:@":"];
      jsonValue(out, d[k], depth + 1);
    }
    [out appendString:@"}"];
  } else {
    jsonString(out, [v description]);  // dates, URLs: whatever text WebKit gave
  }
}

static NSString *jsonOf(id v) {
  NSMutableString *s = [NSMutableString new];
  jsonValue(s, v, 0);
  return s;
}

// ---- Cookies ----------------------------------------------------------------------------------------------------

static NSString *httpDate(NSDate *d) {
  static NSDateFormatter *f;
  if (!f) {
    f = [NSDateFormatter new];
    f.locale = [NSLocale localeWithLocaleIdentifier:@"en_US_POSIX"];
    f.timeZone = [NSTimeZone timeZoneForSecondsFromGMT:0];
    f.dateFormat = @"EEE, dd MMM yyyy HH:mm:ss 'GMT'";
  }
  return [f stringFromDate:d];
}

static void reportCookies(WKHTTPCookieStore *store, dispatch_block_t then) {
  [store getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
    NSMutableArray *flat = [NSMutableArray new];
    for (NSHTTPCookie *c in cookies) {
      NSString *dom = c.domain ?: @"";
      BOOL domainCookie = [dom hasPrefix:@"."];
      NSString *host = domainCookie ? [dom substringFromIndex:1] : dom;
      NSString *path = c.path.length ? c.path : @"/";
      NSMutableString *hdr = [NSMutableString stringWithFormat:@"%@=%@; Path=%@", c.name, c.value, path];
      if (domainCookie) [hdr appendFormat:@"; Domain=%@", host];
      if (!c.isSessionOnly && c.expiresDate) [hdr appendFormat:@"; Expires=%@", httpDate(c.expiresDate)];
      if (c.isSecure) [hdr appendString:@"; Secure"];
      if (c.isHTTPOnly) [hdr appendString:@"; HttpOnly"];
      [flat addObject:[NSString stringWithFormat:@"%@://%@%@", c.isSecure ? @"https" : @"http", host, path]];
      [flat addObject:hdr];
    }
    hostCookies(flat);
    if (then) then();
  }];
}

@implementation WCookieObserver
- (void)cookiesDidChangeInCookieStore:(WKHTTPCookieStore *)store {
  reportCookies(store, nil);
}
@end

// The data store every page shares: non-persistent, so nothing of the app's pages is written under the Mac user's
// Library and nothing outlives the process. Main thread only.
static WKWebsiteDataStore *dataStore(void) {
  if (!gStore) {
    // A non-persistent store made from WebKit's private configuration, so that server preconnect can be turned off: it
    // lets WebKit open DNS, TCP and TLS to a host before the policy decision and before content rules, which offline
    // must not allow. Falls back to the public non-persistent store if the private classes are not there.
    Class cc = NSClassFromString(@"_WKWebsiteDataStoreConfiguration");
    SEL initNP = NSSelectorFromString(@"initNonPersistentConfiguration");
    SEL setPre = NSSelectorFromString(@"setAllowsServerPreconnect:");
    SEL mk = NSSelectorFromString(@"_storeWithConfiguration:");
    if (cc && [cc instancesRespondToSelector:initNP] && [cc instancesRespondToSelector:setPre] && [WKWebsiteDataStore respondsToSelector:mk]) {
      id conf = ((id (*)(id, SEL))objc_msgSend)([cc alloc], initNP);
      ((void (*)(id, SEL, BOOL))objc_msgSend)(conf, setPre, NO);
      gStore = ((id (*)(id, SEL, id))objc_msgSend)([WKWebsiteDataStore class], mk, conf);
    }
    if (!gStore) gStore = [WKWebsiteDataStore nonPersistentDataStore];
    gCookieObs = [WCookieObserver new];
    [gStore.httpCookieStore addObserver:gCookieObs];
  }
  return gStore;
}

// ---- Offline ----------------------------------------------------------------------------------------------------

static void applyOffline(void) {
  for (WPage *p in pagesCopy()) {
    if (!p->ucc) continue;
    if (gOffline && gRules && !p->rulesOn) { [p->ucc addContentRuleList:gRules]; p->rulesOn = YES; }
    else if (!gOffline && p->rulesOn) { if (gRules) [p->ucc removeContentRuleList:gRules]; p->rulesOn = NO; }
  }
}

// Loads wait while the rule list that makes the page offline is compiling, and while cookie operations are in flight:
// a load that goes out first would reach the network, or miss the cookies the app just set. Main thread only.
static BOOL gStoreSilent;  // an operation was given up and none has answered since: loads do not wait for the store
static BOOL gateOpen(void) { return (gCookieOps == 0 || gStoreSilent) && !(gOffline && !gRules && gRulesCompiling); }

static void drainGate(void) {
  while (gPendingLoads.count && gateOpen()) {
    dispatch_block_t b = gPendingLoads.firstObject;
    [gPendingLoads removeObjectAtIndex:0];
    b();
  }
}

static void gated(dispatch_block_t load) {
  if (!gPendingLoads) gPendingLoads = [NSMutableArray new];
  if (gPendingLoads.count == 0 && gateOpen()) { load(); return; }
  [gPendingLoads addObject:[load copy]];
}

// Cookie operations run one after another, each starting in the completion of the one before.
static NSMutableArray<void (^)(dispatch_block_t)> *gCookieQueue;
static BOOL gCookieRunning;

// How long an operation may take before the ones after it go on without it: the store has been seen not to answer at
// all, and then every load of the process waited for good. After one that was given up the loads go at once, until the
// store answers again. A page's onPageFinished waits no longer than this either.
static const int64_t kCookieSeconds = 10;
static NSUInteger gCookieSerial, gCookieCurrent;  // of the operations; current: the one running, not given up

// For scripts/webview-check.py, answers lost as ones the store never gives: 1 the first operation's
// (APKSIM_TEST_DROP_COOKIE_ANSWER=1), 2 every one, a page's onPageFinished too (=all).
static int answersLost(void) {
  const char *lost = getenv("APKSIM_TEST_DROP_COOKIE_ANSWER");
  return !lost ? 0 : strcmp(lost, "all") == 0 ? 2 : 1;
}

static void runNextCookieOp(void) {
  if (gCookieRunning) return;
  if (!gCookieQueue.count) { drainGate(); return; }
  void (^op)(dispatch_block_t) = gCookieQueue.firstObject;
  [gCookieQueue removeObjectAtIndex:0];
  gCookieRunning = YES;
  __block BOOL finished = NO;
  gCookieCurrent = ++gCookieSerial;
  dispatch_block_t next = ^{
    finished = YES;
    gCookieCurrent = 0;
    gCookieRunning = NO;
    gCookieOps--;
    runNextCookieOp();
  };
  dispatch_block_t done = ^{
    gStoreSilent = NO;
    if (!finished) next();
  };
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, kCookieSeconds * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    if (finished) return;
    fprintf(stderr, "[apksim] WebView: the cookie store did not answer in %lld s; loads go on\n", (long long) kCookieSeconds);
    gStoreSilent = YES;
    next();
    drainGate();
  });
  static BOOL dropped;
  if (answersLost() == 2 || (answersLost() == 1 && !dropped)) {
    dropped = YES;
    op(^{});
    return;
  }
  op(done);
}

static void cookieOp(void (^op)(dispatch_block_t done)) {
  if (!gCookieQueue) gCookieQueue = [NSMutableArray new];
  gCookieOps++;
  [gCookieQueue addObject:[op copy]];
  runNextCookieOp();
}

// Calls `done` once `n` completions of a store operation have come.
static dispatch_block_t countdown(NSUInteger n, dispatch_block_t done) {
  __block NSUInteger left = n;
  return ^{ if (--left == 0) done(); };
}

// Offline also takes away what reaches the network around the content rule list: WebRTC (a peer connection asks a STUN
// server, which the list does not see) and DNS prefetching. SPI, so only when WebKit answers it. A document loaded
// before the change keeps what it had.
static void applyNetPrefs(WPage *p) {
  if (!p->netPrefs) return;
  BOOL on = !gOffline;
  SEL pc = NSSelectorFromString(@"_setPeerConnectionEnabled:");
  if ([p->netPrefs respondsToSelector:pc]) ((void (*)(id, SEL, BOOL))objc_msgSend)(p->netPrefs, pc, on ? p->pcDefault : NO);
  SEL dns = NSSelectorFromString(@"_setDNSPrefetchingEnabled:");
  if ([p->netPrefs respondsToSelector:dns]) ((void (*)(id, SEL, BOOL))objc_msgSend)(p->netPrefs, dns, on ? p->dnsPrefetchDefault : NO);
}

static void compileOfflineRules(void) {
  if (gRules || gRulesCompiling) return;
  gRulesCompiling = YES;
  // Two rules, since content rule lists take no alternation in a pattern.
  NSString *json = @"[{\"trigger\":{\"url-filter\":\"^https?://\"},\"action\":{\"type\":\"block\"}},"
                   @"{\"trigger\":{\"url-filter\":\"^wss?://\"},\"action\":{\"type\":\"block\"}}]";
  // WebKit writes the compiled list with this process's own file access, which the launcher's sandbox limits to the
  // instance's temporary folder; the default store's folder under the user's Library is not writable there.
  WKContentRuleListStore *store = nil;
  if (gTmpDir.length) {
    NSString *dir = [gTmpDir stringByAppendingPathComponent:@"apksim-webview-rules"];
    [[NSFileManager defaultManager] createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
    store = [WKContentRuleListStore storeWithURL:[NSURL fileURLWithPath:dir]];
  }
  if (!store) store = [WKContentRuleListStore defaultStore];
  [store compileContentRuleListForIdentifier:@"apksim-offline" encodedContentRuleList:json
                           completionHandler:^(WKContentRuleList *list, NSError *err) {
    gRulesCompiling = NO;
    if (err) NSLog(@"webview: offline rule list: %@", err);
    gRules = list;
    applyOffline();
    drainGate();
  }];
}

// ---- Page -------------------------------------------------------------------------------------------------------

static void flingStop(WPage *p) {
  if (p->flingTimer) {
    CFRunLoopTimerInvalidate(p->flingTimer);
    CFRelease(p->flingTimer);
    p->flingTimer = NULL;
  }
}

// The back-forward list for Java: {"index": i, "items": [{"url", "original", "title"}, ...]}, the current item at `index`.
static NSString *historyJSON(WKWebView *wv) {
  WKBackForwardList *l = wv.backForwardList;
  NSMutableArray *items = [NSMutableArray new];
  void (^add)(WKBackForwardListItem *) = ^(WKBackForwardListItem *it) {
    [items addObject:@{@"url" : it.URL.absoluteString ?: @"", @"original" : it.initialURL.absoluteString ?: @"", @"title" : it.title ?: @""}];
  };
  for (WKBackForwardListItem *it in l.backList) add(it);
  NSInteger index = (NSInteger)items.count;
  if (l.currentItem) add(l.currentItem);
  else index = -1;
  for (WKBackForwardListItem *it in l.forwardList) add(it);
  NSData *d = [NSJSONSerialization dataWithJSONObject:@{@"index" : @(index), @"items" : items} options:0 error:nil];
  return d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : @"{\"index\":-1,\"items\":[]}";
}

static void reportHistory(WPage *p) {
  if (p->historyPending) return;
  p->historyPending = YES;
  onMain(^{
    p->historyPending = NO;
    if (p->dead || !p->wv) return;
    NSString *url = p->wv.URL.absoluteString ?: @"";
    int back = p->wv.canGoBack, fwd = p->wv.canGoForward;
    pthread_mutex_lock(&p->lock);
    p->urlStr = url;
    pthread_mutex_unlock(&p->lock);
    NSString *text = historyJSON(p->wv);
    if ([url isEqualToString:p->lastHistUrl ?: @""] && back == p->lastHistBack && fwd == p->lastHistFwd && p->lastHistUrl &&
        [text isEqualToString:p->lastHistText])
      return;
    p->lastHistUrl = url;
    p->lastHistBack = back;
    p->lastHistFwd = fwd;
    p->lastHistText = text;
    hostEvent(p, 7, url, text, back, fwd);
  });
}

static void event(WPage *p, int kind, NSString *url, NSString *text, int a, int b) {
  hostEvent(p, kind, url, text, a, b);
  boost(p);
}

static NSString *curURL(WPage *p) { return p->pendingURL ?: p->wv.URL.absoluteString; }

// WebKit sets `title` while it parses but tells its observers later, often after didFinishNavigation; a device's
// onReceivedTitle comes before onPageFinished, so the end of a load reports a title not yet reported first.
static void reportTitle(WPage *p) {
  NSString *t = p->wv.title ?: @"";
  if ([t isEqualToString:p->lastTitle ?: @""] && p->lastTitle) return;
  p->lastTitle = t;
  event(p, 5, nil, t, 0, 0);
  reportHistory(p);
}

// onPageFinished, once Java has the cookies the load set: a device's CookieManager answers them there, and the store's
// observer may tell of them later (Google's sign-in reads its token cookie in onPageFinished).
static void finished(WPage *p, NSString *url) {
  __block BOOL told = NO;
  dispatch_block_t tell = ^{
    if (told) return;
    told = YES;
    if (p->dead) return;
    event(p, 3, url, nil, 0, 0);
    reportHistory(p);
  };
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, kCookieSeconds * NSEC_PER_SEC), dispatch_get_main_queue(), tell);
  if (answersLost() == 2) return;
  reportCookies(p->wv.configuration.websiteDataStore.httpCookieStore, tell);
}

static BOOL consumeAppNav(WPage *p) {
  if (p->appNavCount > 0 && nowMs() - p->appNavAt >= 5000) p->appNavCount = 0;  // stale: that load never came
  if (p->appNavCount <= 0) return NO;
  p->appNavCount--;
  return YES;
}

@implementation WPage

- (void)observeValueForKeyPath:(NSString *)path ofObject:(id)o change:(NSDictionary *)c context:(void *)ctx {
  if (dead || !wv) return;
  if ([path isEqualToString:@"title"]) {
    reportTitle(self);
  } else if ([path isEqualToString:@"estimatedProgress"]) {
    if (wv.title.length) reportTitle(self);
    event(self, 6, nil, nil, (int)lround(wv.estimatedProgress * 100), 0);
  } else {
    reportHistory(self);
    boost(self);
  }
}

// -- WKNavigationDelegate

- (void)webView:(WKWebView *)view decidePolicyForNavigationAction:(WKNavigationAction *)a preferences:(WKWebpagePreferences *)prefs
    decisionHandler:(void (^)(WKNavigationActionPolicy, WKWebpagePreferences *))handler {
  prefs.allowsContentJavaScript = jsEnabled;
  BOOL main = a.targetFrame == nil || a.targetFrame.isMainFrame;
  if (!main || dead || !hostUp()) { handler(WKNavigationActionPolicyAllow, prefs); return; }
  NSString *url = a.request.URL.absoluteString;
  pendingURL = url;
  boost(self);
  NSString *scheme = a.request.URL.scheme.lowercaseString;
  if (gOffline && !gRules && ([scheme hasPrefix:@"http"] || [scheme hasPrefix:@"ws"])) {
    // The rule list that blocks the network is not in place (still compiling, or it failed): refuse here.
    consumeAppNav(self);
    popupGesture = NO;
    handler(WKNavigationActionPolicyCancel, prefs);
    event(self, 4, url, @"The Internet connection appears to be offline.", NSURLErrorNotConnectedToInternet, 1);
    return;
  }
  WKNavigationType t = a.navigationType;
  // Android calls shouldOverrideUrlLoading for neither a POST nor a move in the history (nor a reload).
  if (t == WKNavigationTypeBackForward || t == WKNavigationTypeReload ||
      (a.request.HTTPMethod.length && ![a.request.HTTPMethod isEqualToString:@"GET"])) {
    consumeAppNav(self);
    popupGesture = NO;
    handler(WKNavigationActionPolicyAllow, prefs);
    return;
  }
  BOOL gesture = t == WKNavigationTypeLinkActivated || t == WKNavigationTypeFormSubmitted || t == WKNavigationTypeFormResubmitted;
  if (popupGesture) {
    popupGesture = NO;
    gesture = YES;
    // A target=_blank link was asked about before its window was made; its load in this view is not asked again.
    BOOL asked = [askedPopupURL isEqualToString:url] && nowMs() - askedPopupAt < 5000;
    askedPopupURL = nil;
    if (asked || [url isEqualToString:@"about:blank"]) { handler(WKNavigationActionPolicyAllow, prefs); return; }
  } else if (consumeAppNav(self)) {
    handler(WKNavigationActionPolicyAllow, prefs);
    return;
  } else if (a.targetFrame == nil) {
    askedPopupURL = url;
    askedPopupAt = nowMs();
  }
  WToken *tok = newToken(self, TK_NAV, handler, prefs);
  hostNavigation(self, tok->token, url, YES, gesture, a.request.HTTPMethod ?: @"GET");
}

- (void)webView:(WKWebView *)view decidePolicyForNavigationResponse:(WKNavigationResponse *)r
    decisionHandler:(void (^)(WKNavigationResponsePolicy))handler {
  NSURLResponse *resp = r.response;
  NSString *disp = nil;
  if ([resp isKindOfClass:[NSHTTPURLResponse class]]) disp = [(NSHTTPURLResponse *)resp valueForHTTPHeaderField:@"Content-Disposition"];
  BOOL attachment = disp && [disp.lowercaseString hasPrefix:@"attachment"];
  if (r.isForMainFrame && (!r.canShowMIMEType || attachment)) {
    handler(WKNavigationResponsePolicyCancel);
    downloadCancelled = YES;
    hostDownload(self, resp.URL.absoluteString, view.customUserAgent ?: @"", disp, resp.MIMEType, resp.expectedContentLength);
    return;
  }
  handler(WKNavigationResponsePolicyAllow);
}

- (void)webView:(WKWebView *)view didStartProvisionalNavigation:(WKNavigation *)n {
  stopRequested = downloadCancelled = NO;
  event(self, 1, curURL(self) ?: @"", nil, loadNumber, 0);
}

- (void)webView:(WKWebView *)view didCommitNavigation:(WKNavigation *)n {
  lastTitle = nil;  // a new document reports its title again, the same one included
  [passwordFrames removeAllObjects];  // and its frames their fields
  event(self, 2, view.URL.absoluteString ?: @"", nil, loadNumber, 0);
  reportHistory(self);
}

- (void)webView:(WKWebView *)view didFinishNavigation:(WKNavigation *)n {
  appNavCount = 0;
  pendingURL = nil;
  NSString *url = view.URL.absoluteString ?: @"";
  if (view.title.length) {
    reportTitle(self);
    finished(self, url);
    return;
  }
  // The view's `title` often lags the end of the load: ask the document, so that onReceivedTitle comes before
  // onPageFinished (an app that reads getTitle() there gets the page's).
  WPage *page = self;
  [view evaluateJavaScript:@"document.title" inFrame:nil inContentWorld:world completionHandler:^(id r, NSError *err) {
    if (page->dead) return;
    if ([r isKindOfClass:[NSString class]] && [(NSString *)r length] && ![(NSString *)r isEqualToString:page->lastTitle ?: @""]) {
      page->lastTitle = r;
      event(page, 5, nil, r, 0, 0);
    }
    finished(page, url);
  }];
}

// WebKit's private delegate call for a move within the document. Chromium's WebView calls onPageFinished for a fragment
// one (type 0, anchor navigation), not for history.pushState and the like (AwWebContentsObserver); Google's sign-in ends
// by moving to "#close".
- (void)_webView:(WKWebView *)view navigation:(WKNavigation *)n didSameDocumentNavigation:(NSInteger)type {
  if (type == 0 && !dead) finished(self, view.URL.absoluteString ?: @"");
}

- (void)failed:(NSError *)e {
  NSString *url = [e.userInfo[NSURLErrorFailingURLErrorKey] absoluteString] ?: curURL(self) ?: @"";
  pendingURL = nil;
  BOOL cancelled = [e.domain isEqualToString:NSURLErrorDomain] && e.code == NSURLErrorCancelled;
  BOOL interrupted = [e.domain isEqualToString:@"WebKitErrorDomain"] && e.code == 102;  // cancelled by a policy decision
  if (!cancelled && !interrupted) appNavCount = 0;  // a cancelled load is mostly one a newer load replaced
  if (cancelled || interrupted) {
    // stopLoading or a download took the load: the page is done, and stays what it was
    if (stopRequested || downloadCancelled) { stopRequested = downloadCancelled = NO; event(self, 3, wv.URL.absoluteString ?: url, nil, 0, 0); }
  } else if (gOffline) {
    event(self, 4, url, @"The Internet connection appears to be offline.", NSURLErrorNotConnectedToInternet, 1);
  } else {
    event(self, 4, url, e.localizedDescription ?: @"", (int)e.code, 1);
  }
  reportHistory(self);
}

- (void)webView:(WKWebView *)view didFailNavigation:(WKNavigation *)n withError:(NSError *)e { [self failed:e]; }
- (void)webView:(WKWebView *)view didFailProvisionalNavigation:(WKNavigation *)n withError:(NSError *)e { [self failed:e]; }

- (void)webViewWebContentProcessDidTerminate:(WKWebView *)view {
  hostEvent(self, 12, nil, nil, 1, 0);
}

// -- WKUIDelegate

// window.open and target=_blank load in the same view, as setSupportMultipleWindows(false) does.
- (WKWebView *)webView:(WKWebView *)view createWebViewWithConfiguration:(WKWebViewConfiguration *)cfg
   forNavigationAction:(WKNavigationAction *)a windowFeatures:(WKWindowFeatures *)f {
  NSURL *u = a.request.URL;
  if (u && !dead) {
    // Not a load the app asked for: the decision that follows goes to Java (unless a new-window decision already did).
    popupGesture = YES;
    [view loadRequest:a.request];
  }
  return nil;
}

- (NSString *)frameURL:(WKFrameInfo *)f { return f.request.URL.absoluteString ?: wv.URL.absoluteString ?: @""; }

- (void)webView:(WKWebView *)view runJavaScriptAlertPanelWithMessage:(NSString *)m initiatedByFrame:(WKFrameInfo *)f
    completionHandler:(void (^)(void))handler {
  if (dead || !hostUp()) { handler(); return; }
  WToken *t = newToken(self, TK_ALERT, handler, nil);
  hostDialog(self, t->token, 1, m, nil, [self frameURL:f]);
  boost(self);
}

- (void)webView:(WKWebView *)view runJavaScriptConfirmPanelWithMessage:(NSString *)m initiatedByFrame:(WKFrameInfo *)f
    completionHandler:(void (^)(BOOL))handler {
  if (dead || !hostUp()) { handler(NO); return; }
  WToken *t = newToken(self, TK_CONFIRM, handler, nil);
  hostDialog(self, t->token, 2, m, nil, [self frameURL:f]);
  boost(self);
}

- (void)webView:(WKWebView *)view runJavaScriptTextInputPanelWithPrompt:(NSString *)m defaultText:(NSString *)def
    initiatedByFrame:(WKFrameInfo *)f completionHandler:(void (^)(NSString *))handler {
  if (dead || !hostUp()) { handler(nil); return; }
  boost(self);
  if ([m hasPrefix:gBridgeMarker]) {
    WToken *t = newToken(self, TK_BRIDGE, handler, nil);
    hostBridge(self, t->token, [m substringFromIndex:gBridgeMarker.length]);
    return;
  }
  WToken *t = newToken(self, TK_PROMPT, handler, nil);
  hostDialog(self, t->token, 3, m, def, [self frameURL:f]);
}

@end

@implementation WHook
- (void)userContentController:(WKUserContentController *)u didReceiveScriptMessage:(WKScriptMessage *)m {
  WPage *p = self.page;
  if (!p || p->dead || ![m.body isKindOfClass:[NSDictionary class]]) return;
  NSDictionary *b = m.body;
  NSString *k = b[@"k"];
  if ([k isEqualToString:@"console"]) {
    hostConsole(p, [b[@"l"] intValue], [b[@"m"] description] ?: @"", [b[@"s"] description] ?: @"", [b[@"n"] intValue]);
  } else if ([k isEqualToString:@"focus"]) {
    NSString *f = [b[@"f"] description] ?: @"";
    int v = [b[@"v"] intValue];
    BOOL away = [b[@"away"] boolValue];
    BOOL hadPassword = p->passwordFrames.count > 0;
    if (!p->passwordFrames) p->passwordFrames = [NSMutableSet new];
    if (v == 2) [p->passwordFrames addObject:f]; else [p->passwordFrames removeObject:f];
    if (!away) p->editableFocus = v != 0;
    BOOL password = p->passwordFrames.count > 0;
    if (!away || password != hadPassword) hostEvent(p, 10, nil, nil, p->editableFocus, password);
  } else if ([k isEqualToString:@"m"]) {
    int cw = [b[@"w"] intValue], ch = [b[@"h"] intValue], sx = [b[@"x"] intValue], sy = [b[@"y"] intValue];
    if (cw != p->lastCW || ch != p->lastCH) { p->lastCW = cw; p->lastCH = ch; hostEvent(p, 8, nil, nil, cw, ch); }
    if (sx != p->lastSX || sy != p->lastSY) { p->lastSX = sx; p->lastSY = sy; hostEvent(p, 9, nil, nil, sx, sy); }
    boost(p);
  } else {
    boost(p);
  }
}
@end

// With a minimum layout width WebKit lays the page out in a viewport as tall as the document needs, not as tall as the
// view, so a view that grows to its content (wrap_content) does not make 100vh and height:100% pages grow with it, and
// the document's height has no viewport floor. 0 is the ordinary mode.
static void applyWrap(WPage *p) {
  SEL sel = NSSelectorFromString(@"_setMinimumLayoutWidth:");
  if (![p->wv respondsToSelector:sel]) return;
  ((void (*)(id, SEL, CGFloat))objc_msgSend)(p->wv, sel, p->wrap ? p->wv.frame.size.width : 0);
  if (!p->wrap && p->wrapApplied) {
    // Back to the ordinary mode takes effect only at the next size change. Normally the view's own resize follows
    // (applySize clears wrapOffPending); if none does within a moment, make one, and undo it.
    p->wrapOffPending = YES;
    CFRunLoopTimerRef t = CFRunLoopTimerCreateWithHandler(NULL, CFAbsoluteTimeGetCurrent() + 0.05, 0, 0, 0, ^(CFRunLoopTimerRef timer) {
      if (!p->wv || !p->wrapOffPending || p->wrap) return;
      p->wrapOffPending = NO;
      NSRect f = p->wv.frame;
      p->wv.frame = NSMakeRect(0, 0, f.size.width, f.size.height + 1);
      CFRunLoopTimerRef back = CFRunLoopTimerCreateWithHandler(NULL, CFAbsoluteTimeGetCurrent() + 0.05, 0, 0, 0, ^(CFRunLoopTimerRef t2) {
        if (!p->wv) return;
        CGFloat d = p->density > 0 ? p->density : 1;
        p->wv.frame = NSMakeRect(0, 0, p->w / d, p->h / d);
      });
      CFRunLoopAddTimer(CFRunLoopGetMain(), back, kCFRunLoopCommonModes);
      CFRelease(back);
    });
    CFRunLoopAddTimer(CFRunLoopGetMain(), t, kCFRunLoopCommonModes);
    CFRelease(t);
  }
  p->wrapApplied = p->wrap;
}

static void applySize(WPage *p, int wpx, int hpx, float density) {
  if (density <= 0) density = 1;
  CGFloat fw = wpx / density, fh = hpx / density;
  pthread_mutex_lock(&p->lock);
  p->w = wpx;
  p->h = hpx;
  p->density = density;
  pthread_mutex_unlock(&p->lock);
  if (!p->wv) return;
  BOOL changed = !NSEqualSizes(p->wv.frame.size, NSMakeSize(fw, fh));
  p->wv.frame = NSMakeRect(0, 0, fw, fh);
  [p->win setContentSize:NSMakeSize(MAX(fw, 1), MAX(fh, 1))];
  applyWrap(p);
  if (changed && !p->wrap) p->wrapOffPending = NO;  // the size change the ordinary mode waits for
  SEL sf = NSSelectorFromString(@"_setOverrideDeviceScaleFactor:");
  if ([p->wv respondsToSelector:sf]) ((void (*)(id, SEL, CGFloat))objc_msgSend)(p->wv, sf, density);
  boost(p);
}

@interface WWindow : NSWindow
@end
@implementation WWindow
// Stays where it is put: a borderless window far off screen is not pulled back onto one.
- (NSRect)constrainFrameRect:(NSRect)r toScreen:(NSScreen *)s { return r; }
@end

// A page's window: borderless, far off screen, transparent, out of the Windows menu and the window cycle.
static WWindow *offscreenWindow(NSSize size) {
  WWindow *win = [[WWindow alloc] initWithContentRect:NSMakeRect(-20000, -20000, MAX(size.width, 1), MAX(size.height, 1))
                                             styleMask:NSWindowStyleMaskBorderless
                                               backing:NSBackingStoreBuffered
                                                 defer:NO];
  win.releasedWhenClosed = NO;
  win.alphaValue = 0;
  win.hasShadow = NO;
  win.ignoresMouseEvents = YES;
  win.excludedFromWindowsMenu = YES;
  win.collectionBehavior = NSWindowCollectionBehaviorTransient | NSWindowCollectionBehaviorIgnoresCycle;
  win.animationBehavior = NSWindowAnimationBehaviorNone;
  return win;
}

static void keepVisible(WKWebView *view) {
  SEL occ = NSSelectorFromString(@"_setWindowOcclusionDetectionEnabled:");
  if ([view respondsToSelector:occ]) ((void (*)(id, SEL, BOOL))objc_msgSend)(view, occ, NO);
}

// Seen on one Mac: once every page was destroyed, no view of the data store was in a window and WebKit stopped
// answering the store, so the next WebView stayed blank (webview.md "The store's keeper view"; why is not known). An
// empty view in a window of its own, made when a page is first destroyed, keeps one in a window.
static WKWebView *gKeeper;
static WWindow *gKeeperWindow;

static void keepStoreAnswering(void) {
  if (gKeeper) return;
  WKWebViewConfiguration *cfg = [WKWebViewConfiguration new];
  cfg.websiteDataStore = dataStore();
  gKeeper = [[WKWebView alloc] initWithFrame:NSMakeRect(0, 0, 1, 1) configuration:cfg];
  keepVisible(gKeeper);
  gKeeperWindow = offscreenWindow(NSMakeSize(1, 1));
  gKeeperWindow.contentView = gKeeper;
  [gKeeperWindow orderBack:nil];
  [gKeeper loadHTMLString:@"" baseURL:nil];
}

static void setupPage(WPage *p, float density, int wpx, int hpx, NSString *ua, BOOL js) {
  if (NSApp == nil) {
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyProhibited];
  }
  p->jsEnabled = js;
  WKWebViewConfiguration *cfg = [WKWebViewConfiguration new];
  cfg.websiteDataStore = dataStore();
  p->ucc = cfg.userContentController;
  p->netPrefs = cfg.preferences;
  SEL dnsGet = NSSelectorFromString(@"_dnsPrefetchingEnabled");
  if ([p->netPrefs respondsToSelector:dnsGet]) p->dnsPrefetchDefault = ((BOOL (*)(id, SEL))objc_msgSend)(p->netPrefs, dnsGet);
  SEL pcGet = NSSelectorFromString(@"_peerConnectionEnabled");
  p->pcDefault = [p->netPrefs respondsToSelector:pcGet] ? ((BOOL (*)(id, SEL))objc_msgSend)(p->netPrefs, pcGet) : YES;
  applyNetPrefs(p);
  p->world = [WKContentWorld worldWithName:@"apksim"];
  p->nativeHook = [WHook new];
  p->nativeHook.page = p;
  [p->ucc addScriptMessageHandler:p->nativeHook contentWorld:p->world name:@"apksimNative"];
  installScripts(p);

  CGFloat d = density > 0 ? density : 1;
  NSRect frame = NSMakeRect(0, 0, wpx / d, hpx / d);
  p->win = offscreenWindow(frame.size);
  p->wv = [[WKWebView alloc] initWithFrame:frame configuration:cfg];
  p->wv.navigationDelegate = p;
  p->wv.UIDelegate = p;
  if (ua.length) p->wv.customUserAgent = ua;
  keepVisible(p->wv);
  SEL sf = NSSelectorFromString(@"_setOverrideDeviceScaleFactor:");
  if ([p->wv respondsToSelector:sf]) ((void (*)(id, SEL, CGFloat))objc_msgSend)(p->wv, sf, d);
  p->win.contentView = p->wv;
  [p->win makeFirstResponder:p->wv];
  [p->win orderBack:nil];  // ordered, so the page is visible to itself and animates
  for (NSString *k in @[ @"title", @"URL", @"estimatedProgress", @"canGoBack", @"canGoForward" ])
    [p->wv addObserver:p forKeyPath:k options:NSKeyValueObservingOptionNew context:NULL];
  if (gOffline && gRules) { [p->ucc addContentRuleList:gRules]; p->rulesOn = YES; }
  else if (gOffline) compileOfflineRules();
}

static void teardown(WPage *p) {
  keepStoreAnswering();  // before this view leaves its window
  disarmTimer(p);
  flingStop(p);
  pthread_mutex_lock(&gLock);
  NSMutableArray<WToken *> *mine = [NSMutableArray new];
  for (WToken *t in gTokens.allValues) if (t->page == p) [mine addObject:t];
  for (WToken *t in mine) [gTokens removeObjectForKey:@(t->token)];
  pthread_mutex_unlock(&gLock);
  for (WToken *t in mine) answer(t, NO, nil);  // WebKit insists its handlers are called
  if (p->wv) {
    for (NSString *k in @[ @"title", @"URL", @"estimatedProgress", @"canGoBack", @"canGoForward" ]) [p->wv removeObserver:p forKeyPath:k];
    p->wv.navigationDelegate = nil;
    p->wv.UIDelegate = nil;
    [p->wv stopLoading];
    [p->ucc removeAllUserScripts];
    [p->ucc removeScriptMessageHandlerForName:@"apksimNative" contentWorld:p->world];
    if (p->rulesOn && gRules) [p->ucc removeContentRuleList:gRules];
  }
  [p->win orderOut:nil];
  p->win.contentView = nil;
  [p->win close];
  p->wv = nil;
  p->win = nil;
  p->ucc = nil;
  p->netPrefs = nil;
  if (p->window) {
    W.release(p->window);
    p->window = NULL;
  }
  keepFrame(p, NULL, 0);
}

// ---- Input ------------------------------------------------------------------------------------------------------

static void sendScroll(WPage *p, float x, float y, float dx, float dy, int phase) {
  if (!p->wv) return;
  NSPoint wp = [p->wv convertPoint:NSMakePoint(x, y) toView:nil];
  if (phase == 1 || phase == 0) { p->fracX = 0; p->fracY = 0; }
  float tx = dx + p->fracX, ty = dy + p->fracY;
  int ix = (int)truncf(tx), iy = (int)truncf(ty);
  p->fracX = tx - ix;
  p->fracY = ty - iy;
  if (ix == 0 && iy == 0 && phase != 3) return;
  CGEventRef ce = CGEventCreateScrollWheelEvent(NULL, kCGScrollEventUnitPixel, 2, iy, ix);
  if (!ce) return;
  // Such an event has no window and WebKit reads its location as window coordinates, so give it the point in window
  // coordinates flipped into the primary screen's.
  CGFloat H = CGDisplayBounds(CGMainDisplayID()).size.height;
  CGEventSetLocation(ce, CGPointMake(wp.x, H - wp.y));
  CGEventSetIntegerValueField(ce, kCGMouseEventWindowUnderMousePointer, p->win.windowNumber);
  CGEventSetIntegerValueField(ce, kCGMouseEventWindowUnderMousePointerThatCanHandleThisEvent, p->win.windowNumber);
  if (phase != 0) {
    static const int cgPhase[] = {0, 1, 2, 4};  // kCGScrollPhaseBegan, Changed, Ended
    CGEventSetIntegerValueField(ce, kCGScrollWheelEventScrollPhase, cgPhase[phase]);
  }
  NSEvent *e = [NSEvent eventWithCGEvent:ce];
  CFRelease(ce);
  [p->wv scrollWheel:e];
  boost(p);
}

static void flingTick(WPage *p) {
  double now = CACurrentMediaTime();
  double dt = now - p->flingLast;
  if (dt < 0.001) dt = 0.001;
  if (dt > 0.05) dt = 0.05;
  p->flingLast = now;
  sendScroll(p, p->fx, p->fy, p->fvx * dt, p->fvy * dt, 0);
  float decay = powf(0.95f, (float)(dt * 120.0));
  p->fvx *= decay;
  p->fvy *= decay;
  if (hypotf(p->fvx, p->fvy) < 20 || now - p->flingStart > 3) flingStop(p);
}

// ---- JNI entry points -------------------------------------------------------------------------------------------

#define NATIVE(ret, name, ...) JNIEXPORT ret JNICALL Java_dev_apksim_web_WebNative_##name(JNIEnv *env, jclass cls, ##__VA_ARGS__)

NATIVE(jlong, create, jfloat density, jint wpx, jint hpx, jstring userAgent, jboolean javaScript) {
  ensureJni(env);
  if (!gBridgeMarker) gBridgeMarker = [NSString stringWithFormat:@"%C%@", (unichar)0, @"apksim-bridge:"];
  pthread_mutex_lock(&gLock);
  if (!gPages) {
    gPages = [NSMutableArray new];
    gById = [NSMutableDictionary new];
    gTokens = [NSMutableDictionary new];
  }
  pthread_mutex_unlock(&gLock);
  WPage *p = [WPage new];
  pthread_mutex_init(&p->lock, NULL);
  p->w = wpx;
  p->h = hpx;
  p->density = density;
  p->urlStr = @"";
  p->copyQueue = dispatch_queue_create("apksim-webview-copy", DISPATCH_QUEUE_SERIAL);
  p->timerDue = 0;
  pthread_mutex_lock(&gLock);
  jlong h = (jlong)gNextId++;
  p->handle = h;
  gById[@(h)] = p;
  [gPages addObject:p];
  pthread_mutex_unlock(&gLock);
  NSString *ua = NS(env, userAgent);
  BOOL js = javaScript;
  onMain(^{ setupPage(p, density, wpx, hpx, ua, js); });
  return h;
}

NATIVE(void, destroy, jlong page) {
  PAGE(page);
  pthread_mutex_lock(&p->lock);
  p->dead = YES;
  pthread_mutex_unlock(&p->lock);
  pthread_mutex_lock(&gLock);
  [gPages removeObject:p];
  [gById removeObjectForKey:@(page)];
  pthread_mutex_unlock(&gLock);
  onMain(^{ teardown(p); });
}

NATIVE(void, setWindow, jlong page, jlong window) {
  PAGE(page);
  ANativeWindow *w = (ANativeWindow *)(intptr_t)window;
  if (w && windowApi()) W.acquire(w);  // now: Java closes its own reference as soon as this returns
  else w = NULL;
  onMain(^{
    ANativeWindow *old = p->window;
    p->window = w;
    if (old) W.release(old);
    p->snapGen++;
    p->inflight = NO;
    p->firstFramePending = (w != NULL);
    dispatch_async(p->copyQueue, ^{  // after a copy that was under way
      p->haveHash = NO;
      keepFrame(p, NULL, 0);
    });
    if (w) {
      p->lastStart = 0;
      boost(p);
    } else {
      disarmTimer(p);
    }
  });
}

// Java draws the view into canvases, not the window: it is told of every frame, to draw the view again.
NATIVE(void, setFrameEvents, jlong page, jboolean on) {
  PAGE(page);
  pthread_mutex_lock(&p->lock);
  p->everyFrame = on;
  pthread_mutex_unlock(&p->lock);
}

// The last frame into `pixels` (width x height of B, G, R, A), unless it is the one numbered `have`. Answers the frame's
// number, 0 when there is none yet. On the caller's thread.
JNIEXPORT jlong JNICALL Java_dev_apksim_web_WebNative_readFrame(JNIEnv *env, jclass cls, jlong page, jobject pixels,
                                                                jint width, jint height, jlong have) {
  PAGE(page) 0;
  uint8_t *base = (*env)->GetDirectBufferAddress(env, pixels);
  if (!base || width < 1 || height < 1 || (*env)->GetDirectBufferCapacity(env, pixels) < (jlong)width * height * 4) return 0;
  pthread_mutex_lock(&p->lock);
  long long number = p->frameImage ? p->frameNumber : 0;
  CGImageRef cg = number && number != have ? CGImageRetain(p->frameImage) : NULL;
  double offY = p->frameOffY;
  pthread_mutex_unlock(&p->lock);
  if (!cg) return number;
  BOOL drawn = drawFrame(base, (size_t)width, (size_t)height, (size_t)width * 4, cg, offY);
  CGImageRelease(cg);
  return drawn ? number : 0;
}

NATIVE(void, resize, jlong page, jint wpx, jint hpx, jfloat density) {
  PAGE(page);
  onMain(^{ applySize(p, wpx, hpx, density); });
}

NATIVE(void, setWrap, jlong page, jboolean wrap) {
  PAGE(page);
  BOOL w = wrap;
  onMain(^{
    if (p->wrap == w) return;
    p->wrap = w;
    if (p->wv) { applyWrap(p); boost(p); }
  });
}

// The part of the view on screen, in device px from its top: snapshots take only that.
NATIVE(void, setVisible, jlong page, jint topPx, jint heightPx) {
  PAGE(page);
  onMain(^{
    if (p->visSet && p->visTop == topPx && p->visH == heightPx) return;
    p->visSet = YES;
    p->visTop = topPx;
    p->visH = heightPx;
    boost(p);
  });
}

NATIVE(void, setActive, jlong page, jboolean active) {
  PAGE(page);
  BOOL a = active;
  onMain(^{
    pthread_mutex_lock(&p->lock);
    p->active = a;
    pthread_mutex_unlock(&p->lock);
    if (a) { p->lastStart = 0; boost(p); }
    else disarmTimer(p);
  });
}

NATIVE(void, setSettings, jlong page, jstring userAgent, jboolean javaScript, jint textZoom) {
  PAGE(page);
  NSString *ua = NS(env, userAgent);
  BOOL js = javaScript;
  onMain(^{
    p->jsEnabled = js;
    if (!p->wv) return;
    p->wv.customUserAgent = ua.length ? ua : nil;
    // Text only (a device's setTextZoom), not the layout pageZoom scales; left alone if WebKit has no such control.
    SEL tz = NSSelectorFromString(@"_setTextZoomFactor:");
    if ([p->wv respondsToSelector:tz]) ((void (*)(id, SEL, double))objc_msgSend)(p->wv, tz, textZoom > 0 ? textZoom / 100.0 : 1.0);
    boost(p);
  });
}

// prefers-color-scheme follows the app, not the Mac: a view takes its appearance from the Mac's otherwise.
NATIVE(void, setDark, jlong page, jboolean dark) {
  PAGE(page);
  BOOL d = dark;
  onMain(^{
    if (!p->wv) return;
    NSAppearance *a = [NSAppearance appearanceNamed:d ? NSAppearanceNameDarkAqua : NSAppearanceNameAqua];
    if (![p->wv.appearance.name isEqualToString:a.name]) p->wv.appearance = a;
  });
}

NATIVE(void, setInspectable, jlong page, jboolean on) {
  PAGE(page);
  BOOL b = on;
  onMain(^{
    if (@available(macOS 13.3, *)) p->wv.inspectable = b;
  });
}

static NSURL *urlFrom(NSString *s) {
  NSURL *u = [NSURL URLWithString:s];
  if (u) return u;
  NSMutableCharacterSet *ok = [NSMutableCharacterSet new];
  [ok formUnionWithCharacterSet:NSCharacterSet.URLFragmentAllowedCharacterSet];
  [ok formUnionWithCharacterSet:NSCharacterSet.URLQueryAllowedCharacterSet];
  [ok formUnionWithCharacterSet:NSCharacterSet.URLPathAllowedCharacterSet];
  [ok formUnionWithCharacterSet:NSCharacterSet.URLHostAllowedCharacterSet];
  [ok addCharactersInString:@"%"];
  return [NSURL URLWithString:[s stringByAddingPercentEncodingWithAllowedCharacters:ok]];
}

static void startedByApp(WPage *p) {
  if (p->appNavCount > 0 && nowMs() - p->appNavAt >= 5000) p->appNavCount = 0;
  p->appNavCount++;
  p->appNavAt = nowMs();
  boost(p);
}

static void badURL(WPage *p, NSString *url) {
  hostEvent(p, 4, url, @"The URL is invalid.", NSURLErrorUnsupportedURL, 1);
}

NATIVE(void, loadUrl, jlong page, jstring url, jobjectArray headers, jint load) {
  PAGE(page);
  NSString *s = NS(env, url);
  NSMutableArray<NSString *> *hs = nil;
  if (headers) {
    hs = [NSMutableArray new];
    jsize n = (*env)->GetArrayLength(env, headers);
    for (jsize i = 0; i < n; i++) {
      jstring e = (jstring)(*env)->GetObjectArrayElement(env, headers, i);
      [hs addObject:NS(env, e) ?: @""];
      if (e) (*env)->DeleteLocalRef(env, e);
    }
  }
  onMain(^{ gated(^{
    if (!p->wv) return;
    p->loadNumber = load;
    NSURL *u = s ? urlFrom(s) : nil;
    if (!u) { badURL(p, s ?: @""); return; }
    startedByApp(p);
    p->pendingURL = u.absoluteString;
    if (u.isFileURL) {
      [p->wv loadFileURL:u allowingReadAccessToURL:[u URLByDeletingLastPathComponent]];
      return;
    }
    NSMutableURLRequest *r = [NSMutableURLRequest requestWithURL:u];
    for (NSUInteger i = 0; i + 1 < hs.count; i += 2) [r setValue:hs[i + 1] forHTTPHeaderField:hs[i]];
    [p->wv loadRequest:r];
  }); });
}

NATIVE(void, postUrl, jlong page, jstring url, jbyteArray body, jint load) {
  PAGE(page);
  NSString *s = NS(env, url);
  NSData *data = nil;
  if (body) {
    jsize n = (*env)->GetArrayLength(env, body);
    jbyte *b = (*env)->GetByteArrayElements(env, body, NULL);
    data = [NSData dataWithBytes:b length:(NSUInteger)n];
    (*env)->ReleaseByteArrayElements(env, body, b, JNI_ABORT);
  }
  onMain(^{ gated(^{
    if (!p->wv) return;
    p->loadNumber = load;
    NSURL *u = s ? urlFrom(s) : nil;
    if (!u) { badURL(p, s ?: @""); return; }
    startedByApp(p);
    p->pendingURL = u.absoluteString;
    NSMutableURLRequest *r = [NSMutableURLRequest requestWithURL:u];
    r.HTTPMethod = @"POST";
    r.HTTPBody = data;
    [r setValue:@"application/x-www-form-urlencoded" forHTTPHeaderField:@"Content-Type"];
    [p->wv loadRequest:r];
  }); });
}

NATIVE(void, loadData, jlong page, jbyteArray data, jstring mimeType, jstring encoding, jstring baseUrl, jstring historyUrl,
       jint load) {
  PAGE(page);
  NSData *d = nil;
  if (data) {
    jsize n = (*env)->GetArrayLength(env, data);
    jbyte *b = (*env)->GetByteArrayElements(env, data, NULL);
    d = [NSData dataWithBytes:b length:(NSUInteger)n];
    (*env)->ReleaseByteArrayElements(env, data, b, JNI_ABORT);
  } else {
    d = [NSData data];
  }
  NSString *mime = NS(env, mimeType);
  NSString *enc = NS(env, encoding);
  NSString *base = NS(env, baseUrl);
  onMain(^{ gated(^{
    if (!p->wv) return;
    p->loadNumber = load;
    NSString *mt = mime.length ? mime : @"text/html";
    NSURL *baseU = base.length ? urlFrom(base) : nil;
    startedByApp(p);
    if (!baseU) {
      // No base URL: the data as a data: URL would be, with no origin.
      NSMutableString *s = [NSMutableString stringWithFormat:@"data:%@", mt];
      if (enc.length) [s appendFormat:@";charset=%@", enc];
      [s appendFormat:@";base64,%@", [d base64EncodedStringWithOptions:0]];
      NSURL *u = [NSURL URLWithString:s];
      if (u) { p->pendingURL = u.absoluteString; [p->wv loadRequest:[NSURLRequest requestWithURL:u]]; }
      return;
    }
    p->pendingURL = baseU.absoluteString;
    if ([mt.lowercaseString isEqualToString:@"text/html"]) {
      NSStringEncoding se = NSUTF8StringEncoding;
      if (enc.length) {
        CFStringEncoding ce = CFStringConvertIANACharSetNameToEncoding((__bridge CFStringRef)enc);
        if (ce != kCFStringEncodingInvalidId) se = CFStringConvertEncodingToNSStringEncoding(ce);
      }
      NSString *html = [[NSString alloc] initWithData:d encoding:se];
      if (html) { [p->wv loadHTMLString:html baseURL:baseU]; return; }
    }
    [p->wv loadData:d MIMEType:mt characterEncodingName:enc.length ? enc : @"UTF-8" baseURL:baseU];
  }); });
}

NATIVE(void, go, jlong page, jint steps) {
  PAGE(page);
  onMain(^{ gated(^{
    if (!p->wv) return;
    WKBackForwardListItem *item = [p->wv.backForwardList itemAtIndex:steps];
    if (!item) return;
    startedByApp(p);
    [p->wv goToBackForwardListItem:item];
  }); });
}

NATIVE(void, reload, jlong page) {
  PAGE(page);
  onMain(^{ gated(^{
    if (!p->wv || !p->wv.URL) return;
    startedByApp(p);
    [p->wv reload];
  }); });
}

NATIVE(void, stop, jlong page) {
  PAGE(page);
  onMain(^{
    if (!p->wv) return;
    p->stopRequested = YES;
    [p->wv stopLoading];
  });
}

NATIVE(void, evaluate, jlong page, jstring script, jint evalId) {
  PAGE(page);
  NSString *s = NS(env, script);
  onMain(^{
    if (!p->wv) { hostEvaluated(p, evalId, @"null"); return; }
    boost(p);
    [p->wv evaluateJavaScript:s ?: @"" completionHandler:^(id r, NSError *e) {
      hostEvaluated(p, evalId, e ? @"null" : jsonOf(r));
      boost(p);
    }];
  });
}

NATIVE(void, setInterfaces, jlong page, jstring script) {
  PAGE(page);
  NSString *s = NS(env, script);
  onMain(^{
    p->interfaces = s;
    if (p->ucc) installScripts(p);
  });
}

NATIVE(void, bridgeReturn, jlong token, jstring reply) {
  NSString *r = NS(env, reply);
  WToken *t = takeToken(token);
  if (!t) return;
  onMain(^{
    answer(t, YES, r);
    if (t->page->wv) boost(t->page);
  });
}

NATIVE(void, decide, jlong token, jboolean allow) {
  BOOL a = allow;
  WToken *t = takeToken(token);
  if (!t) return;
  onMain(^{ answer(t, a, nil); });
}

NATIVE(void, dialogDone, jlong token, jboolean ok, jstring text) {
  BOOL o = ok;
  NSString *s = NS(env, text);
  WToken *t = takeToken(token);
  if (!t) return;
  onMain(^{ answer(t, o, s ?: @""); });
}

NATIVE(void, mouse, jlong page, jint action, jfloat x, jfloat y, jint clickCount) {
  PAGE(page);
  onMain(^{
    if (!p->wv) return;
    flingStop(p);
    NSEventType types[] = {NSEventTypeLeftMouseDown, NSEventTypeLeftMouseUp, NSEventTypeLeftMouseDragged};
    if (action < 0 || action > 2) return;
    NSEventType t = types[action];
    NSPoint wp = [p->wv convertPoint:NSMakePoint(x, y) toView:nil];
    NSEvent *e = [NSEvent mouseEventWithType:t location:wp modifierFlags:0 timestamp:NSProcessInfo.processInfo.systemUptime
                                windowNumber:p->win.windowNumber context:nil eventNumber:p->eventNo++
                                  clickCount:clickCount > 0 ? clickCount : 1 pressure:action == 1 ? 0 : 1];
    if (action == 0) [p->wv mouseDown:e];
    else if (action == 1) [p->wv mouseUp:e];
    else [p->wv mouseDragged:e];
    boost(p);
  });
}

NATIVE(void, scroll, jlong page, jfloat x, jfloat y, jfloat dx, jfloat dy, jint phase) {
  PAGE(page);
  onMain(^{
    if (phase == 0 || phase == 1) flingStop(p);
    sendScroll(p, x, y, dx, dy, phase < 0 || phase > 3 ? 0 : phase);
  });
}

NATIVE(void, fling, jlong page, jfloat x, jfloat y, jfloat vx, jfloat vy) {
  PAGE(page);
  onMain(^{
    flingStop(p);
    if (!p->wv || hypotf(vx, vy) < 20) return;
    p->fx = x;
    p->fy = y;
    p->fvx = vx;
    p->fvy = vy;
    p->fracX = p->fracY = 0;
    p->flingStart = p->flingLast = CACurrentMediaTime();
    __weak WPage *wp = p;
    p->flingTimer = CFRunLoopTimerCreateWithHandler(NULL, CFAbsoluteTimeGetCurrent() + 1.0 / 120, 1.0 / 120, 0, 0,
                                                    ^(CFRunLoopTimerRef t) { WPage *q = wp; if (q) flingTick(q); });
    CFRunLoopAddTimer(CFRunLoopGetMain(), p->flingTimer, kCFRunLoopCommonModes);
  });
}

NATIVE(void, key, jlong page, jint keyCode, jstring chars, jint modifiers) {
  PAGE(page);
  NSString *c = NS(env, chars) ?: @"";
  onMain(^{
    if (!p->wv) return;
    NSTimeInterval ts = NSProcessInfo.processInfo.systemUptime;
    NSEvent *down = [NSEvent keyEventWithType:NSEventTypeKeyDown location:NSZeroPoint modifierFlags:(NSEventModifierFlags)modifiers
                                    timestamp:ts windowNumber:p->win.windowNumber context:nil characters:c
                  charactersIgnoringModifiers:c isARepeat:NO keyCode:(unsigned short)keyCode];
    NSEvent *up = [NSEvent keyEventWithType:NSEventTypeKeyUp location:NSZeroPoint modifierFlags:(NSEventModifierFlags)modifiers
                                  timestamp:ts windowNumber:p->win.windowNumber context:nil characters:c
                charactersIgnoringModifiers:c isARepeat:NO keyCode:(unsigned short)keyCode];
    [p->wv keyDown:down];
    [p->wv keyUp:up];
    boost(p);
  });
}

NATIVE(void, insertText, jlong page, jstring text) {
  PAGE(page);
  NSString *s = NS(env, text);
  onMain(^{
    if (!p->wv || !s) return;
    [p->wv insertText:s];
    boost(p);
  });
}

NATIVE(void, setCookie, jstring url, jstring header) {
  ensureJni(env);
  NSString *u = NS(env, url), *h = NS(env, header);
  onMain(^{
    cookieOp(^(dispatch_block_t done) {
      NSURL *nu = u ? urlFrom(u) : nil;
      NSArray<NSHTTPCookie *> *cs = nu && h ? [NSHTTPCookie cookiesWithResponseHeaderFields:@{@"Set-Cookie" : h} forURL:nu] : nil;
      if (!cs.count) { done(); return; }
      WKHTTPCookieStore *store = dataStore().httpCookieStore;
      dispatch_block_t each = countdown(cs.count, done);
      for (NSHTTPCookie *c in cs) [store setCookie:c completionHandler:each];
    });
  });
}

NATIVE(void, removeCookies, jboolean sessionOnly) {
  ensureJni(env);
  BOOL so = sessionOnly;
  onMain(^{
    cookieOp(^(dispatch_block_t done) {
      WKHTTPCookieStore *store = dataStore().httpCookieStore;
      NSUInteger serial = gCookieCurrent;
      [store getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
        // A list that comes after the operation was given up holds cookies set since: they stay.
        if (serial != gCookieCurrent) return;
        NSMutableArray *doomed = [NSMutableArray new];
        for (NSHTTPCookie *c in cookies)
          if (!so || c.isSessionOnly) [doomed addObject:c];
        if (!doomed.count) { done(); return; }
        dispatch_block_t each = countdown(doomed.count, done);
        for (NSHTTPCookie *c in doomed) [store deleteCookie:c completionHandler:each];
      }];
    });
  });
}

NATIVE(void, setAcceptCookie, jboolean accept) {
  ensureJni(env);
  BOOL a = accept;
  onMain(^{
    cookieOp(^(dispatch_block_t done) {
      if (@available(macOS 14.0, *)) {
        [dataStore().httpCookieStore setCookiePolicy:a ? WKCookiePolicyAllow : WKCookiePolicyDisallow completionHandler:done];
      } else {
        done();
      }
    });
  });
}

NATIVE(void, setOffline, jboolean offline) {
  ensureJni(env);
  BOOL o = offline;
  onMain(^{
    gOffline = o;
    if (o) compileOfflineRules();
    for (WPage *p in pagesCopy()) applyNetPrefs(p);
    applyOffline();
    drainGate();
  });
}

NATIVE(jstring, report) {
  NSMutableString *s = [NSMutableString new];
  NSArray<WPage *> *pages = pagesCopy();
  [s appendFormat:@"webview pages=%lu", (unsigned long)pages.count];
  for (WPage *p in pages) {
    pthread_mutex_lock(&p->lock);
    [s appendFormat:@" [id=%lld %dx%d@%g active=%d frames=%ld url=%@]", (long long)p->handle, p->w, p->h, p->density,
                    p->active ? 1 : 0, p->frames, p->urlStr];
    pthread_mutex_unlock(&p->lock);
  }
  return JS(env, s);
}
