package dev.apksim.web;

import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import dev.apksim.HostOs;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Everything WebViews share: whether native WebKit is there, the registry of pages by handle, the process-wide state the
 * pages follow (offline, cookies, debugging) and the static methods native/webview.m calls back. Those are called on
 * the Cocoa main thread and only post work: to the Android main thread (events, clients, dialogs, evaluate results) or
 * to the bridge thread (JavaScript interface calls, which a device runs on a thread of their own too). They never wait.
 * Loaded by the first WebView or CookieManager shadow, never by an app that makes neither.
 */
public final class WebHost {
  private WebHost() {}

  // Event kinds of event(): the same numbers as in native/webview.m.
  static final int STARTED = 1, COMMITTED = 2, FINISHED = 3, FAILED = 4, TITLE = 5, PROGRESS = 6, HISTORY = 7, CONTENT = 8,
      SCROLL = 9, FOCUS = 10, FIRST_FRAME = 11, PROCESS_GONE = 12;

  /** The version of the stand-in WebView provider package (InstallState.WEBVIEW). */
  private static final String CHROME = "130.0.6723.102";

  /** Its thread starts with the first page, not with the class (a Linux image or a test run never makes one). */
  private static final class Cleaners {
    static final Cleaner INSTANCE = Cleaner.create(r -> {
      Thread t = new Thread(r, "apksim-webview-cleaner");
      t.setDaemon(true);
      return t;
    });
  }

  /** 0 not tried, 1 loaded, -1 did not load. */
  private static volatile int library;
  private static final Map<Long, WeakReference<WebPage>> PAGES = new ConcurrentHashMap<>();
  private static volatile Handler main;
  private static Handler bridge;
  private static volatile boolean debugging;
  /** Held while a page is registered or torn down, so that a loop over the pages never meets a page being destroyed. */
  private static final Object PAGE_LOCK = new Object();

