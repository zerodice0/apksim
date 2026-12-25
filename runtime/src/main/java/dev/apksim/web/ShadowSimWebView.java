package dev.apksim.web;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import dev.apksim.KnownGaps;
import java.util.LinkedHashMap;
import java.util.Map;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.fakes.RoboWebSettings;
import org.robolectric.shadows.ShadowWebView;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Reflector;

/**
 * A WebView that shows a real page on the Mac, with WebKit's WKWebView behind it (docs/internals/webview.md). Each view
 * gets a {@link WebPage} when it first loads something or attaches; its frames are a layer of the window under a hole
 * the view punches, as a SurfaceView's are. Where there is no WebKit (Linux, a test run, the library not loading) the
 * view stays Robolectric's stand-in, and says once that pages do not load, as it always did ({@link KnownGaps}).
 *
 * <p>A WebView's own View methods (measuring, layout, drawing, touch, keys) go to the framework's WebViewProvider, which
 * here is a proxy that does nothing: a view laid out by it has no size and takes no input. In the real case the shadow
 * answers them as an ordinary View would, and the page's own behaviour is {@link WebPage} and {@link WebInput}.
 */
@Implements(WebView.class)
public class ShadowSimWebView extends ShadowWebView {
  @RealObject private WebView real;

  /** Decided at the first call: WebKit's page, or Robolectric's stand-in, for the life of the view. */
  private Boolean webKit;
  private WebPage page;
  private WebInput input;
  private int background = Color.WHITE;
  // What the app set before its page exists.
  private WebViewClient client;
  private WebChromeClient chrome;
  private DownloadListener downloads;
  private final Map<String, Object> interfaces = new LinkedHashMap<>();

  private boolean webKit() {
    if (webKit == null) {
      webKit = WebHost.available();
      // A device's user agent, which is what the settings answer until the app sets one.
      if (webKit) RoboWebSettings.setDefaultUserAgentOverride(WebHost.defaultUserAgent());
    }
    return webKit;
  }

  private WebPage page() {
    return page(false);
  }

  /**
   * The page for a call that is not a load (evaluate, reload, the keyboard's connection): the page there is, made if there
   * is none yet, but null for one freed with its activity. A freed page that is attached again is made again, with its last
   * load, when it attaches; a call to one that is not attached does nothing, as on a device after its activity.
   */
  private WebPage pageForCall() {
    return page != null && page.reclaimed() ? null : page();
  }

  /** The page, made when there is none; {@code revive}: one freed with its activity is made again, with its last load. */
  private WebPage page(boolean revive) {
    if (page == null || page.reclaimed()) {
      WebPage old = page;
      WebPage p = new WebPage(real, this);
      input = new WebInput(p, real);
      p.setClient(client);
      p.setChrome(chrome);
      p.setDownloadListener(downloads);
      for (Map.Entry<String, Object> e : interfaces.entrySet()) p.addInterface(e.getValue(), e.getKey());
      page = p;
      p.setWrap(wrapHeight && !tooSmall);
      if (old != null && revive) p.inheritFrom(old);
      // A load or call on a view that is on a window already (the page is made late): it follows its slice from now on.
      if (real.isAttachedToWindow()) {
        p.attached();
        p.updateSurface();
      }
      real.setWillNotDraw(false);  // a ViewGroup does not draw by itself
      real.setFocusable(true);
      // A device's WebView draws no default focus highlight; View's would lay 12% black over the page, out of touch mode.
      real.setDefaultFocusHighlightEnabled(false);
      real.setFocusableInTouchMode(true);
    }
    return page;
  }

  /** The page, once there is one that is not destroyed. */
  private WebPage live() {
    WebPage p = page;
    return p != null && !p.destroyed() ? p : null;
  }

  WebSettings settings() {
    return super.getSettings();
  }

  private WebViewReflector provider() {
    return Reflector.reflector(WebViewReflector.class, real);
  }

  private static void gap(String what, String call) {
    if (what == null || what.isEmpty() || what.startsWith("about:") || what.startsWith("javascript:")) return;
    KnownGaps.used("webview", "WebView." + call);
  }

  // ---------------------------------------------------------------- loading

  /** A script URL is a call on the page there is (a freed page: nothing), not a load that makes one; no URL is nothing. */
  private void loadUrlOn(String url, Map<String, String> headers) {
    if (url == null) return;
    boolean load = !url.regionMatches(true, 0, "javascript:", 0, 11);
    WebPage p = load ? page() : pageForCall();
    if (p != null) p.loadUrl(url, headers);
  }

