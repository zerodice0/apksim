package dev.apksim.web;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Cookies as RFC 6265 has them: a Set-Cookie header read against the URL it came for, and a cookie matched against a
 * URL, so that {@link SimCookieManager} can answer from WebKit's list without Robolectric's host comparison (which finds
 * a domain cookie only for the exact host). Kept to what a WebKit cookie and the app's setCookie carry.
 */
final class WebCookies {
  private WebCookies() {}

  private static long sequence;

  /** One cookie. {@code expires} is in epoch milliseconds, -1 for a session cookie. A tombstone stands for a removed one. */
  static final class Cookie {
    final String name;
    final String value;
    final String domain;
    final String path;
    final boolean hostOnly;
    final boolean secure;
    final long expires;
    final long created;
    final boolean deleted;
    /** When the app made this change, for the ones WebKit's list has not shown yet. */
    final long born = System.nanoTime();

    Cookie(String name, String value, String domain, String path, boolean hostOnly, boolean secure, long expires, boolean deleted) {
      this.name = name;
      this.value = value;
      this.domain = domain;
      this.path = path;
      this.hostOnly = hostOnly;
      this.secure = secure;
      this.expires = expires;
      this.deleted = deleted;
      synchronized (WebCookies.class) {
        created = sequence++;
      }
    }

    String key() {
      return name + '\0' + domain + '\0' + path;
    }

    boolean session() {
      return expires < 0;
    }

    boolean expired(long now) {
      return expires >= 0 && expires <= now;
    }

    Cookie tombstone() {
      return new Cookie(name, value, domain, path, hostOnly, secure, expires, true);
    }
  }

  /**
   * The URL as a device reads it: Chromium's WebView runs the URL of setCookie through android.net.WebAddress, which
   * gives a URL without a scheme the scheme http (so "example.com" is http://example.com/), and an address with no
   * host is no URL.
   */
  static String fixup(String url) {
    if (url == null) return null;
    String t = url.trim();
    if (t.isEmpty()) return null;
    return t.contains("://") ? t : "http://" + t;
  }

  /** {scheme, host, path} of a URL (fixed up), or null. */
  static String[] split(String url) {
    String u = fixup(url);
    if (u == null) return null;
    int i = u.indexOf("://");
    String scheme = u.substring(0, i).toLowerCase(Locale.ROOT);
    String rest = u.substring(i + 3);
    int end = -1;
    for (int k = 0; k < rest.length(); k++) {
      char c = rest.charAt(k);
      if (c == '/' || c == '?' || c == '#') {
        end = k;
        break;
      }
    }
    String authority = end < 0 ? rest : rest.substring(0, end);
    String path = end < 0 ? "/" : rest.substring(end);
    int cut = path.length();
    for (char c : new char[] {'?', '#'}) {
      int at = path.indexOf(c);
      if (at >= 0 && at < cut) cut = at;
    }
    path = path.substring(0, cut);
    if (path.isEmpty()) path = "/";
    int at = authority.lastIndexOf('@');
    String host = at >= 0 ? authority.substring(at + 1) : authority;
    int colon = host.lastIndexOf(':');
    if (colon >= 0 && !host.startsWith("[") && host.indexOf(':') == colon) host = host.substring(0, colon);
    host = host.toLowerCase(Locale.ROOT);
    return host.isEmpty() ? null : new String[] {scheme, host, path};
  }

  private static boolean isIp(String host) {
    return host.indexOf(':') >= 0 || host.matches("[0-9.]+");
  }

  static boolean domainMatches(String host, String domain) {
    return host.equals(domain) || host.endsWith("." + domain) && !isIp(host);
  }

  private static boolean pathMatches(String requestPath, String cookiePath) {
    if (requestPath.equals(cookiePath)) return true;
    return requestPath.startsWith(cookiePath) && (cookiePath.endsWith("/") || requestPath.charAt(cookiePath.length()) == '/');
  }