  /**
   * The lock of everything about cookies: SimCookieManager's model, the queue below and its replay. A cookie set while
   * WebKit loads goes either into the queue or to WebKit, and the queue is replayed in order before "loaded" shows.
   */
  static final Object COOKIES = new Object();
  private static final int MAX_QUEUED = 256;
  /**
   * Cookies the app set before WebKit was loaded: by url and name (a later one replaces an earlier of the same, and
   * moves to the end), at most {@link #MAX_QUEUED} (the oldest go first), as pairs of url and Set-Cookie header.
   */
  private static final Map<String, String[]> QUEUED_COOKIES = new java.util.LinkedHashMap<>() {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, String[]> eldest) {
      return size() > MAX_QUEUED;
    }
  };

  /**
   * Whether this process may show WebViews with WebKit at all: a Mac, not a test run (an app's tests may drive the
   * stand-in, and thousands of tests should not start WebKit processes), and not turned off. Read each time: a standby's
   * JVM loads this class before it knows whether its launch is a test run. Loads nothing.
   */
  static boolean enabled() {
    // Not in a beamed instance: it runs an APK a web site sent, and promises it no access to this Mac's loopback or files;
    // WebKit's processes are outside its sandbox, so its WebViews stay the stand-in (docs/beam.md "The beam sandbox").
    return HostOs.MAC && System.getProperty("apksim.instrument") == null && !"false".equals(System.getProperty("apksim.webview"))
        && !Boolean.getBoolean("apksim.beamSandbox") && library >= 0;
  }

  /** {@link #enabled()} and the library loads (once; a failure is one line, then false). */
  static boolean available() {
    if (!enabled()) return false;
    return library == 1 || load();
  }

  private static synchronized boolean load() {
    if (library != 0) return library == 1;
    try {
      System.load(HostOs.runtimeLib("libwebview").toString());
    } catch (Throwable e) {
      library = -1;
      System.err.println("[apksim] WebView: native WebKit is not available (" + e + "): pages stay blank");
      return false;
    }
    WebNative.setOffline(offline());
    dev.apksim.net.Net.onOfflineChange(o -> WebNative.setOffline(o || noNetwork()));
    // Replayed in order, and "loaded" shown only after: a cookie set meanwhile waits for the lock and goes straight to WebKit.
    synchronized (COOKIES) {
      List<String[]> queued = new ArrayList<>(QUEUED_COOKIES.values());
      QUEUED_COOKIES.clear();
      for (String[] c : queued) WebNative.setCookie(c[0], c[1]);
      SimCookieManager.live(queued);
      library = 1;
    }
    // What the `video` report says of the pages, once there is a library.
    dev.apksim.video.VideoSurfaces.pagesReport(() -> PAGES.isEmpty() ? null : WebNative.report());
    return true;
  }

  private static boolean noNetwork() {
    return Boolean.getBoolean("apksim.noNetwork");
  }

  private static boolean offline() {
    return noNetwork() || dev.apksim.net.Net.offline();
  }

  /** The user agent of a device's WebView, as the stand-in provider package would send it. */
  static String defaultUserAgent() {
    return "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; " + Build.MODEL + " Build/" + Build.ID
        + "; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/" + CHROME + " Mobile Safari/537.36";
  }

  // ---------------------------------------------------------------- pages

  static void register(long handle, WebPage page) {
    synchronized (PAGE_LOCK) {
      PAGES.put(handle, new WeakReference<>(page));
      if (debugging) WebNative.setInspectable(handle, true);
    }
  }

  /** Tears the native page down (the handle is dead after: nothing calls native code with it again). */
  static void destroyPage(long handle) {
    synchronized (PAGE_LOCK) {
      PAGES.remove(handle);
      WebNative.destroy(handle);
    }
  }

  static WebPage page(long handle) {
    WeakReference<WebPage> r = PAGES.get(handle);
    return r == null ? null : r.get();
  }

  /** Frees the native page and window of a WebPage that was collected without being destroyed. */
  static Cleaner.Cleanable cleanWhenUnreachable(WebPage page, Runnable action) {
    return Cleaners.INSTANCE.register(page, action);
  }

  /** WebView.setWebContentsDebuggingEnabled: pages are inspectable from Safari's Develop menu. */
  static void debugging(boolean on) {
    debugging = on;
    if (library != 1) return;
    synchronized (PAGE_LOCK) {
      for (Long h : PAGES.keySet()) WebNative.setInspectable(h, on);
    }
  }

  // ---------------------------------------------------------------- cookies

  /** Whether WebKit is loaded and has what was queued. */
  static boolean live() {
    return library == 1;
  }

  /** The app set a cookie (a URL with a scheme): it goes to WebKit, or into the queue until WebKit is loaded. Under {@link #COOKIES}. */
  static void pushCookie(String url, String header) {
    if (library == 1) {
      WebNative.setCookie(url, header);
      return;
    }
    int eq = header.indexOf('=');
    int semi = header.indexOf(';');
    String name = eq >= 0 && (semi < 0 || eq < semi) ? header.substring(0, eq).trim() : "";
    String key = url + '\0' + name;
    QUEUED_COOKIES.remove(key);
    QUEUED_COOKIES.put(key, new String[] {url, header});
  }

  /** The app removed cookies. Under {@link #COOKIES}. */
  static void pushRemove(boolean sessionOnly) {
    if (library == 1) {
      WebNative.removeCookies(sessionOnly);
    } else if (sessionOnly) {
      QUEUED_COOKIES.values().removeIf(c -> !c[1].toLowerCase(java.util.Locale.ROOT).matches(".*;\\s*(expires|max-age)=.*"));
    } else {
      QUEUED_COOKIES.clear();
    }
  }

  // ---------------------------------------------------------------- threads

  static Handler main() {
    Handler h = main;
    if (h == null) main = h = new Handler(Looper.getMainLooper());
    return h;
  }

  /** The thread the page's calls into Java run on: with a Looper, as a device's JavaBridge thread has. */
  private static synchronized Handler bridge() {
    if (bridge == null) {
      HandlerThread t = new HandlerThread("apksim-webview-bridge");
      t.setDaemon(true);
      t.start();
      bridge = new Handler(t.getLooper());
    }
    return bridge;
  }

  // ---------------------------------------------------------------- callbacks from native/webview.m

  static void event(long page, int kind, String url, String text, int a, int b) {
    // As native code reports it, on its thread: the page's script may call an interface the moment it commits, and that
    // call is not ordered with the Android main thread's queue.
    if (kind == COMMITTED) {
      WebPage p = page(page);
      if (p != null) p.exposeInterfaces();
    }
    main().post(() -> {
      WebPage p = page(page);
      if (p != null) p.event(kind, url, text, a, b);
    });
  }

  static void navigation(long page, long token, String url, boolean mainFrame, boolean userGesture, String method) {
    main().post(() -> {
      WebPage p = page(page);
      if (p == null) WebNative.decide(token, false);
      else p.navigation(token, url, mainFrame, userGesture, method);
    });
  }

  static void download(long page, String url, String userAgent, String contentDisposition, String mimeType, long length) {
    main().post(() -> {
      WebPage p = page(page);
      if (p != null) p.download(url, userAgent, contentDisposition, mimeType, length);
    });
  }

  static void console(long page, int level, String message, String source, int line) {
    main().post(() -> {
      WebPage p = page(page);
      if (p != null) p.console(level, message, source, line);
    });
  }

  static void dialog(long page, long token, int kind, String message, String defaultText, String url) {
    main().post(() -> {
      WebPage p = page(page);
      if (p == null) WebNative.dialogDone(token, false, null);
      else p.dialog(token, kind, message, defaultText, url);
    });
  }

  static void bridgeCall(long page, long token, String call) {
    if (call == null) {
      WebNative.bridgeReturn(token, null);
      return;
    }
    bridge().post(() -> {
      String reply = null;
      try {
        WebPage p = page(page);
        reply = p == null ? "!The page is gone" : p.bridgeCall(call);
      } catch (Throwable e) {
        reply = "!Java exception was raised during method invocation";
      } finally {
        WebNative.bridgeReturn(token, reply);
      }
    });
  }

  static void evaluated(long page, int id, String json) {
    main().post(() -> {
      WebPage p = page(page);
      if (p != null) p.evaluated(id, json);
    });
  }

  static void cookiesChanged(String[] cookies) {
    main().post(() -> SimCookieManager.rebuild(cookies));
  }
}