  @Implementation
  @Override
  protected void loadUrl(String url) {
    if (webKit()) {
      loadUrlOn(url, null);
    } else {
      gap(url, "loadUrl");
      super.loadUrl(url);
    }
  }

  @Implementation
  @Override
  protected void loadUrl(String url, Map<String, String> headers) {
    if (webKit()) {
      loadUrlOn(url, headers);
    } else {
      gap(url, "loadUrl");
      super.loadUrl(url, headers);
    }
  }

  @Implementation
  @Override
  protected void loadData(String data, String mimeType, String encoding) {
    if (webKit()) {
      page().loadData(data, mimeType, encoding);
    } else {
      gap(data, "loadData");
      super.loadData(data, mimeType, encoding);
    }
  }

  @Implementation
  @Override
  protected void loadDataWithBaseURL(String baseUrl, String data, String mimeType, String encoding, String historyUrl) {
    if (webKit()) {
      page().loadDataWithBaseUrl(baseUrl, data, mimeType, encoding, historyUrl);
    } else {
      gap(data, "loadDataWithBaseURL");
      super.loadDataWithBaseURL(baseUrl, data, mimeType, encoding, historyUrl);
    }
  }

  /** Robolectric has none: the framework's own goes on to its provider, a proxy that does nothing. */
  @Implementation
  protected void postUrl(String url, byte[] postData) {
    if (webKit()) {
      page().postUrl(url, postData);
    } else {
      gap(url, "postUrl");
      provider().postUrl(url, postData);
    }
  }

  @Implementation
  @Override
  protected void reload() {
    super.reload();
    if (webKit()) {
      WebPage p = pageForCall();
      if (p != null) p.reload();
    }
  }

  @Implementation
  protected void stopLoading() {
    if (!webKit()) provider().stopLoading();
    else if (live() != null) page.stop();
  }

  @Implementation
  @Override
  protected boolean canGoBack() {
    return webKit() ? live() != null && page.canGoBack() : super.canGoBack();
  }

  @Implementation
  @Override
  protected boolean canGoForward() {
    return webKit() ? live() != null && page.canGoForward() : super.canGoForward();
  }

  @Implementation
  protected boolean canGoBackOrForward(int steps) {
    return webKit() ? live() != null && page.canGoBackOrForward(steps) : provider().canGoBackOrForward(steps);
  }

  @Implementation
  @Override
  protected void goBack() {
    if (webKit()) {
      if (live() != null) page.go(-1);
    } else {
      super.goBack();
    }
  }

  @Implementation
  @Override
  protected void goForward() {
    if (webKit()) {
      if (live() != null) page.go(1);
    } else {
      super.goForward();
    }
  }

  @Implementation
  @Override
  protected void goBackOrForward(int steps) {
    if (webKit()) {
      if (live() != null) page.go(steps);
    } else {
      super.goBackOrForward(steps);
    }
  }

  @Implementation
  @Override
  protected WebBackForwardList copyBackForwardList() {
    return webKit() ? page == null ? new WebHistory(java.util.List.of(), -1) : page.history() : super.copyBackForwardList();
  }

  // ---------------------------------------------------------------- what the page knows

  @Implementation
  @Override
  protected String getUrl() {
    return webKit() ? page == null ? null : page.url() : super.getUrl();
  }

  @Implementation
  @Override
  protected String getOriginalUrl() {
    return webKit() ? page == null ? null : page.originalUrl() : super.getOriginalUrl();
  }

  @Implementation
  @Override
  protected String getTitle() {
    return webKit() ? page == null ? null : page.title() : super.getTitle();
  }

  @Implementation
  protected int getProgress() {
    return webKit() ? page == null ? 0 : page.progress() : provider().getProgress();
  }

  @Implementation
  protected int getContentHeight() {
    return webKit() ? page == null ? 0 : page.contentHeight() : provider().getContentHeight();
  }

  @Implementation
  protected int getContentWidth() {
    return webKit() ? page == null ? 0 : page.contentWidth() : provider().getContentWidth();
  }

  @Implementation
  @Override
  protected WebSettings getSettings() {
    webKit();  // the user agent the settings answer is a device's from the first look at them
    return super.getSettings();
  }

  // ---------------------------------------------------------------- JavaScript