  /** The cookie a Set-Cookie header sets for this URL, or null when it is not accepted (a domain the host is not in, Secure over http). */
  static Cookie parse(String url, String header) {
    String[] u = split(url);
    if (u == null || header == null) return null;
    String[] parts = header.split(";");
    String pair = parts[0];
    int eq = pair.indexOf('=');
    String name = eq < 0 ? "" : pair.substring(0, eq).trim();
    String value = (eq < 0 ? pair : pair.substring(eq + 1)).trim();
    if (name.isEmpty() && value.isEmpty()) return null;
    String domain = null, path = null;
    boolean secure = false;
    long expires = -1, maxAge = Long.MIN_VALUE;
    for (int i = 1; i < parts.length; i++) {
      String a = parts[i].trim();
      int e = a.indexOf('=');
      String k = (e < 0 ? a : a.substring(0, e)).trim().toLowerCase(Locale.ROOT);
      String v = e < 0 ? "" : a.substring(e + 1).trim();
      switch (k) {
        case "domain" -> domain = v.startsWith(".") ? v.substring(1).toLowerCase(Locale.ROOT) : v.toLowerCase(Locale.ROOT);
        case "path" -> path = v.startsWith("/") ? v : null;
        case "secure" -> secure = true;
        case "expires" -> {
          long t = date(v);
          if (t != Long.MIN_VALUE) expires = t;
        }
        case "max-age" -> {
          try {
            maxAge = Long.parseLong(v);
          } catch (NumberFormatException ex) {
            // ignored, as the RFC says
          }
        }
        default -> {}
      }
    }
    if (maxAge != Long.MIN_VALUE) expires = maxAge <= 0 ? 0 : System.currentTimeMillis() + maxAge * 1000;
    boolean hostOnly = domain == null || domain.isEmpty();
    if (hostOnly) {
      domain = u[1];
    } else if (!domainMatches(u[1], domain)) {
      return null;
    }
    if (secure && !u[0].equals("https") && !u[1].equals("localhost")) return null;
    if (path == null) {
      String p = u[2];
      int last = p.lastIndexOf('/');
      path = last <= 0 ? "/" : p.substring(0, last);
    }
    return new Cookie(name, value, domain, path, hostOnly, secure, expires, false);
  }

  private static final String[] DATE_FORMATS = {"EEE, dd-MMM-yyyy HH:mm:ss zzz", "EEE, dd MMM yyyy HH:mm:ss zzz",
      "EEEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy"};

  private static long date(String s) {
    try {
      return ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
    } catch (RuntimeException e) {
      // another of the formats servers use
    }
    for (String f : DATE_FORMATS) {
      try {
        SimpleDateFormat d = new SimpleDateFormat(f, Locale.US);
        d.setTimeZone(TimeZone.getTimeZone("GMT"));
        return d.parse(s).getTime();
      } catch (ParseException | RuntimeException e) {
        // next
      }
    }
    return Long.MIN_VALUE;
  }

  /** Whether the cookie goes with a request for this URL. */
  static boolean matches(Cookie c, String[] url, long now) {
    if (c.deleted || c.expired(now)) return false;
    if (c.hostOnly ? !url[1].equals(c.domain) : !domainMatches(url[1], c.domain)) return false;
    return pathMatches(url[2], c.path) && (!c.secure || url[0].equals("https"));
  }

  /** The Cookie header's value for those of {@code cookies} that match, longer paths first, then the older; null for none. */
  static String header(List<Cookie> cookies, String url) {
    String[] u = split(url);
    if (u == null) return null;
    long now = System.currentTimeMillis();
    List<Cookie> hit = new ArrayList<>();
    for (Cookie c : cookies) if (matches(c, u, now)) hit.add(c);
    if (hit.isEmpty()) return null;
    hit.sort(Comparator.<Cookie>comparingInt(c -> -c.path.length()).thenComparingLong(c -> c.created));
    StringBuilder b = new StringBuilder();
    for (Cookie c : hit) b.append(b.length() == 0 ? "" : "; ").append(c.name.isEmpty() ? c.value : c.name + "=" + c.value);
    return b.toString();
  }
}
