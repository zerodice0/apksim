package dev.apksim.gms.signin;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.SigningInfo;
import android.content.res.Resources;
import apksim.relocated.com.google.common.net.InternetDomainName;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.net.Net;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Digital Asset Links, as a passkey or password provider checks them: whether https://RP/.well-known/assetlinks.json
 * delegates sign-in credentials to this app's package and signing certificate, and, for a password saved on a website,
 * whether the app's asset_statements name that site. The requests go through apksim's network layer as the app's own do
 * (the tap, record and replay, --network-host, conditions, offline and --no-network), with the platform's trust and not
 * the app's socket factory, as Play services is a process of its own on a device. A file is kept as long as its server
 * allows (Cache-Control max-age or Expires, on the app's clock, 8 days at most; an hour when it says nothing).
 */
final class AssetLinks {
  enum Site { LISTED, UNLISTED, UNREACHABLE }

  private static final String RELATION = "delegate_permission/common.get_login_creds";
  private static final Pattern HOST = Pattern.compile("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*");
  private static final int TIMEOUT_MILLIS = 10_000;
  private static final int MAX_BYTES = 1 << 20;
  /** The files of one check, `include` statements followed. */
  private static final int MAX_FILES = 10;
  private static final Pattern MAX_AGE = Pattern.compile("max-age\\s*=\\s*\"?([0-9]{1,10})");
  private static final long UNSAID_SECONDS = 3600;
  private static final long MOST_SECONDS = 8 * 86400;

  private record Cached(String text, long until) {}

  private final Gms gms;
  /** The files that were answered, until their server's time is over (the worker's alone). */
  private final Map<String, Cached> cache = new HashMap<>();
  private ExecutorService worker;
  /** One for all requests, made at the first (the worker's alone): the network layer keeps one wrapper a factory. */
  private SSLSocketFactory tls;

  private AssetLinks(Gms gms) {
    this.gms = gms;
  }

  static AssetLinks of(Gms gms) {
    return gms.state(AssetLinks.class, () -> new AssetLinks(gms));
  }

  /** Runs what waits for a site, in order, off the app's threads; failed answers the request if work throws. */
  synchronized void run(Runnable work, Consumer<RuntimeException> failed) {
    if (worker == null) {
      worker = Executors.newSingleThreadExecutor(task -> {
        Thread t = new Thread(task, "apksim-gms-signin");
        t.setDaemon(true);
        return t;
      });
      gms.onClose(worker::shutdownNow);
    }
    try {
      worker.execute(() -> {
        try {
          work.run();
        } catch (RuntimeException e) {
          gms.log("signin", "a request failed: " + e);
          failed.accept(e);
        }
      });
    } catch (RejectedExecutionException e) {
      gms.log("signin", "a request was dropped: " + e);
    }
  }

  /** Why rpId is no relying party ID at all, or null. */
  static String invalid(String rpId) {
    if (rpId.isEmpty()) return "rpId must not be empty.";
    if (rpId.contains("://")) return "The rpId contains a scheme.";
    // A domain name, as WebAuthn has it: not an IP address or a part of one (a last label of digits).
    return HOST.matcher(rpId).matches() && !rpId.substring(rpId.lastIndexOf('.') + 1).matches("[0-9]+")
        && InternetDomainName.isValid(rpId) ? null : "RP ID cannot be validated.";
  }

  /**
   * Whether rpId's site names the app with one of its signing certificates. Fetches: not for the main thread. What is
   * wrong is logged.
   */
  Site check(String rpId) throws GeneralSecurityException {
    String pkg = gms.app().getPackageName();
    SigningInfo signing = signing(gms);
    List<String> fingerprints = new ArrayList<>();
    for (android.content.pm.Signature signer : signing.getSigningCertificateHistory() != null
        ? signing.getSigningCertificateHistory() : signing.getApkContentsSigners()) {
      fingerprints.add(HexFormat.of().withUpperCase()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())));
    }
    String first = "https://" + rpId + "/.well-known/assetlinks.json";
    ArrayDeque<String> files = new ArrayDeque<>(List.of(first));
    boolean unreachable = false;  // one of the files: another may still name the app
    for (int read = 0; !files.isEmpty() && read < MAX_FILES; read++) {
      String file = files.remove();
      try {
        String text = fetch(file);
        if (text == null) continue;  // logged
        JSONArray statements = new JSONArray(text);
        for (int i = 0; i < statements.length(); i++) {
          JSONObject statement = statements.getJSONObject(i);
          String include = statement.optString("include");
          if (include.startsWith("https://")) files.add(include);
          if (names(statement, pkg, fingerprints)) return Site.LISTED;
        }
      } catch (IOException e) {
        gms.log("signin", "asset links not fetched: " + file + ": " + e);
        unreachable = true;
      } catch (JSONException e) {
        gms.log("signin", "asset links not read: " + file + ": " + e.getMessage());
      }
    }
    if (unreachable) return Site.UNREACHABLE;
    gms.log("signin", first + " does not give " + RELATION + " to " + pkg + " with SHA-256 "
        + String.join(" or ", fingerprints.stream().map(AssetLinks::colons).toList()));
    return Site.UNLISTED;
  }

  /** The app's signing certificates. */
  static SigningInfo signing(Gms gms) throws GeneralSecurityException {

    Application app = gms.app();
    PackageInfo info;
    try {
      info = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);  // the app's own package
    }
    android.content.pm.Signature[] signers =
        info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    if (signers == null || signers.length == 0) throw new GeneralSecurityException("the APK has no signing certificate");
    return info.signingInfo;
  }

  /**
   * Whether the app gets the passwords saved on a website ("https://HOST"): its asset_statements name the site, and the
   * site names the app. Fetches: not for the main thread. What is wrong is logged.
   */
  boolean shares(String site) {
    String host;
    try {
      host = URI.create(site).getHost();
    } catch (IllegalArgumentException e) {
      host = null;  // a hand edit of passwords.json
    }
    if (host == null || invalid(host) != null || publicSuffix(host)) return false;
    try {
      if (!declares(host)) {
        gms.log("signin", "the password saved on " + site + " is not the app's: its asset_statements do not name the site");
        return false;
      }
      return check(host) == Site.LISTED;
    } catch (GeneralSecurityException e) {
      gms.log("signin", "the password saved on " + site + " is not checked: " + e);
      return false;
    }
  }

  /**
   * Whether the manifest's asset_statements (a meta-data's string resource) include a file of the host, or state that
   * its site shares sign-in credentials, directly or in an included file.
   */
  private boolean declares(String host) {
    String statements;
    try {
      ApplicationInfo app = gms.app().getPackageManager()
          .getApplicationInfo(gms.app().getPackageName(), PackageManager.GET_META_DATA);
      int resource = app.metaData == null ? 0 : app.metaData.getInt("asset_statements");
      if (resource == 0) return false;
      statements = gms.app().getString(resource);
    } catch (PackageManager.NameNotFoundException | Resources.NotFoundException e) {
      gms.log("signin", "asset_statements not read: " + e);
      return false;
    }
    ArrayDeque<String> files = new ArrayDeque<>();
    String from = "the app's asset_statements";
    for (int read = 0; statements != null || !files.isEmpty() && read < MAX_FILES; read++) {
      try {
        if (statements == null) {
          from = files.remove();
          String file = from;
          if (host.equalsIgnoreCase(URI.create(file).getHost())) return true;
          statements = fetch(file);
          if (statements == null) continue;  // logged
        }
        JSONArray array = new JSONArray(statements);
        for (int i = 0; i < array.length(); i++) {
          JSONObject statement = array.getJSONObject(i);
          String include = statement.optString("include");
          if (include.startsWith("https://")) files.add(include);
          if (web(statement, host)) return true;
        }
      } catch (IOException e) {
        gms.log("signin", "asset links not fetched: " + from + ": " + e);
      } catch (JSONException | IllegalArgumentException e) {
        gms.log("signin", "asset links not read: " + from + ": " + e.getMessage());
      }
      statements = null;
    }
    return false;
  }

  private static boolean web(JSONObject statement, String host) throws JSONException {
    JSONObject target = statement.optJSONObject("target");
    if (target == null || !target.optString("namespace").equals("web")) return false;
    URI site = URI.create(target.optString("site"));
    return "https".equals(site.getScheme()) && host.equalsIgnoreCase(site.getHost()) && delegates(statement);
  }

  /** Whether the public suffix list (Guava's copy) has this domain name as one anyone registers under. */
  static boolean publicSuffix(String host) {
    return host.indexOf('.') < 0 || InternetDomainName.from(host).isPublicSuffix();  // the list's default rule
  }

  private static boolean delegates(JSONObject statement) throws JSONException {
    JSONArray relations = statement.optJSONArray("relation");
    for (int i = 0; relations != null && i < relations.length(); i++) {
      if (relations.getString(i).equals(RELATION)) return true;
    }
    return false;
  }

  private static boolean names(JSONObject statement, String pkg, List<String> fingerprints) throws JSONException {
    JSONObject target = statement.optJSONObject("target");
    if (target == null || !target.optString("namespace").equals("android_app")
        || !target.optString("package_name").equals(pkg) || !delegates(statement)) {
      return false;
    }
    JSONArray listed = target.optJSONArray("sha256_cert_fingerprints");
    if (listed == null) return false;
    for (int i = 0; i < listed.length(); i++) {
      if (fingerprints.contains(listed.getString(i).replace(":", "").toUpperCase(Locale.ROOT))) return true;
    }
    return false;
  }

  private static String colons(String hex) {
    return hex.replaceAll("..(?!$)", "$0:");
  }

  /**
   * The file's text, or null (logged) for an answer a verifier does not take: not 200 (redirects are not followed) or
   * not application/json. IOException: the site could not be asked.
   */
  private String fetch(String file) throws IOException {
    Cached kept = cache.get(file);
    if (kept != null && SimClock.currentTimeMillis() < kept.until()) return kept.text();
    HttpURLConnection c = (HttpURLConnection) Net.openConnection(new URL(file));
    try {
      if (c instanceof HttpsURLConnection https) {
        if (tls == null) tls = Net.platformTls();
        Net.setSSLSocketFactory(https, tls);
        // Not the app's default verifier, which may take any name: the JDK checks the certificate's name itself and asks
        // only when it fails. apksim's own, where it stands in for the server, stays.
        Net.dropAppVerifier(https);
        if (https.getHostnameVerifier() == HttpsURLConnection.getDefaultHostnameVerifier()) {
          https.setHostnameVerifier((name, session) -> false);
        }
      }
      c.setConnectTimeout(TIMEOUT_MILLIS);
      c.setReadTimeout(TIMEOUT_MILLIS);
      c.setInstanceFollowRedirects(false);
      c.setUseCaches(false);
      int code = c.getResponseCode();
      if (code >= 500) throw new IOException("HTTP " + code);
      String type = String.valueOf(c.getContentType()).split(";", 2)[0].trim();
      if (code != 200 || !type.equalsIgnoreCase("application/json")) {
        gms.log("signin", "asset links refused: " + file + " answers HTTP " + code + ", " + type);
        return null;
      }
      try (InputStream in = c.getInputStream()) {
        byte[] body = in.readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
          gms.log("signin", "asset links refused: " + file + " is over " + MAX_BYTES + " bytes");
          return null;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        long fresh = freshSeconds(c) * 1000;
        if (fresh > 0) cache.put(file, new Cached(text, SimClock.currentTimeMillis() + fresh));
        else cache.remove(file);
        return text;
      }
    } catch (GeneralSecurityException e) {
      throw new IOException(e);
    } finally {
      c.disconnect();
    }
  }

  /** How long the server lets the answer be used again. */
  private static long freshSeconds(HttpURLConnection c) {
    String control = String.valueOf(c.getHeaderField("Cache-Control")).toLowerCase(Locale.ROOT);
    if (control.contains("no-store") || control.contains("no-cache")) return 0;
    Matcher age = MAX_AGE.matcher(control);
    long seconds = UNSAID_SECONDS;
    if (age.find()) {
      seconds = Long.parseLong(age.group(1));
    } else if (c.getHeaderField("Expires") != null) {
      // One that cannot be read ("0") has passed (RFC 9111).
      long expires = c.getExpiration();
      seconds = expires == 0 ? 0 : (expires - (c.getDate() != 0 ? c.getDate() : System.currentTimeMillis())) / 1000;
    }
    return Math.max(0, Math.min(seconds, MOST_SECONDS));
  }
}