  @Implementation
  @Override
  protected void evaluateJavascript(String script, ValueCallback<String> resultCallback) {
    super.evaluateJavascript(script, resultCallback);
    if (webKit()) {
      WebPage p = pageForCall();
      if (p != null) p.evaluate(script, resultCallback);
    }
  }

  @Implementation
  @Override
  protected void addJavascriptInterface(Object object, String name) {
    super.addJavascriptInterface(object, name);
    if (!webKit() || object == null || name == null) return;
    interfaces.put(name, object);
    if (page != null) page.addInterface(object, name);
  }

  @Implementation
  @Override
  protected void removeJavascriptInterface(String name) {
    super.removeJavascriptInterface(name);
    if (!webKit()) return;
    interfaces.remove(name);
    if (page != null) page.removeInterface(name);
  }

  @Implementation
  @Override
  protected void setWebViewClient(WebViewClient c) {
    super.setWebViewClient(c);
    client = c;
    if (page != null) page.setClient(c);
  }

  @Implementation
  @Override
  protected void setWebChromeClient(WebChromeClient c) {
    super.setWebChromeClient(c);
    chrome = c;
    if (page != null) page.setChrome(c);
  }

  @Implementation
  @Override
  protected void setDownloadListener(DownloadListener l) {
    super.setDownloadListener(l);
    downloads = l;
    if (page != null) page.setDownloadListener(l);
  }

  @Implementation
  public static void setWebContentsDebuggingEnabled(boolean enabled) {
    ShadowWebView.setWebContentsDebuggingEnabled(enabled);
    if (WebHost.enabled()) WebHost.debugging(enabled);
  }

  // ---------------------------------------------------------------- lifecycle

  @Implementation
  @Override
  protected void destroy() {
    super.destroy();
    if (page != null) page.destroy();
  }

  @Implementation
  @Override
  protected void onPause() {
    super.onPause();
    if (live() != null) page.paused(true);
  }

  @Implementation
  @Override
  protected void onResume() {
    super.onResume();
    if (live() != null) page.paused(false);
  }

  @Implementation
  @Override
  protected void setBackgroundColor(int color) {
    super.setBackgroundColor(color);
    background = color;
    if (webKit()) real.invalidate();
  }

  @Implementation
  protected void onAttachedToWindow() {
    provider().onAttachedToWindow();
    if (webKit()) {
      WebPage p = page(true);
      p.attached();
      p.updateSurface();
    }
  }

  @Implementation
  protected void onDetachedFromWindowInternal() {
    if (page != null) page.detached();
    provider().onDetachedFromWindowInternal();
  }

  @Implementation
  protected void onConfigurationChanged(android.content.res.Configuration config) {
    provider().onConfigurationChanged(config);
    if (live() != null) page.appearance();
  }

  @Implementation
  protected void onVisibilityChanged(View changedView, int visibility) {
    provider().onVisibilityChanged(changedView, visibility);
    if (live() != null) {
      page.updateActive();
      page.updateSurface();  // a hidden page's layer leaves the screen, a shown one comes back
    }
  }

  @Implementation
  protected void onWindowVisibilityChanged(int visibility) {
    provider().onWindowVisibilityChanged(visibility);
    if (live() != null) page.windowVisibility(visibility == View.VISIBLE);
  }

  // ---------------------------------------------------------------- measuring, layout and drawing

  /** The last height spec was not EXACTLY: the view is as tall as its page, so a change of the page's height is a layout. */
  private boolean wrapHeight;
  /** AT_MOST capped the page's height: the view is as tall as the cap and the page scrolls inside it, as a fixed height does. */
  private boolean tooSmall;

