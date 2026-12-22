package dev.apksim.web;

/**
 * The calls into native/webview.m, which owns one WKWebView per page in an off-screen window of this process (see
 * docs/internals/webview.md). The contract in short:
 *
 * <ul>
 *   <li>Every call returns at once. Native code copies the arguments and queues the work on the Cocoa main thread, so the
 *       Android main thread never waits for WebKit and the order of calls is kept.
 *   <li>{@code page} is the handle {@link #create} returned; it is invalid after {@link #destroy}, and no callback
 *       arrives for a destroyed page. The cookie calls and {@link #setOffline} are about the process's one WebKit store.
 *   <li>Coordinates are CSS pixels of the page (the view's pixels / density), the origin at the view's top left. Sizes
 *       of the view are device pixels.
 *   <li>What comes back is a call of a static method of {@link WebHost}, made on the Cocoa main thread, which only posts
 *       the work to the Android main thread (or {@link WebHost#bridgeCall}'s thread) and returns.
 *   <li>{@code token}s identify a question native code is waiting on ({@link #decide}, {@link #dialogDone},
 *       {@link #bridgeReturn}): each is answered exactly once, from any thread.
 * </ul>
 */
final class WebNative {
  private WebNative() {}

  /** A new page; its handle at once (the view and its window are made in the queued work). The size may be 0 x 0 until laid out. */
  static native long create(float density, int widthPx, int heightPx, String userAgent, boolean javaScript);

  /** Tears the page down: view, window, timers. */
  static native void destroy(long page);

  /** The page's frames go into this ANativeWindow (from NativeWindows.openWindow), or 0 for none. Native takes a reference of its own. */
  static native void setWindow(long page, long window);

  static native void resize(long page, int widthPx, int heightPx, float density);

  /** Frames are taken only while the page is active: attached, visible and its window shown. */
  static native void setActive(long page, boolean active);

  /** The user agent string, whether JavaScript runs, and the text zoom in percent. */
  static native void setSettings(long page, String userAgent, boolean javaScript, int textZoom);

  /** The page's appearance (its prefers-color-scheme): dark or light, whatever the Mac's is. */
  static native void setDark(long page, boolean dark);

  static native void setInspectable(long page, boolean on);

  /** The height spec of the view is not EXACTLY: the page's layout height does not follow the view, and its content height is reported with no viewport floor. */
  static native void setWrap(long page, boolean wrap);

  /** Only this slice of the view is on screen (device px from its top; height 0: none): snapshots take it alone. */
  static native void setVisible(long page, int topPx, int heightPx);

  /** Whether every frame is reported ({@link WebHost#FRAME}), not the window's first alone: the view is drawn into canvases. */
  static native void setFrameEvents(long page, boolean on);

  /**
   * The last frame into {@code pixels} (direct, width x height of B, G, R, A), unless it is the one numbered {@code have}:
   * its number, or 0 when there is none yet.
   */
  static native long readFrame(long page, java.nio.ByteBuffer pixels, int width, int height, long have);

  /** {@code headers}: name, value, name, value..., or null. {@code load}, here and below: the number the navigations' events carry from then on. */
  static native void loadUrl(long page, String url, String[] headers, int load);

  /** A POST of application/x-www-form-urlencoded data. */
  static native void postUrl(long page, String url, byte[] body, int load);

  /** {@code baseUrl} null: the data as a data: URL (no origin). {@code historyUrl} is only passed on. */
  static native void loadData(long page, byte[] data, String mimeType, String encoding, String baseUrl, String historyUrl, int load);

  /** Back (negative) or forward (positive) by that many entries. */
  static native void go(long page, int steps);

  static native void reload(long page);

  static native void stop(long page);

  /** The result comes back through {@link WebHost#evaluated}. */
  static native void evaluate(long page, String script, int id);

  /** The user script that defines the JavaScript interfaces (page world, document start, all frames); null or empty: none. From the next load. */
  static native void setInterfaces(long page, String script);

  /** Completes a bridge prompt with the string the page's call gets back (may be null). */
  static native void bridgeReturn(long token, String reply);

  /** Answers a {@link WebHost#navigation} question. */
  static native void decide(long token, boolean allow);

  /** Answers a {@link WebHost#dialog}: an alert ignores {@code ok}, a confirm answers it, a prompt answers {@code ok ? text : null}. */
  static native void dialogDone(long token, boolean ok, String text);

  /** {@code action}: 0 down, 1 up, 2 dragged. */
  static native void mouse(long page, int action, float x, float y, int clickCount);

  /** A wheel or finger scroll; negative dy scrolls the page down. {@code phase}: 0 plain wheel, 1 began, 2 changed, 3 ended. */
  static native void scroll(long page, float x, float y, float dx, float dy, int phase);

  /** Momentum scrolling at the finger's velocity (CSS px/s), decaying in native code. */
  static native void fling(long page, float x, float y, float vx, float vy);

  /** A key down and up with the Mac's key code, the characters it types and NSEventModifierFlags. */
  static native void key(long page, int macKeyCode, String chars, int modifiers);

  static native void insertText(long page, String text);

  /** Sets a cookie in the process's WebKit store: {@code setCookieHeader} as a response's Set-Cookie header for {@code url}. */
  static native void setCookie(String url, String setCookieHeader);

  static native void removeCookies(boolean sessionOnly);

  /** Whether cookies are accepted at all (CookieManager.setAcceptCookie): off, WebKit takes none from responses or scripts. */
  static native void setAcceptCookie(boolean accept);

  /** Offline blocks every http(s) and ws(s) load of every page. */
  static native void setOffline(boolean offline);

  /** One line about the pages, for the `video` report. */
  static native String report();
}
