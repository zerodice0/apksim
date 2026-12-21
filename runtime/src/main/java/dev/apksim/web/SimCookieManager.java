package dev.apksim.web;

import android.webkit.RoboCookieManager;
import android.webkit.ValueCallback;
import dev.apksim.web.WebCookies.Cookie;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CookieManager over WebKit's cookie store, where WebViews are WebKit's ({@link WebHost#enabled()}); elsewhere
 * Robolectric's in-memory store ({@link RoboCookieManager}), unchanged, in a new instance for each test
 * ({@link ShadowSimCookieManager#reset}, called by SimRunner).
 *
 * <p>Until WebKit is loaded (the app's first WebView) this is Robolectric's store, and what the app sets is queued for
 * WebKit ({@link WebHost}). From then on getCookie answers from the last list WebKit reported (every cookie with its
 * name, value, domain, host-only or not, path, Secure and expiry), matched against the URL as RFC 6265 says, with the
 * app's own changes since that list laid over it: a setCookie or a removal shows at once, and stays in {@code since}
 * until a list shows it (or ten seconds pass, for a cookie WebKit did not take). The list arrives after every change in
 * WebKit's store (a response, document.cookie), so pages' cookies are there without the app asking.
 *
 * <p>Everything here runs under {@link WebHost#COOKIES}, the lock the queue and its replay hold too, so that a cookie
 * set while WebKit loads goes either into the queue or to WebKit, in order.
 */
public final class SimCookieManager extends RoboCookieManager {
  private static final long UNSEEN_NANOS = 10_000_000_000L;

  private List<Cookie> webkit = List.of();
  private final Map<String, Cookie> since = new LinkedHashMap<>();

  // The three-argument setCookie is Robolectric's, which calls this one.
  @Override
  public void setCookie(String url, String value) {
    if (!WebHost.enabled()) {
      super.setCookie(url, value);
      return;
    }
    synchronized (WebHost.COOKIES) {
      String u = WebCookies.fixup(url);
      if (!WebHost.live()) super.setCookie(url, value);
      if (u == null || value == null) return;
      if (WebHost.live()) change(u, value);
      WebHost.pushCookie(u, value);
    }
  }

  /** The app's setCookie, for the model: the cookie replaces its namesake, or a removal when it is already expired. */
  private void change(String url, String header) {
    Cookie c = WebCookies.parse(url, header);
    if (c == null) return;
    since.put(c.key(), c.expired(System.currentTimeMillis()) ? c.tombstone() : c);
  }

  /** What the app and WebKit have: WebKit's list with the app's changes since over it. */
  private List<Cookie> visible() {
    Map<String, Cookie> all = new LinkedHashMap<>();
    for (Cookie c : webkit) all.put(c.key(), c);
    for (Cookie c : since.values()) {
      if (c.deleted) all.remove(c.key());
      else all.put(c.key(), c);
    }
    return new ArrayList<>(all.values());
  }

  @Override
  public String getCookie(String url) {
    if (!WebHost.enabled()) return super.getCookie(url);
    synchronized (WebHost.COOKIES) {
      return WebHost.live() ? WebCookies.header(visible(), url) : super.getCookie(url);
    }
  }

  @Override
  public String getCookie(String url, boolean privateBrowsing) {
    return getCookie(url);
  }

  @Override
  public boolean hasCookies() {
    if (!WebHost.enabled()) return super.hasCookies();
    synchronized (WebHost.COOKIES) {
      if (!WebHost.live()) return super.hasCookies();
      long now = System.currentTimeMillis();
      for (Cookie c : visible()) if (!c.expired(now)) return true;
      return false;
    }
  }

  @Override
  public boolean hasCookies(boolean privateBrowsing) {
    return hasCookies();
  }

  @Override
  public void removeAllCookies(ValueCallback<Boolean> callback) {
    removeAll(false, callback);
  }

  @Override
  public void removeAllCookie() {
    removeAll(false, null);
  }

  @Override
  public void removeSessionCookies(ValueCallback<Boolean> callback) {
    removeAll(true, callback);
  }

  @Override
  public void removeSessionCookie() {
    removeAll(true, null);
  }

  private void removeAll(boolean sessionOnly, ValueCallback<Boolean> callback) {
    if (!WebHost.enabled()) {
      if (sessionOnly) {
        if (callback != null) super.removeSessionCookies(callback);
        else super.removeSessionCookie();
      } else if (callback != null) {
        super.removeAllCookies(callback);
      } else {
        super.removeAllCookie();
      }
      return;
    }
    boolean any = false;
    synchronized (WebHost.COOKIES) {
      if (WebHost.live()) {
        // Each cookie there is is removed in the model at once; WebKit's list shows it gone later.
        for (Cookie c : visible()) {
          if (sessionOnly && !c.session()) continue;
          since.put(c.key(), c.tombstone());
          any = true;
        }
      } else if (sessionOnly) {
        if (callback != null) super.removeSessionCookies(callback);
        else super.removeSessionCookie();
        callback = null;
      } else {
        if (callback != null) super.removeAllCookies(callback);
        else super.removeAllCookie();
        callback = null;
      }
      WebHost.pushRemove(sessionOnly);
    }
    // As on a device, the answer comes later, on the looper of the caller (the main one here).
    if (callback != null) {
      ValueCallback<Boolean> done = callback;
      boolean result = any;
      WebHost.main().post(() -> done.onReceiveValue(result));
    }
  }

  private boolean accept = true;

  @Override
  public void setAcceptCookie(boolean accept) {
    super.setAcceptCookie(accept);
    if (!WebHost.enabled()) return;
    synchronized (WebHost.COOKIES) {
      this.accept = accept;
      if (WebHost.live()) WebNative.setAcceptCookie(accept);
    }
  }

  /** WebKit is loaded: what the app said about accepting cookies reaches it. Under the lock. */
  void acceptNow() {
    if (!accept) WebNative.setAcceptCookie(false);
  }

  /** WebKit is loaded now and has been given what was queued: the model starts from it. Under the lock. */
  void seed(String url, String header) {
    change(url, header);
  }

  /** WebKit's cookies, as pairs of URL and Set-Cookie header: the app's changes it shows are no longer pending. */
  private void replace(String[] pairs) {
    synchronized (WebHost.COOKIES) {
      List<Cookie> list = new ArrayList<>();
      Map<String, Cookie> byKey = new LinkedHashMap<>();
      for (int i = 0; i + 1 < pairs.length; i += 2) {
        Cookie c = WebCookies.parse(pairs[i], pairs[i + 1]);
        if (c == null || c.expired(System.currentTimeMillis())) continue;
        list.add(c);
        byKey.put(c.key(), c);
      }
      webkit = list;
      long now = System.nanoTime();
      for (Iterator<Cookie> it = since.values().iterator(); it.hasNext(); ) {
        Cookie pending = it.next();
        Cookie seen = byKey.get(pending.key());
        // A change is shown when WebKit has that value, or no longer has the removed cookie. (A removal of a cookie WebKit
        // never had is shown at once: a list made before the cookie was set and one made after it both lack it.)
        boolean shown = pending.deleted ? seen == null : seen != null && seen.value.equals(pending.value);
        if (shown || now - pending.born > UNSEEN_NANOS) it.remove();
      }
    }
  }

  static void rebuild(String[] pairs) {
    if (android.webkit.CookieManager.getInstance() instanceof SimCookieManager m) m.replace(pairs);
  }

  /** The first page: what was queued before it is what the app has set, as the model's pending changes. */
  static void live(List<String[]> queued) {
    if (android.webkit.CookieManager.getInstance() instanceof SimCookieManager m) {
      for (String[] c : queued) m.seed(c[0], c[1]);
      m.acceptNow();
    }
  }
}