  /**
   * As a View, except the height of a view that is not given one: a device's WebView is as tall as its page (CSS height
   * times density), up to what AT_MOST allows, or without limit for UNSPECIFIED (a WebView in a scroll view). Until the
   * page's size is known that is 0; the page still loads, and its size arriving asks for a new layout.
   */
  @Implementation
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
    if (!webKit()) {
      provider().onMeasure(widthMeasureSpec, heightMeasureSpec);
      return;
    }
    ViewReflector view = Reflector.reflector(ViewReflector.class, real);
    view.onMeasure(widthMeasureSpec, heightMeasureSpec);
    int mode = View.MeasureSpec.getMode(heightMeasureSpec);
    wrapHeight = mode != View.MeasureSpec.EXACTLY;
    tooSmall = false;
    if (!wrapHeight) return;
    int content = live() == null ? 0 : (int) Math.ceil(page.contentHeight() * real.getResources().getDisplayMetrics().density);
    int cap = View.MeasureSpec.getSize(heightMeasureSpec);
    tooSmall = mode == View.MeasureSpec.AT_MOST && content > cap;
    int height = mode == View.MeasureSpec.AT_MOST ? Math.min(content, cap) : content;
    view.setMeasuredDimension(real.getMeasuredWidthAndState(), tooSmall ? height | View.MEASURED_STATE_TOO_SMALL : height);
  }

  /** The page's height changed (WebPage). */
  void contentHeightChanged() {
    if (wrapHeight) real.requestLayout();
  }

  @Implementation
  protected boolean setFrame(int left, int top, int right, int bottom) {
    if (!webKit()) return provider().setFrame(left, top, right, bottom);
    // The measure that led to this layout is settled: native code is told once what the page's layout height does, which is
    // the page's own (wrap) unless a cap or an exact height gives the viewport a height of its own. Before the frame,
    // whose onSizeChanged sends the new size: a viewport that is about to be fixed must not first be sized as a wrap one.
    if (live() != null) page.setWrap(wrapHeight && !tooSmall);
    return Reflector.reflector(ViewReflector.class, real).setFrame(left, top, right, bottom);
  }

  @Implementation
  protected void onSizeChanged(int w, int h, int oldw, int oldh) {
    provider().onSizeChanged(w, h, oldw, oldh);
    if (live() != null) page.resized(w, h);
  }

  @Implementation
  protected WindowInsets onApplyWindowInsets(WindowInsets insets) {
    return webKit() ? Reflector.reflector(ViewReflector.class, real).onApplyWindowInsets(insets) : provider().onApplyWindowInsets(insets);
  }

  /**
   * The page's background until its first frame is in the window, then the hole the frames show through; into a Bitmap
   * canvas, the background and the latest frame. (A WebView has no draw() of its own to take over, as SurfaceView does:
   * this runs inside the view's.)
   */
  @Implementation
  protected void onDraw(Canvas canvas) {
    if (!webKit()) {
      provider().onDraw(canvas);
      return;
    }
    WebPage p = live();
    boolean bitmap = p != null && p.drawsIntoBitmap(canvas);
    if (p != null) p.updateSurface();
    if (p == null || bitmap || !p.firstFrame()) canvas.drawColor(background);
    if (bitmap) p.paint(canvas);
    else if (p != null) p.drawn(canvas);
  }

  @Implementation
  protected int computeVerticalScrollRange() {
    if (!webKit()) return provider().computeVerticalScrollRange();
    return Math.max(real.getHeight(), live() == null ? 0 : (int) Math.round(page.contentHeight() * real.getResources().getDisplayMetrics().density));
  }

  @Implementation
  protected int computeVerticalScrollOffset() {
    if (!webKit()) return provider().computeVerticalScrollOffset();
    return live() == null ? 0 : (int) Math.round(page.scrollY() * real.getResources().getDisplayMetrics().density);
  }

  @Implementation
  protected int computeVerticalScrollExtent() {
    return webKit() ? real.getHeight() : provider().computeVerticalScrollExtent();
  }

  @Implementation
  protected int computeHorizontalScrollRange() {
    if (!webKit()) return provider().computeHorizontalScrollRange();
    return Math.max(real.getWidth(), live() == null ? 0 : (int) Math.round(page.contentWidth() * real.getResources().getDisplayMetrics().density));
  }

  @Implementation
  protected int computeHorizontalScrollOffset() {
    if (!webKit()) return provider().computeHorizontalScrollOffset();
    return live() == null ? 0 : (int) Math.round(page.scrollX() * real.getResources().getDisplayMetrics().density);
  }

  // ---------------------------------------------------------------- input and focus

  // Not named onTouchEvent: ShadowView has one that returns void.
  @Implementation(methodName = "onTouchEvent")
  protected boolean touch(MotionEvent event) {
    if (!webKit()) return provider().onTouchEvent(event);
    return live() != null && input.touch(event);
  }

  @Implementation
  protected boolean onGenericMotionEvent(MotionEvent event) {
    if (!webKit()) return provider().onGenericMotionEvent(event);
    return live() != null && input.generic(event);
  }

  @Implementation
  protected boolean dispatchKeyEvent(KeyEvent event) {
    if (!webKit()) return provider().dispatchKeyEvent(event);
    if (live() != null && real.isFocused() && input.key(event)) return true;
    return Reflector.reflector(ViewGroupReflector.class, real).dispatchKeyEvent(event);
  }

  @Implementation
  protected InputConnection onCreateInputConnection(EditorInfo outAttrs) {
    if (!webKit()) return provider().onCreateInputConnection(outAttrs);
    WebPage p = pageForCall();
    return p == null || p.destroyed() ? null : input.connection(outAttrs);
  }

  /** Whether the page's focus is in a password input (a recording leaves what is typed there out). */
  public boolean passwordFocused() {
    return webKit() && live() != null && page.password();
  }

  @Implementation
  protected boolean onCheckIsTextEditor() {
    return webKit() ? live() != null && page.editable() : provider().onCheckIsTextEditor();
  }

  @Implementation
  protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
    if (webKit()) Reflector.reflector(ViewReflector.class, real).onFocusChanged(gainFocus, direction, previouslyFocusedRect);
    else provider().onFocusChanged(gainFocus, direction, previouslyFocusedRect);
  }

  @Implementation
  public boolean requestFocus(int direction, Rect previouslyFocusedRect) {
    return webKit() ? Reflector.reflector(ViewGroupReflector.class, real).requestFocus(direction, previouslyFocusedRect)
        : provider().requestFocus(direction, previouslyFocusedRect);
  }

  @Implementation
  public android.os.Handler getHandler() {
    return webKit() ? Reflector.reflector(ViewReflector.class, real).getHandler() : provider().getHandler();
  }

  @Implementation
  public View findFocus() {
    return webKit() ? Reflector.reflector(ViewGroupReflector.class, real).findFocus() : provider().findFocus();
  }

  // ---------------------------------------------------------------- the framework's own methods, past the provider

  /** WebView's own methods, which go to the provider (a proxy that does nothing here). */
  @ForType(WebView.class)
  interface WebViewReflector {
    @Direct void onConfigurationChanged(android.content.res.Configuration config);
    @Direct void postUrl(String url, byte[] postData);
    @Direct void stopLoading();
    @Direct boolean canGoBackOrForward(int steps);
    @Direct int getProgress();
    @Direct int getContentHeight();
    @Direct int getContentWidth();
    @Direct void onAttachedToWindow();
    @Direct void onDetachedFromWindowInternal();
    @Direct void onVisibilityChanged(View changedView, int visibility);
    @Direct void onWindowVisibilityChanged(int visibility);
    @Direct void onMeasure(int widthMeasureSpec, int heightMeasureSpec);
    @Direct boolean setFrame(int left, int top, int right, int bottom);
    @Direct void onSizeChanged(int w, int h, int oldw, int oldh);
    @Direct WindowInsets onApplyWindowInsets(WindowInsets insets);
    @Direct void onDraw(Canvas canvas);
    @Direct int computeVerticalScrollRange();
    @Direct int computeVerticalScrollOffset();
    @Direct int computeVerticalScrollExtent();
    @Direct int computeHorizontalScrollRange();
    @Direct int computeHorizontalScrollOffset();
    @Direct boolean onTouchEvent(MotionEvent event);
    @Direct boolean onGenericMotionEvent(MotionEvent event);
    @Direct boolean dispatchKeyEvent(KeyEvent event);
    @Direct InputConnection onCreateInputConnection(EditorInfo outAttrs);
    @Direct boolean onCheckIsTextEditor();
    @Direct void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect);
    @Direct boolean requestFocus(int direction, Rect previouslyFocusedRect);
    @Direct View findFocus();
    @Direct android.os.Handler getHandler();
  }

  /** What a plain View does, which WebView's overrides replace with the provider's. */
  @ForType(View.class)
  interface ViewReflector {
    void setMeasuredDimension(int measuredWidth, int measuredHeight);
    @Direct void onMeasure(int widthMeasureSpec, int heightMeasureSpec);
    @Direct boolean setFrame(int left, int top, int right, int bottom);
    @Direct WindowInsets onApplyWindowInsets(WindowInsets insets);
    @Direct void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect);
    @Direct android.os.Handler getHandler();
  }

  @ForType(ViewGroup.class)
  interface ViewGroupReflector {
    @Direct boolean dispatchKeyEvent(KeyEvent event);
    @Direct boolean requestFocus(int direction, Rect previouslyFocusedRect);
    @Direct View findFocus();
  }
}
