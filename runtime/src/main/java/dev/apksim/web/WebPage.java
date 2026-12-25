package dev.apksim.web;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import dev.apksim.surface.NativeWindows;
import dev.apksim.surface.Surfaces;
import dev.apksim.video.VideoSurfaces;
import java.lang.ref.Cleaner;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One WebView's page: the native page behind it, its window, and what the callbacks have told about it (URL, title,
 * progress, back-forward list, content size, scroll, focus), which the WebView's getters answer without asking WebKit.
 * Calls on it are made on the Android main thread, except {@link #bridgeCall}, which runs on the bridge thread.
 * ShadowSimWebView owns one from the first load or attach on.
 */
final class WebPage {
  private static final int RGBX_8888 = 2;  // WINDOW_FORMAT_RGBX_8888: the page is opaque
  private static final String BRIDGE_MARKER = "\\u0000apksim-bridge:";  // as JavaScript source: native code looks for the NUL

  /** The handles native code has for the page: what the cleaner frees when nothing else does. */
  private static final class Handles implements Runnable {
    final long page;
    volatile long window;

    Handles(long page) {
      this.page = page;
    }

    @Override
    public void run() {
      WebHost.destroyPage(page);
      long w = window;
      window = 0;
      if (w != 0) NativeWindows.closeWindow(w);
    }
  }

  /** An interface the app added: the object and its methods callable from JavaScript, by name. */
  private static final class Interface {
    final Object object;
    final Map<String, List<Method>> methods = new java.util.TreeMap<>();

    Interface(Object object, boolean annotatedOnly) {
      this.object = object;
      for (Method m : object.getClass().getMethods()) {
        if (m.getDeclaringClass() == Object.class) continue;
        if (annotatedOnly && !m.isAnnotationPresent(JavascriptInterface.class)) continue;
        methods.computeIfAbsent(m.getName(), k -> new ArrayList<>()).add(m);
        try {
          m.setAccessible(true);  // a public method of a class the app made private (Kotlin's private inner class)
        } catch (RuntimeException e) {
          // a framework object's method: callable as it is, or not at all
        }
      }
    }
  }

  final WebView view;
  private final ShadowSimWebView shadow;
  final long handle;
  private final Handles handles;
  private final Cleaner.Cleanable cleanable;
  private boolean destroyed;

  // What the callbacks told.
  private String url;
  private String originalUrl;
  private String pendingOriginal;
  private String title;
  private int progress;
  private boolean loading;
  private boolean canGoBack;
  private boolean canGoForward;
  private int contentWidth;
  private int contentHeight;
  private int scrollX;
  private int scrollY;
  private boolean editable;
  private boolean password;
  private boolean firstFrame;
  // How the view is drawn (paint): whether the window's renderer has drawn it since it was attached; whether it is only
  // ever drawn into canvases; and the frame as such a canvas gets it, with its number.
  private boolean inWindow;
  private boolean canvasOnly;
  private Bitmap frame;
  private ByteBuffer framePixels;
  private long frameNumber;
  // WebKit's back-forward list, as its last HISTORY event gave it (a page's own history.back() included).
  private List<WebHistory.Entry> entries = new ArrayList<>();
  private int index = -1;
  private String lastVisitedUrl;
  private boolean commitPending;
  private boolean visitedFired;

  // What the app set.
  private WebViewClient client;
  private WebChromeClient chrome;
  private DownloadListener downloads;
  private final Map<String, Interface> interfaces = new ConcurrentHashMap<>();
  /** The interfaces the loaded document has: those there were when it committed (a device exposes one from the next load). */
  private volatile Map<String, Interface> exposed = Map.of();
  private final Map<Integer, ValueCallback<String>> evaluations = new ConcurrentHashMap<>();
  private int nextEvaluation = 1;

  // The window the frames go to.
  private SurfaceTexture texture;
  private Surface surface;
  private long window;
  private int bufferWidth;
  private int bufferHeight;
  private boolean active;
  private boolean windowVisible = true;
  private boolean paused;

  WebPage(WebView view, ShadowSimWebView shadow) {
    this.view = view;
    this.shadow = shadow;
    WebSettings s = shadow.settings();
    handle = WebNative.create(density(), view.getWidth(), view.getHeight(), s.getUserAgentString(), s.getJavaScriptEnabled());
    handles = new Handles(handle);
    cleanable = WebHost.cleanWhenUnreachable(this, handles);
    WebHost.register(handle, this);
    sendSettings();
    watchActivity();
  }

  private float density() {
    return view.getResources().getDisplayMetrics().density;
  }

  private WebViewClient client() {
    return client != null ? client : DEFAULT_CLIENT;
  }

  private static final WebViewClient DEFAULT_CLIENT = new WebViewClient();

  boolean destroyed() {
    return destroyed;
  }

  // Input, for WebInput: nothing reaches native code once the page is destroyed (its handle is dead).

  void mouse(int action, float x, float y, int clickCount) {
    if (!destroyed) WebNative.mouse(handle, action, x, y, clickCount);
  }

  void scroll(float x, float y, float dx, float dy, int phase) {
    if (!destroyed) WebNative.scroll(handle, x, y, dx, dy, phase);
  }

  void fling(float x, float y, float vx, float vy) {
    if (!destroyed) WebNative.fling(handle, x, y, vx, vy);
  }

  void key(int macKeyCode, String chars, int modifiers) {
    if (!destroyed) WebNative.key(handle, macKeyCode, chars, modifiers);
  }

  void insertText(String text) {
    if (!destroyed) WebNative.insertText(handle, text);
  }

  // ---------------------------------------------------------------- what the app sets

  void setClient(WebViewClient c) {
    client = c;
  }

  void setChrome(WebChromeClient c) {
    chrome = c;
  }

  void setDownloadListener(DownloadListener l) {
    downloads = l;
  }

  void sendSettings() {
    if (destroyed) return;
    WebSettings s = shadow.settings();
    WebNative.setSettings(handle, s.getUserAgentString(), s.getJavaScriptEnabled(), s.getTextZoom());
    appearance();
  }

  /**
   * The page's prefers-color-scheme, as a device's WebView decides it for an app targeting 33 or later: dark when the
   * view's theme is not a light one ({@code android:isLightTheme}), else by the night mode of its configuration.
   */
  void appearance() {
    if (destroyed) return;
    android.util.TypedValue v = new android.util.TypedValue();
    boolean dark;
    if (view.getContext().getTheme().resolveAttribute(android.R.attr.isLightTheme, v, true)) {
      dark = v.data == 0;
    } else {
      int night = view.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
      dark = night == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }
    WebNative.setDark(handle, dark);
  }

  void addInterface(Object object, String name) {
    if (destroyed || object == null || name == null) return;
    boolean annotatedOnly = view.getContext().getApplicationInfo().targetSdkVersion >= 17;
    interfaces.put(name, new Interface(object, annotatedOnly));
    sendInterfaces();
  }

  void removeInterface(String name) {
    if (!destroyed && interfaces.remove(name) != null) sendInterfaces();
  }

  /** The page-world script that defines each interface: a function per method, which asks the bridge through a prompt. */
  private void sendInterfaces() {
    if (destroyed) return;
    if (interfaces.isEmpty()) {
      WebNative.setInterfaces(handle, null);
      return;
    }
    // The page's prompt as it is now: a page that replaces window.prompt later must not break the interfaces.
    StringBuilder b = new StringBuilder("(function(){var P=window.prompt;var c=function(o,m,a){var r=P.call(window,'" + BRIDGE_MARKER
        + "'+JSON.stringify({o:o,m:m,a:a}));if(r===null||r===undefined)return undefined;"
        + "if(r.charAt(0)==='=')return JSON.parse(r.substring(1));throw new Error(r.substring(1));};"
        + "var d=function(o,n){var x={};n.forEach(function(m){x[m]=function(){return c(o,m,Array.prototype.slice.call(arguments));};});return x;};");
    for (Map.Entry<String, Interface> e : interfaces.entrySet()) {
      String name = JSONObject.quote(e.getKey());
      b.append("window[").append(name).append("]=d(").append(name).append(",[");
      boolean first = true;
      for (String m : e.getValue().methods.keySet()) {
        b.append(first ? "" : ",").append(JSONObject.quote(m));
        first = false;
      }
      b.append("]);");
    }
    WebNative.setInterfaces(handle, b.append("})();").toString());
  }

  // ---------------------------------------------------------------- loads

  void loadUrl(String url, Map<String, String> headers) {
    if (destroyed || url == null) return;
    if (url.regionMatches(true, 0, "javascript:", 0, 11)) {
      evaluate(Uri.decode(url.substring(11)), null);
      return;
    }
    String app = url;
    remember(p -> p.loadUrl(app, headers), false, false);
    loadWithHeaders = (p, to) -> p.loadUrl(to, headers);
    url = hostFile(url);
    started(app);
    String[] h = null;
    if (headers != null && !headers.isEmpty()) {
      h = new String[headers.size() * 2];
      int i = 0;
      for (Map.Entry<String, String> e : headers.entrySet()) {
        h[i++] = e.getKey();
        h[i++] = e.getValue();
      }
    }
    WebNative.loadUrl(handle, url, h, loads);
  }

  void postUrl(String url, byte[] body) {
    if (destroyed || url == null) return;
    String app = url;
    remember(p -> p.postUrl(app, body), true, false);
    url = hostFile(url);
    started(app);
    WebNative.postUrl(handle, url, body == null ? new byte[0] : body, loads);
  }

  /** loadData: {@code data} is URL-escaped (or base64) as Android takes it; a % that does not start an escape is kept. */
  void loadData(String data, String mimeType, String encoding) {
    if (destroyed) return;
    byte[] bytes;
    String charset = encoding == null || encoding.isEmpty() ? "UTF-8" : encoding;
    if ("base64".equalsIgnoreCase(charset)) {
      charset = "UTF-8";
      try {
        bytes = android.util.Base64.decode(data == null ? "" : data, android.util.Base64.DEFAULT);
      } catch (IllegalArgumentException e) {
        bytes = new byte[0];
      }
    } else {
      bytes = unescape(data == null ? "" : data, charset(charset));
    }
    remember(p -> p.loadData(data, mimeType, encoding), false, true);
    started("data:");
    WebNative.loadData(handle, bytes, mimeType == null ? "text/html" : mimeType, charset, null, null, loads);
  }

  void loadDataWithBaseUrl(String baseUrl, String data, String mimeType, String encoding, String historyUrl) {
    if (destroyed) return;
    String charset = encoding == null || encoding.isEmpty() ? "UTF-8" : encoding;
    byte[] bytes = (data == null ? "" : data).getBytes(charset(charset));
    String app = baseUrl;
    remember(p -> p.loadDataWithBaseUrl(app, data, mimeType, encoding, historyUrl), false, true);
    baseUrl = hostFile(baseUrl);
    started(app == null ? "about:blank" : app);
    WebNative.loadData(handle, bytes, mimeType == null ? "text/html" : mimeType, charset,
        baseUrl == null || baseUrl.isEmpty() || baseUrl.equals("about:blank") ? null : baseUrl, hostFile(historyUrl), loads);
  }

  /** The app's last load as it was given (headers and all), to make again on a new native page; whether it was a POST. */
  private Consumer<WebPage> lastLoad;
  private boolean lastLoadPost;
  private boolean lastLoadData;
  /** A loadUrl's: the same headers at another URL (a redirect's end); null for the other loads. */
  private BiConsumer<WebPage, String> loadWithHeaders;
  /** The number of the app's last load, which native code gives back with each navigation it starts or commits after it. */
  private int loads;
  /** What has happened since that load: navigations started (1: the load itself), and commits. */
  private int startedSinceLoad;
  private int commits;
  /** The URL the load started at, the one it first committed (a redirect's end), and the one the page is committed to now. */
  private String startedUrl;
  private String firstCommitUrl;
  private String committedUrl;

  private void remember(Consumer<WebPage> again, boolean post, boolean data) {
    loads++;
    lastLoad = again;
    lastLoadPost = post;
    lastLoadData = data;
    loadWithHeaders = null;
    startedSinceLoad = 0;
    commits = 0;
    startedUrl = null;
    firstCommitUrl = null;
    committedUrl = null;
  }

  /**
   * A page freed with its activity, made again on a new native page, takes up where the old one was. It has moved when the
   * URL it is committed to now (a commit, a pushState, a fragment) is not the one the app's last load first committed:
   * then that URL is loaded, as a GET (the app's headers are lost). It has not (nothing followed, or back at it; or the
   * load failed and committed nothing) and the load is made again as the app gave it, except that a loadUrl which was
   * redirected within its origin, with nothing started since, goes to the redirect's end with the app's headers (a one-time
   * URL is used up). Data is made again from the data while it is the only thing that was committed: a pushState or a
   * fragment, and a navigation that failed, leave the same document. A POST is never sent twice: its result is fetched
   * with a GET, and one that never started is not sent. The page's own state (scroll, form values, JavaScript) is lost.
   */
  void inheritFrom(WebPage old) {
    if (old.lastLoad == null) return;
    String first = old.firstCommitUrl, now = old.committedUrl;
    if (old.lastLoadPost) {
      String to = now != null ? now : old.startedUrl;
      if (to != null && !to.equals("about:blank")) loadUrl(to, null);
    } else if (first == null) {
      old.lastLoad.accept(this);
    } else if (!now.equals(first) && !(old.lastLoadData && old.commits == 1)) {
      if (!now.equals("about:blank")) loadUrl(now, null);
    } else if (old.loadWithHeaders != null && old.startedSinceLoad == 1 && !first.equals(old.startedUrl) && sameOrigin(first, old.startedUrl)) {
      old.loadWithHeaders.accept(this, first);
    } else {
      old.lastLoad.accept(this);
    }
  }

  private static boolean sameOrigin(String a, String b) {
    Uri x = Uri.parse(a), y = Uri.parse(b);
    return Objects.equals(x.getScheme(), y.getScheme()) && Objects.equals(x.getEncodedAuthority(), y.getEncodedAuthority());
  }

  /**
   * A file: URL names a path as the app sees it, and WebKit's processes do not have the libc mapping that gives
   * /storage/emulated/0 and /sdcard their host folder (DevicePaths): the URL goes to them with the host path.
   */
  private static String hostFile(String url) {
    if (url == null || !url.regionMatches(true, 0, "file://", 0, 7)) return url;
    String path = url.substring(7);
    return "file://" + dev.apksim.DevicePaths.toHost(path);
  }

  /** The other way: a URL native code reports, as the app knows it (a file under the slot's sdcard is at /storage/emulated/0). */
  private static String deviceUrl(String url) {
    return url == null ? null : dev.apksim.DevicePaths.fromHost(url);
  }

  private static Charset charset(String name) {
    try {
      return Charset.forName(name);
    } catch (RuntimeException e) {
      return StandardCharsets.UTF_8;
    }
  }

  private static byte[] unescape(String s, Charset cs) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(s.length());
    int i = 0;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == '%' && i + 2 < s.length() && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
        out.write(hex(s.charAt(i + 1)) << 4 | hex(s.charAt(i + 2)));
        i += 3;
      } else {
        int end = i + (Character.isHighSurrogate(c) && i + 1 < s.length() ? 2 : 1);
        byte[] b = s.substring(i, end).getBytes(cs);
        out.write(b, 0, b.length);
        i = end;
      }
    }
    return out.toByteArray();
  }

  private static int hex(char c) {
    return Character.digit(c, 16);
  }

  /** A load the app asked for: the settings go first, and the next navigation is its. */
  private void started(String requested) {
    sendSettings();
    pendingOriginal = requested;
  }

  void reload() {
    if (destroyed) return;
    sendSettings();
    WebNative.reload(handle);
  }

  void stop() {
    if (!destroyed) WebNative.stop(handle);
  }

  boolean canGoBack() {
    return canGoBack;
  }

  boolean canGoForward() {
    return canGoForward;
  }

  boolean canGoBackOrForward(int steps) {
    int to = index + steps;
    return to >= 0 && to < entries.size();
  }

  void go(int steps) {
    if (destroyed || steps == 0 || !canGoBackOrForward(steps) && !(steps == -1 && canGoBack || steps == 1 && canGoForward)) return;
    WebNative.go(handle, steps);
  }

  /** The interfaces as they are now become the ones the document that is committing has. Called as native code reports the commit. */
  void exposeInterfaces() {
    exposed = new java.util.HashMap<>(interfaces);
  }

  WebBackForwardList history() {
    return new WebHistory(entries, index);
  }

  String url() {
    return url;
  }

  String originalUrl() {
    WebHistory.Entry e = index >= 0 && index < entries.size() ? entries.get(index) : null;
    return e != null && url != null && url.equals(e.url) ? e.originalUrl : originalUrl;
  }

  String title() {
    return title;
  }

  int progress() {
    return progress;
  }

  int contentWidth() {
    return contentWidth;
  }

  int contentHeight() {
    return contentHeight;
  }

  int scrollX() {
    return scrollX;
  }

  int scrollY() {
    return scrollY;
  }

  boolean editable() {
    return editable;
  }

  /** The focused element is a password input. */
  boolean password() {
    return password;
  }

  boolean firstFrame() {
    return firstFrame;
  }

  Surface surface() {
    return surface;
  }

  // ---------------------------------------------------------------- JavaScript

  void evaluate(String script, ValueCallback<String> callback) {
    if (destroyed || script == null) return;
    int id = 0;
    if (callback != null) {
      id = nextEvaluation++;
      evaluations.put(id, callback);
    }
    WebNative.evaluate(handle, script, id);
  }

  void evaluated(int id, String json) {
    ValueCallback<String> cb = evaluations.remove(id);
    if (cb != null) cb.onReceiveValue(json);
  }

  /** A JavaScript interface call, on the bridge thread: the reply as the page's script reads it. */
  String bridgeCall(String call) {
    try {
      JSONObject c = new JSONObject(call);
      Interface target = exposed.get(c.getString("o"));
      if (target == null) return "!No such interface";
      List<Method> candidates = target.methods.get(c.getString("m"));
      JSONArray args = c.getJSONArray("a");
      if (candidates != null) {
        for (Method m : candidates) {
          if (m.getParameterCount() != args.length()) continue;
          Object[] values = new Object[args.length()];
          Class<?>[] types = m.getParameterTypes();
          for (int i = 0; i < values.length; i++) values[i] = convert(args.get(i), types[i]);
          try {
            return reply(m.invoke(target.object, values), m.getReturnType());
          } catch (InvocationTargetException e) {
            return "!Java exception was raised during method invocation";
          } catch (IllegalAccessException | IllegalArgumentException e) {
            return "!Java exception was raised during method invocation";
          }
        }
      }
      return "!Method " + c.getString("m") + " is not found";
    } catch (JSONException e) {
      return "!Java exception was raised during method invocation";
    }
  }

  /**
   * A JavaScript value as a parameter of this type, as far as Chromium's Java bridge does it (choices where its rules were
   * not found are marked): a number to a numeric primitive or its box, and to a char as the character with that code; a
   * boolean to a boolean; a string to a String or CharSequence, and (a choice) to an Object parameter as the string; null
   * to any reference; everything else (JS objects, arrays, numbers or booleans for an Object or other reference type,
   * anything for an array parameter: a choice, arrays are not converted) to null, and to 0, false or the NUL character
   * for a primitive.
   */
  private static Object convert(Object json, Class<?> type) {
    boolean none = json == null || json == JSONObject.NULL;
    if (type == boolean.class || type == Boolean.class) return json instanceof Boolean b ? b : type == boolean.class ? (Object) false : null;
    if (type == String.class || type == CharSequence.class || type == Object.class) {
      return json instanceof String ? json : type == Object.class || none ? null : json.toString();
    }
    if (type == char.class || type == Character.class) {
      return json instanceof Number n ? (Object) (char) n.intValue() : type == char.class ? (Object) '\0' : null;
    }
    if (type.isPrimitive() || Number.class.isAssignableFrom(type)) {
      double d = json instanceof Number n ? n.doubleValue() : 0;
      if (type == int.class || type == Integer.class) return (int) d;
      if (type == long.class || type == Long.class) return json instanceof Number n ? n.longValue() : 0L;
      if (type == double.class || type == Double.class) return d;
      if (type == float.class || type == Float.class) return (float) d;
      if (type == short.class || type == Short.class) return (short) d;
      if (type == byte.class || type == Byte.class) return (byte) d;
      return null;
    }
    return null;
  }

  /** The reply the page's script reads: "=" and JSON for a string, number, boolean or null, nothing for void and other objects. */
  private static String reply(Object result, Class<?> type) {
    if (type == void.class) return null;
    if (result == null) return type.isPrimitive() ? null : "=null";
    if (result instanceof Character c) return "=" + (int) c;  // a char is its code, as Chromium returns it
    if (result instanceof CharSequence) return "=" + JSONObject.quote(result.toString());
    if (result instanceof Boolean) return "=" + result;
    if (result instanceof Double || result instanceof Float) {
      double d = ((Number) result).doubleValue();
      return Double.isNaN(d) || Double.isInfinite(d) ? "=null" : "=" + result;
    }
    if (result instanceof Number) return "=" + result;
    return null;
  }

  // ---------------------------------------------------------------- what native code reports

  void event(int kind, String eventUrl, String text, int a, int b) {
    if (destroyed) return;
    eventUrl = deviceUrl(eventUrl);
    switch (kind) {
      case WebHost.STARTED -> {
        if (a == loads && ++startedSinceLoad == 1) startedUrl = eventUrl;
        url = eventUrl;
        originalUrl = pendingOriginal != null ? pendingOriginal : eventUrl;
        pendingOriginal = null;
        loading = true;
        commitPending = true;
        visitedFired = false;
        client().onPageStarted(view, eventUrl, null);
        progress(10);
      }
      case WebHost.COMMITTED -> {
        url = eventUrl;
        // Not one of an earlier load that was still on its way when the app asked for this one: native code had not
        // started this load yet (a), or WebKit had not (startedSinceLoad).
        if (a == loads && startedSinceLoad > 0) {
          committedUrl = eventUrl;
          if (commits++ == 0) firstCommitUrl = eventUrl;
        }
        commitPending = false;
        if (!visitedFired) client().doUpdateVisitedHistory(view, eventUrl, false);
        lastVisitedUrl = eventUrl;
        client().onPageCommitVisible(view, eventUrl);
      }
      case WebHost.FINISHED -> finished(eventUrl);
      case WebHost.FAILED -> {
        String d = text == null ? "" : text;
        client().onReceivedError(view, new Request(Uri.parse(eventUrl == null ? "about:blank" : eventUrl), true, false, "GET"),
            new LoadError(androidError(a), description(a, d)));
        finished(eventUrl);
      }
      case WebHost.TITLE -> {
        title = text;
        if (index >= 0 && index < entries.size()) entries.get(index).title = text;
        if (chrome != null) chrome.onReceivedTitle(view, text);
      }
      case WebHost.PROGRESS -> {
        if (loading && a > progress && a < 100) progress(a);
      }
      case WebHost.HISTORY -> {
        canGoBack = a != 0;
        canGoForward = b != 0;
        history(text);
        // No URL: a load failed and WebKit has none to show for the page; the failed one stays, as on a device.
        if (eventUrl != null && !eventUrl.isEmpty()) {
          url = eventUrl;
          // Before the load has committed this is where it is going, not where the page is.
          if (committedUrl != null) committedUrl = eventUrl;
          if (!eventUrl.equals(lastVisitedUrl)) {
            lastVisitedUrl = eventUrl;
            if (commitPending) visitedFired = true;
            client().doUpdateVisitedHistory(view, eventUrl, false);
          }
        }
      }
      case WebHost.CONTENT -> {
        contentWidth = a;
        int before = contentHeight;
        contentHeight = b;
        if (b != before) shadow.contentHeightChanged();
      }
      case WebHost.SCROLL -> {
        scrollX = a;
        scrollY = b;
      }
      case WebHost.FOCUS -> {
        editable = a != 0;
        password = b != 0;
        InputMethodManager imm = view.getContext().getSystemService(InputMethodManager.class);
        if (imm != null) {
          imm.restartInput(view);
          if (editable && view.isFocused()) imm.showSoftInput(view, 0);
        }
      }
      case WebHost.FRAME -> {
        firstFrame = true;
        view.invalidate();
      }
      case WebHost.PROCESS_GONE -> {
        boolean crashed = a == 1;
        if (!client().onRenderProcessGone(view, new Gone(crashed))) {
          // A device ends the app: Chromium throws this on the UI thread when no client handled the loss of the renderer
          // (apksim's crash path takes it from here).
          throw new RuntimeException(crashed
              ? "Render process's crash wasn't handled by all associated webviews, triggering application crash."
              : "Render process's kill wasn't handled by all associated webviews, triggering application crash.");
        }
      }
      default -> {}
    }
  }

  private void progress(int p) {
    if (p == progress) return;
    progress = p;
    if (chrome != null) chrome.onProgressChanged(view, p);
  }

  private void finished(String finishedUrl) {
    loading = false;
    progress(100);
    client().onPageFinished(view, finishedUrl);
  }

  /** WebKit's back-forward list: {"index": i, "items": [{"url", "original", "title"}...]}. */
  private void history(String json) {
    if (json == null || json.isEmpty()) return;
    try {
      JSONObject o = new JSONObject(json);
      JSONArray items = o.getJSONArray("items");
      List<WebHistory.Entry> list = new ArrayList<>(items.length());
      for (int i = 0; i < items.length(); i++) {
        JSONObject item = items.getJSONObject(i);
        WebHistory.Entry e = new WebHistory.Entry(deviceUrl(item.optString("url", "")), deviceUrl(item.optString("original", null)));
        e.title = item.isNull("title") ? null : item.optString("title", null);
        list.add(e);
      }
      entries = list;
      index = o.optInt("index", list.size() - 1);
    } catch (JSONException e) {
      // a list nobody could read: the last one stays
    }
  }

  /**
   * The app is asked (with the URL as it knows it) and WebKit's decision follows. A page that links to a path of the
   * device's storage (file:///sdcard/x.html) names one WebKit cannot open: the navigation is cancelled and the host file
   * is loaded in its place, if the app lets it.
   */
  void navigation(long token, String to, boolean mainFrame, boolean userGesture, String method) {
    String host = hostFile(to);
    boolean remap = mainFrame && !host.equals(to) && (method == null || method.equalsIgnoreCase("GET"));
    boolean allow = true;
    try {
      allow = !client().shouldOverrideUrlLoading(view, new Request(Uri.parse(deviceUrl(to)), mainFrame, userGesture, method));
    } finally {
      WebNative.decide(token, allow && !remap);
    }
    if (remap && allow && !destroyed) {
      pendingOriginal = to;
      sendSettings();
      WebNative.loadUrl(handle, host, null, loads);
    }
  }

  void download(String to, String userAgent, String contentDisposition, String mimeType, long length) {
    if (downloads != null) downloads.onDownloadStart(deviceUrl(to), userAgent, contentDisposition, mimeType, length);
  }

  void console(int level, String message, String source, int line) {
    ConsoleMessage.MessageLevel l = switch (level) {
      case 1 -> ConsoleMessage.MessageLevel.DEBUG;
      case 3 -> ConsoleMessage.MessageLevel.WARNING;
      case 4 -> ConsoleMessage.MessageLevel.ERROR;
      default -> ConsoleMessage.MessageLevel.LOG;
    };
    source = deviceUrl(source);
    if (chrome != null && chrome.onConsoleMessage(new ConsoleMessage(message, source, line, l))) return;
    // As a device's WebView logs a message nobody took.
    int priority = level == 3 ? Log.WARN : level == 4 ? Log.ERROR : level == 1 ? Log.DEBUG : Log.INFO;
    String name = level == 3 ? "WARNING" : level == 4 ? "ERROR" : "INFO";
    Log.println(priority, "chromium", "[" + name + ":CONSOLE(" + line + ")] \"" + message + "\", source: " + source + " (" + line + ")");
  }

  /** alert, confirm and prompt: the app's client answers, and with none (or a client that does not take it) the defaults do. */
  void dialog(long token, int kind, String message, String defaultText, String pageUrl) {
    pageUrl = deviceUrl(pageUrl);
    java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
    JsResult.ResultReceiver receiver = r -> {
      if (!done.compareAndSet(false, true)) return;
      WebNative.dialogDone(token, r.getResult(), r instanceof JsPromptResult p ? p.getStringResult() : null);
    };
    JsResult result = kind == 3 ? new JsPromptResult(receiver) : new JsResult(receiver);
    boolean handled = false;
    if (chrome != null) {
      handled = switch (kind) {
        case 1 -> chrome.onJsAlert(view, pageUrl, message, result);
        case 2 -> chrome.onJsConfirm(view, pageUrl, message, result);
        default -> chrome.onJsPrompt(view, pageUrl, message, defaultText, (JsPromptResult) result);
      };
    }
    if (!handled && done.compareAndSet(false, true)) WebNative.dialogDone(token, kind == 1, null);
  }

  // ---------------------------------------------------------------- the view's frames

  // The part of the view that is on screen (view pixels from its top), which is all that gets a buffer, a snapshot and a layer.
  private int sliceTop;
  private int sliceHeight;
  private int sentTop = -1;
  private int sentHeight = -1;
  private int sentWidth;
  private int sentFullHeight;
  private boolean wrap;
  private android.view.ViewTreeObserver observer;
  private android.view.ViewTreeObserver.OnPreDrawListener preDraw;
  private android.view.ViewTreeObserver.OnScrollChangedListener scrolled;

  /** The height spec is not EXACTLY: native code keeps the page's layout height from following the view's. */
  void setWrap(boolean on) {
    if (destroyed || on == wrap) return;
    wrap = on;
    WebNative.setWrap(handle, on);
  }

  /**
   * The view is being drawn: true when into a canvas that is not the window's renderer (a software one over a Bitmap),
   * where a hole and a layer of the window would be wrong, and the frame has to be painted ({@link #paint}).
   *
   * <p>A view that only ever gets such canvases is not shown where it lies in the window: Flutter's Texture Layer platform
   * views draw it into a Surface of an ImageReader, which Flutter samples as a texture. Its frames then cover the whole
   * view, no layer is placed, and each new one is reported so that the view draws again. So does a view with a software
   * layer. A view the window draws that is also drawn into a Bitmap (a screenshot the app takes) keeps its layer.
   */
  boolean drawsIntoBitmap(Canvas canvas) {
    boolean bitmap = !canvas.isHardwareAccelerated();
    if (!bitmap) {
      inWindow = true;
      canvasOnly(false);
    } else if (!inWindow || view.getLayerType() == View.LAYER_TYPE_SOFTWARE) {
      inWindow = false;
      canvasOnly(true);
    }
    return bitmap;
  }

  private void canvasOnly(boolean on) {
    if (on == canvasOnly || destroyed) return;
    canvasOnly = on;
    WebNative.setFrameEvents(handle, on);
    // A layer that was placed leaves the screen; drawn() puts it back.
    if (on && firstFrame) Surfaces.placed(surface, view, 0, 0);
  }

  /** The latest frame, into a Bitmap canvas, at its slice of the view. */
  void paint(Canvas canvas) {
    if (surface == null || bufferHeight <= 0) return;
    if (frame == null || frame.getWidth() != bufferWidth || frame.getHeight() != bufferHeight) {
      releaseFrame();
      frame = Bitmap.createBitmap(bufferWidth, bufferHeight, Bitmap.Config.ARGB_8888);
      framePixels = ByteBuffer.allocateDirect(bufferWidth * bufferHeight * 4);
    }
    long number = WebNative.readFrame(handle, framePixels, bufferWidth, bufferHeight, frameNumber);
    if (number == 0) return;
    if (number != frameNumber) {
      frame.copyPixelsFromBuffer(framePixels.rewind());  // Skia's order on a Mac is the frame's: B, G, R, A
      frameNumber = number;
    }
    canvas.drawBitmap(frame, null, new Rect(0, sliceTop, bufferWidth, sliceTop + bufferHeight), null);
  }

  private void releaseFrame() {
    if (frame != null) frame.recycle();
    frame = null;
    dev.apksim.DirectBuffers.free(framePixels);
    framePixels = null;
    frameNumber = 0;
  }

  /** The view's size or attachment changed: the window of the page's frames follows it, and its on-screen slice. */
  void updateSurface() {
    if (destroyed || !view.isAttachedToWindow()) return;
    int w = view.getWidth(), h = view.getHeight();
    if (w <= 0 || h <= 0) {
      if (surface != null && firstFrame && !canvasOnly) Surfaces.placed(surface, view, 0, 0);  // nothing of it to show
      return;
    }
    computeSlice(h);
    if (surface == null) {
      if (sliceHeight <= 0) return;  // nothing of it is on screen: no window until there is
      texture = new SurfaceTexture(false);
      VideoSurfaces.attachProduced(texture, view);  // a page is its own producer: no codec is expected
      surface = new Surface(texture);
      // Set before the window is opened: its buffers are the slice's size and a page's format.
      VideoSurfaces.bufferSize(texture, w, sliceHeight);
      VideoSurfaces.format(texture, RGBX_8888);
      long opened = NativeWindows.openWindow(surface, new int[2]);
      if (opened == 0) {
        releaseSurface();
        return;
      }
      window = opened;
      handles.window = opened;
      bufferWidth = w;
      bufferHeight = sliceHeight;
      firstFrame = false;
      sentWidth = w;
      sentFullHeight = h;
      WebNative.resize(handle, w, h, density());
      sendVisible();
      WebNative.setWindow(handle, window);
    } else {
      if (w != sentWidth || h != sentFullHeight) {
        sentWidth = w;
        sentFullHeight = h;
        WebNative.resize(handle, w, h, density());
      }
      if (sliceHeight > 0 && (w != bufferWidth || sliceHeight != bufferHeight)) {
        bufferWidth = w;
        bufferHeight = sliceHeight;
        VideoSurfaces.bufferSize(texture, w, sliceHeight);
      }
      sendVisible();
      if (firstFrame && !canvasOnly) Surfaces.placed(surface, view, sliceTop, sliceHeight);
    }
    updateActive();
  }

  private void sendVisible() {
    if (sliceTop == sentTop && sliceHeight == sentHeight) return;
    sentTop = sliceTop;
    sentHeight = sliceHeight;
    WebNative.setVisible(handle, sliceTop, sliceHeight);
  }

  /**
   * The part of the view inside the window and its parents' clips: its pixels from the view's top, or none. All of a view
   * that only canvases draw: where it lies in the window says nothing about what of it is seen.
   */
  private void computeSlice(int height) {
    if (canvasOnly) {
      sliceTop = 0;
      sliceHeight = height;
      return;
    }
    Rect r = new Rect();
    int[] at = new int[2];
    // getGlobalVisibleRect does not look at visibility: a GONE or INVISIBLE view (or parent) would keep its layer where it
    // was, over a SurfaceView behind it.
    if (!view.isShown() || !view.getGlobalVisibleRect(r)) {
      sliceTop = sliceHeight = 0;
      return;
    }
    view.getLocationInWindow(at);
    int top = Math.max(0, r.top - at[1]);
    int bottom = Math.min(height, r.bottom - at[1]);
    sliceTop = top;
    sliceHeight = Math.max(0, bottom - top);
  }

  /** What the view draws for the frames' layer: its hole, and the layer's place at the slice. */
  void drawn(Canvas canvas) {
    if (surface != null && firstFrame && dev.apksim.WindowLayers.composing()) Surfaces.drawn(surface, view, canvas, sliceTop, sliceHeight);
  }

  /** The view is on a window: its slice follows a parent's scroll, which does not redraw the view. */
  void attached() {
    activityGone = false;
    watchActivity();
    if (observer != null) return;
    observer = view.getViewTreeObserver();
    // Before any window exists too: a view that was off screen when it first drew gets its window when a parent scrolls it
    // in, and a parent's scroll does not redraw it. updateSurface checks attachment, size and slice itself.
    preDraw = () -> {
      updateSurface();
      return true;
    };
    scrolled = this::updateSurface;
    observer.addOnPreDrawListener(preDraw);
    observer.addOnScrollChangedListener(scrolled);
  }

  private void stopObserving() {
    if (observer != null) {
      if (observer.isAlive()) {
        observer.removeOnPreDrawListener(preDraw);
        observer.removeOnScrollChangedListener(scrolled);
      }
      observer = null;
    }
  }

  /** The view's size, before it has a window. */
  void resized(int w, int h) {
    if (!destroyed && surface == null) WebNative.resize(handle, w, h, density());
    updateSurface();
  }

  void detached() {
    stopObserving();
    releaseSurface();
    // Where it is attached next may draw it otherwise.
    inWindow = false;
    canvasOnly(false);
    updateActive();
    if (activityGone) reclaimWhenFree();
  }

  /** The pages of each activity, so that the activity's end frees those that were not destroyed (a view removed and left). */
  private static final Map<android.app.Activity, List<java.lang.ref.WeakReference<WebPage>>> BY_ACTIVITY =
      new java.util.WeakHashMap<>();
  private static boolean watching;
  /** Pages of an activity that restarted for a configuration change: those the new activity did not take are freed once it resumed. */
  private static final List<java.lang.ref.WeakReference<WebPage>> AFTER_RESTART = new ArrayList<>();
  private boolean activityGone;
  private boolean reclaimed;
  private android.app.Activity watched;

  /** Freed by the end of its activity, not by the app's destroy(): the view made a new page when it is attached again. */
  boolean reclaimed() {
    return reclaimed;
  }

  /**
   * A WebView's WKWebView, window and WebContent process are native memory that the garbage collector does not count:
   * one that left its window without destroy() is freed when its activity is destroyed, if then (a moment later, once the
   * activity has taken its views down) it is not attached to a window. Not one that is in the layout of an activity that
   * lives, its root that activity's DecorView (a covered activity restarted for a configuration change is resumed but gets no window until it is shown:
   * the page is kept and registered with that activity). Not when the activity only restarts for a configuration change
   * either: apps keep a WebView across one and add it to the new activity's layout; those still not attached once the next
   * activity has resumed are freed. A page freed that way and attached again gets a native page again, which loads where
   * the old one was ({@link #inheritFrom}): the Java object lives on as a device's does after its activity.
   */
  private void watchActivity() {
    watchActivity(activityOf(view));
  }

  /** The activity a view is in: its window's (a layout that has no window yet included), else the one it was made with. */
  private static android.app.Activity activityOf(android.view.View v) {
    android.app.Activity a = activityOfRoot(v.getRootView());
    return a != null ? a : activity(v.getContext());
  }

  /**
   * The activity whose window a root view is, as TestActivities.activityOf has it: a DecorView's own context is a
   * DecorContext, not the activity, so its window's is asked; another root (a popup, a view added to the window manager)
   * has its own.
   */
  private static android.app.Activity activityOfRoot(android.view.View root) {
    return activity(root instanceof com.android.internal.policy.DecorView d
        ? org.robolectric.util.ReflectionHelpers.<android.view.Window>getField(d, "mWindow").getContext() : root.getContext());
  }

  private static android.app.Activity activity(android.content.Context c) {
    while (c instanceof android.content.ContextWrapper w && !(c instanceof android.app.Activity)) c = w.getBaseContext();
    return c instanceof android.app.Activity a ? a : null;
  }

  private void watchActivity(android.app.Activity activity) {
    if (activity == null || activity == watched) return;
    synchronized (BY_ACTIVITY) {
      if (watched != null) {
        List<java.lang.ref.WeakReference<WebPage>> old = BY_ACTIVITY.get(watched);
        if (old != null) old.removeIf(r -> r.get() == this || r.get() == null);
      }
      watched = activity;
      BY_ACTIVITY.computeIfAbsent(activity, k -> new ArrayList<>()).add(new java.lang.ref.WeakReference<>(this));
      if (!watching && view.getContext().getApplicationContext() instanceof android.app.Application app) {
        watching = true;
        app.registerActivityLifecycleCallbacks(new android.app.Application.ActivityLifecycleCallbacks() {
          @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle b) {}
          @Override public void onActivityStarted(android.app.Activity a) {}
          @Override
          public void onActivityResumed(android.app.Activity a) {
            List<java.lang.ref.WeakReference<WebPage>> restarted;
            synchronized (BY_ACTIVITY) {
              restarted = new ArrayList<>(AFTER_RESTART);
              AFTER_RESTART.clear();
            }
            if (restarted.isEmpty()) return;
            // Twice: the window of the activity that resumed is added after its callbacks, and a kept view is in it by then.
            WebHost.main().post(() -> WebHost.main().post(() -> {
              for (java.lang.ref.WeakReference<WebPage> r : restarted) {
                WebPage p = r.get();
                if (p != null) p.reclaimIfDetached();
              }
            }));
          }
          @Override public void onActivityPaused(android.app.Activity a) {}
          @Override public void onActivityStopped(android.app.Activity a) {}
          @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle b) {}

          @Override
          public void onActivityDestroyed(android.app.Activity a) {
            List<java.lang.ref.WeakReference<WebPage>> pages;
            synchronized (BY_ACTIVITY) {
              pages = BY_ACTIVITY.remove(a);
            }
            if (pages == null) return;
            for (java.lang.ref.WeakReference<WebPage> r : pages) {
              WebPage p = r.get();
              if (p == null) continue;
              p.watched = null;
              if (!a.isChangingConfigurations()) p.reclaimWhenFree();
              else synchronized (BY_ACTIVITY) { AFTER_RESTART.add(r); }
            }
          }
        });
      }
    }
  }

  /** After the current message: the activity's end has taken its views down by then, and a kept view has been put elsewhere. */
  private void reclaimWhenFree() {
    activityGone = true;
    WebHost.main().post(this::reclaimIfDetached);
  }

  /** Not on a window (a view left in the layout of a finished activity is not: its decor view went): freed, to be made again if it is attached. */
  private void reclaimIfDetached() {
    if (destroyed || view.isAttachedToWindow()) return;
    // In a layout of a live activity: a covered one restarted without a window yet. The page stays, with that activity.
    if (view.getRootView() instanceof com.android.internal.policy.DecorView decor) {
      android.app.Activity a = activityOfRoot(decor);
      if (a != null && !a.isDestroyed() && !a.isFinishing()) {
        watchActivity(a);
        return;
      }
    }
    destroy();
    reclaimed = true;
  }

  private void releaseSurface() {
    if (surface == null) return;
    WebNative.setWindow(handle, 0);
    VideoSurfaces.detach(texture);
    Surfaces.abandonTexture(texture);
    surface.release();
    if (window != 0) NativeWindows.closeWindow(window);
    window = 0;
    handles.window = 0;
    surface = null;
    texture = null;
    bufferWidth = bufferHeight = 0;
    sentTop = sentHeight = -1;
    firstFrame = false;
    releaseFrame();
  }

  void windowVisibility(boolean visible) {
    windowVisible = visible;
    updateActive();
  }

  void paused(boolean on) {
    paused = on;
    updateActive();
  }

  /** Frames are taken only while the page can be seen. */
  void updateActive() {
    boolean on = !destroyed && surface != null && view.isAttachedToWindow() && view.isShown() && windowVisible && !paused;
    if (on == active) return;
    active = on;
    WebNative.setActive(handle, on);
  }

  void destroy() {
    reclaimed = false;  // the app's own destroy() ends it for good, a freed page's too
    if (destroyed) return;
    stopObserving();
    releaseSurface();
    destroyed = true;
    active = false;
    evaluations.clear();
    cleanable.clean();
  }

  // ---------------------------------------------------------------- Android's own types for what happened

  /** NSURLError's code as WebViewClient's ERROR_*. */
  private static int androidError(int code) {
    if (code == -1003 || code == -1009) return WebViewClient.ERROR_HOST_LOOKUP;
    if (code == -1001) return WebViewClient.ERROR_TIMEOUT;
    if (code == -1004) return WebViewClient.ERROR_CONNECT;
    if (code == -1002) return WebViewClient.ERROR_UNSUPPORTED_SCHEME;
    if (code == -1100) return WebViewClient.ERROR_FILE_NOT_FOUND;
    if (code <= -1200 && code >= -1206) return WebViewClient.ERROR_FAILED_SSL_HANDSHAKE;
    return WebViewClient.ERROR_UNKNOWN;
  }

  /** The text a device's WebView gives for the same failure (Chromium's net error). */
  private static String description(int code, String native_) {
    if (code == -1003) return "net::ERR_NAME_NOT_RESOLVED";
    if (code == -1009) return "net::ERR_INTERNET_DISCONNECTED";
    if (code == -1001) return "net::ERR_TIMED_OUT";
    if (code == -1004) return "net::ERR_CONNECTION_REFUSED";
    if (code == -1002) return "net::ERR_UNKNOWN_URL_SCHEME";
    if (code == -1100) return "net::ERR_FILE_NOT_FOUND";
    if (code <= -1200 && code >= -1206) return "net::ERR_SSL_PROTOCOL_ERROR";
    return native_;
  }

  private static final class Request implements WebResourceRequest {
    private final Uri url;
    private final boolean mainFrame;
    private final boolean gesture;
    private final String method;

    Request(Uri url, boolean mainFrame, boolean gesture, String method) {
      this.url = url;
      this.mainFrame = mainFrame;
      this.gesture = gesture;
      this.method = method == null ? "GET" : method;
    }

    @Override public Uri getUrl() { return url; }
    @Override public boolean isForMainFrame() { return mainFrame; }
    @Override public boolean isRedirect() { return false; }
    @Override public boolean hasGesture() { return gesture; }
    @Override public String getMethod() { return method; }
    @Override public Map<String, String> getRequestHeaders() { return Collections.emptyMap(); }
  }

  private static final class LoadError extends WebResourceError {
    private final int code;
    private final String description;

    LoadError(int code, String description) {
      this.code = code;
      this.description = description;
    }

    @Override public int getErrorCode() { return code; }
    @Override public CharSequence getDescription() { return description; }
    public Object $$robo$getData() { return Robo.data(WebResourceError.class, this); }
  }

  private static final class Gone extends RenderProcessGoneDetail {
    private final boolean crashed;

    Gone(boolean crashed) {
      this.crashed = crashed;
    }

    @Override public boolean didCrash() { return crashed; }
    @Override public int rendererPriorityAtExit() { return WebView.RENDERER_PRIORITY_IMPORTANT; }
    public Object $$robo$getData() { return Robo.data(RenderProcessGoneDetail.class, this); }
  }
}
