package dev.apksim.gms.signin;

import android.content.res.Resources;
import dev.apksim.HostOs;
import dev.apksim.gms.Gms;
import dev.apksim.gms.fcm.Https;
import dev.apksim.net.Net;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * --google-account oauth: the person signs in with Google in the computer's browser, and the app gets what Google issued
 * for the web client it named: an ID token, and where it asked for access, an access token and a server auth code.
 * OpenID Connect's implicit and hybrid flows (response_type id_token, token and code), which need no client secret:
 * Google sends the browser back to a page on the loopback with them in the URL's fragment, and that page posts them
 * here. apksim never sees a password, and never exchanges the code. One sign-in the person is to answer waits at a time:
 * a new one cancels the last, so that an app can try again after its tab was closed. A closed or forgotten tab is a
 * cancel after {@link #TIMEOUT_SECONDS}. A silent one (prompt=none), which asks Google for what it gives unasked, waits
 * {@link #SILENT_TIMEOUT_SECONDS} and cancels nothing. The access tokens are kept in memory only.
 */
final class GoogleOAuth {
  static final int DEFAULT_PORT = 8642;
  private static final String PATH = "/apksim-oauth";
  private static final String AUTHORIZATION = "https://accounts.google.com/o/oauth2/v2/auth";
  private static final String KEYS_HOST = "www.googleapis.com";
  private static final String KEYS_PATH = "/oauth2/v3/certs";
  private static final int TIMEOUT_SECONDS = 300;
  static final int SILENT_TIMEOUT_SECONDS = 30;
  /** A token this close to Google's end of it is not given out again. */
  private static final int EXPIRY_MARGIN_SECONDS = 60;
  private static final String SCOPE_PREFIX = "https://www.googleapis.com/auth/userinfo.";
  private static final int MAX_REQUEST_BYTES = 64 << 10;
  /** CommonStatusCodes. */
  static final int NETWORK_ERROR = 7;
  private static final int INTERNAL_ERROR = 8;
  static final int DEVELOPER_ERROR = 10;
  /** Posts the fragment Google's redirect carries, which the browser sends to no server, back to the same address. */
  private static final String RELAY = """
      <!doctype html><meta charset="utf-8"><title>apksim sign-in</title><p id="said">Finishing the sign-in…</p>
      <script>
      const answer = location.hash.slice(1) || location.search.slice(1);
      history.replaceState(null, "", location.pathname);
      const said = document.getElementById("said");
      if (!answer) said.textContent = "Nothing to do here: start the sign-in in your app.";
      else fetch(location.pathname, {method: "POST", body: new URLSearchParams(answer)})
          .then(r => r.text()).then(t => said.textContent = t, () => said.textContent = "apksim is not running.");
      </script>
      """;

  /**
   * What one flow asks of Google. nonce, hostedDomain and loginHint: null when the app named none. scopes: beyond
   * openid, email and profile, which every flow asks. prompt: Google's parameter; null leaves it to Google, which then
   * asks only for what the person has not allowed. includeGranted: a token for what was allowed before too.
   */
  record Ask(String clientId, String nonce, String hostedDomain, String loginHint, List<String> scopes,
      boolean accessToken, boolean serverAuthCode, String prompt, boolean includeGranted) {
    /**
     * A sign-in: the ID token alone. Always the chooser: without it a browser that is signed in and has consented
     * answers with no one asked.
     */
    Ask(String clientId, String nonce, String hostedDomain, String loginHint) {
      this(clientId, nonce, hostedDomain, loginHint, List.of(), false, false, "select_account", false);
    }

    boolean silent() {
      return "none".equals(prompt);
    }
  }

  /** A flow's ID token (in account) and, with accessToken, its access token, while Google's lasts. */
  record Held(String clientId, Accounts.Account account, String accessToken, Set<String> scopes, long until) {}

  private final class Pending {
    final Ask ask;
    final String state = random();
    /** The app's nonce, or one of apksim's: the flows with an ID token require one. */
    final String nonce;
    final Consumer<Accounts.Outcome> then;
    final long seconds;
    final long deadline;
    boolean opened;  // the server thread's
    volatile boolean done;
    /** An answer with this sign-in's state is being checked: the time limit no longer ends it. */
    volatile boolean answered;

    Pending(Ask ask, Consumer<Accounts.Outcome> then) {
      this.ask = ask;
      this.nonce = ask.nonce() == null || ask.nonce().isEmpty() ? random() : ask.nonce();
      this.then = then;
      String timeout = System.getProperty("apksim.googleOAuthTimeout");
      long limit = ask.silent() ? SILENT_TIMEOUT_SECONDS : TIMEOUT_SECONDS;
      seconds = timeout != null && timeout.matches("[0-9]{1,5}") ? Math.min(limit, Integer.parseInt(timeout)) : limit;
      deadline = System.nanoTime() + seconds * 1_000_000_000L;
    }

    /** Gives the sign-in its answer, on the main thread, once: false when it already had one. */
    boolean finish(Accounts.Outcome outcome) {
      synchronized (GoogleOAuth.this) {
        if (done) return false;
        done = true;
        waiting.remove(state);
      }
      gms.onMain(() -> then.accept(outcome));
      return true;
    }
  }

  private final Gms gms;
  /** The flows the loopback waits for, by their state. */
  private final Map<String, Pending> waiting = new LinkedHashMap<>();
  private boolean serving;
  /** The newest first. */
  private final List<Held> held = new ArrayList<>();

  private GoogleOAuth(Gms gms) {
    this.gms = gms;
  }

  static GoogleOAuth of(Gms gms) {
    return gms.state(GoogleOAuth.class, () -> {
      GoogleOAuth oauth = new GoogleOAuth(gms);
      gms.onClose(oauth::close);
      return oauth;
    });
  }

  /**
   * The web client a request is for: the one it names, else the one the app last named, else its
   * default_web_client_id string (google-services' name for it). null: none, so there is nothing to ask Google as.
   */
  String clientId(String named) {
    if (named != null && !named.isEmpty()) return named;
    String last = Accounts.of(gms).remembered(Accounts.CLIENT);
    if (last != null) return last;
    Resources resources = gms.app().getResources();
    int id = resources.getIdentifier("default_web_client_id", "string", gms.app().getPackageName());
    String own = id == 0 ? "" : resources.getString(id);
    return own.isEmpty() ? null : own;
  }

  /**
   * The newest live token Google gave this client for the account that covers scopes: with accessToken an access token,
   * else one with just the ID token. null: the browser has to be asked.
   */
  synchronized Held held(String clientId, String email, Collection<String> scopes, boolean accessToken) {
    held.removeIf(t -> t.until() <= System.currentTimeMillis());
    for (Held t : held) {
      if (t.clientId().equals(clientId) && t.account().email().equalsIgnoreCase(email)
          && (!accessToken || t.accessToken() != null && covers(t.scopes(), scopes))) return t;
    }
    return null;
  }

  /** clearToken. */
  synchronized void forget(String token) {
    held.removeIf(t -> token.equals(t.accessToken()) || token.equals(t.account().google().idToken()));
  }

  /** revokeAccess. */
  synchronized void forgetAll() {
    held.clear();
  }

  /** Whether granted has scope: Google names email and profile by their userinfo URLs too. */
  static boolean has(Collection<String> granted, String scope) {
    if (granted.contains(scope)) return true;
    if (scope.equals("email") || scope.equals("profile")) return granted.contains(SCOPE_PREFIX + scope);
    return scope.startsWith(SCOPE_PREFIX) && granted.contains(scope.substring(SCOPE_PREFIX.length()));
  }

  static boolean covers(Collection<String> granted, Collection<String> scopes) {
    for (String scope : scopes) {
      if (!has(granted, scope)) return false;
    }
    return true;
  }

  /** The checks' fake Google (APKSIM_GOOGLE_OAUTH_TEST), or null: then everything a sign-in trusts is Google's. */
  static String testServer() {
    return System.getProperty("apksim.googleOAuthTest");
  }

  static String redirectUri(int port) {
    return "http://localhost:" + port + PATH;
  }

  /** Opens the sign-in and answers {@code then} later, on the main thread: OK with the account, CANCEL or ERROR. */
  void signIn(int port, Ask ask, Consumer<Accounts.Outcome> then) {
    Pending made = new Pending(ask, then);
    if (!ask.silent()) {
      List<Pending> replaced;
      synchronized (this) {
        replaced = waiting.values().stream().filter(p -> !p.ask.silent()).toList();
      }
      for (Pending last : replaced) last.finish(canceled("a new sign-in replaced it"));
    }
    if (ask.clientId() == null || ask.clientId().isEmpty()) {
      made.finish(failed(DEVELOPER_ERROR, "the request names no server client ID"));
    } else if (Net.offline()) {
      made.finish(failed(NETWORK_ERROR, "the network is offline"));
    } else {
      synchronized (this) {
        waiting.put(made.state, made);
        if (serving) return;
        serving = true;
      }
      new Thread(() -> serve(port), "apksim-gms-oauth").start();
    }
  }

  private synchronized void close() {
    for (Pending p : waiting.values()) p.done = true;  // their clients are gone
    waiting.clear();
  }

  /** Listens on the loopback, opens the browser there and waits until no sign-in is left without its answer. */
  private void serve(int port) {
    try (Selector selector = Selector.open()) {
      List<ServerSocketChannel> servers = new ArrayList<>(2);
      try {
        // "localhost" is either, as the browser resolves it. Where there is an IPv6 loopback it must be apksim's too:
        // whatever else holds the port there would get the browser's answer.
        servers.add(listen(selector, "127.0.0.1", port));
        if (NetworkInterface.getByInetAddress(InetAddress.getByName("::1")) != null) {
          servers.add(listen(selector, "::1", port));
        }
        while (true) {
          List<Pending> now;
          synchronized (this) {
            now = List.copyOf(waiting.values());
          }
          for (Pending p : now) {
            if (!p.opened) {
              p.opened = true;
              open(port, p);
            } else if (!p.answered && System.nanoTime() >= p.deadline) {
              p.finish(canceled("no answer from the browser in " + p.seconds + " s"));
            }
          }
          synchronized (this) {
            if (waiting.isEmpty()) {
              // Under the lock, so that the next sign-in starts a server of its own.
              serving = false;
              return;
            }
          }
          selector.select(100);
          for (SelectionKey key : selector.selectedKeys()) {
            SocketChannel accepted = ((ServerSocketChannel) key.channel()).accept();
            if (accepted == null) continue;
            accepted.configureBlocking(true);
            // A thread each: a browser may open a connection it sends nothing on.
            new Thread(() -> handle(port, accepted.socket()), "apksim-gms-oauth-request").start();
          }
          selector.selectedKeys().clear();
        }
      } finally {
        for (ServerSocketChannel server : servers) server.close();
      }
    } catch (IOException | RuntimeException e) {
      List<Pending> failed;
      synchronized (this) {
        serving = false;
        failed = List.copyOf(waiting.values());
      }
      for (Pending p : failed) {
        p.finish(failed(INTERNAL_ERROR, "cannot wait for the browser on " + redirectUri(port) + ": " + e));
      }
    }
  }

  private static ServerSocketChannel listen(Selector selector, String host, int port) throws IOException {
    // The sign-in this one replaces gives the port up within a select's time.
    for (int tries = 0; ; tries++) {
      ServerSocketChannel server = ServerSocketChannel.open();
      try {
        server.bind(new InetSocketAddress(host, port));
        server.configureBlocking(false);
        server.register(selector, SelectionKey.OP_ACCEPT);
        return server;
      } catch (IOException e) {
        server.close();
        if (tries == 10) throw new IOException("port " + port + " on " + host + ": " + e.getMessage(), e);
        try {
          Thread.sleep(50);
        } catch (InterruptedException interrupted) {
          throw e;
        }
      } catch (RuntimeException e) {
        server.close();
        throw e;
      }
    }
  }

  private void open(int port, Pending p) {
    Ask ask = p.ask;
    Set<String> scopes = new LinkedHashSet<>(List.of("openid", "email", "profile"));
    for (String scope : ask.scopes()) {
      if (!has(scopes, scope)) scopes.add(scope);
    }
    Map<String, String> query = new LinkedHashMap<>();
    query.put("client_id", ask.clientId());
    query.put("redirect_uri", redirectUri(port));
    query.put("response_type",
        (ask.serverAuthCode() ? "code " : "") + (ask.accessToken() ? "token " : "") + "id_token");
    query.put("scope", String.join(" ", scopes));
    query.put("nonce", p.nonce);
    query.put("state", p.state);
    if (ask.prompt() != null) query.put("prompt", ask.prompt());
    // As a device's offline access: the server's exchange of the code gives a refresh token on the first consent.
    if (ask.serverAuthCode()) query.put("access_type", "offline");
    if (ask.includeGranted()) query.put("include_granted_scopes", "true");
    if (ask.hostedDomain() != null && !ask.hostedDomain().isEmpty()) query.put("hd", ask.hostedDomain());
    if (ask.loginHint() != null) query.put("login_hint", ask.loginHint());
    StringJoiner encoded = new StringJoiner("&");
    query.forEach((name, value) -> encoded.add(name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8)));
    // A check's fake Google on the loopback, which also stands for the browser.
    String test = testServer();
    String url = (test == null ? AUTHORIZATION : test + "/auth") + "?" + encoded;
    // Said even with -Dapksim.quiet: where no browser opens, this is how the person gets there.
    System.err.println("[apksim] gms: signin: sign in with Google in your browser: " + url);
    if (test != null || !HostOs.MAC) return;
    try {
      new ProcessBuilder("/usr/bin/open", url).start();
    } catch (IOException e) {
      gms.log("signin", "the browser did not open (" + e.getMessage() + "): open the address above");
    }
  }

  /** One HTTP request of the browser's: the relay page, or what it posts. */
  private void handle(int port, Socket socket) {
    try (socket) {
      socket.setSoTimeout(10_000);
      InputStream in = new BufferedInputStream(socket.getInputStream());
      String[] request = line(in).split(" ");
      if (request.length != 3) return;
      int length = 0;
      for (String header = line(in); !header.isEmpty(); header = line(in)) {
        if (header.regionMatches(true, 0, "Content-Length:", 0, 15)) length = Integer.parseInt(header.substring(15).trim());
      }
      String path = request[1].split("\\?", 2)[0];
      int status = 200;
      String type = "text/plain";
      String body;
      if (!path.equals(PATH)) {
        status = 404;
        body = "Not found";
      } else if (request[0].equals("GET")) {
        type = "text/html";
        body = RELAY;
      } else if (request[0].equals("POST") && length >= 0 && length <= MAX_REQUEST_BYTES) {
        Map<String, String> form = form(new String(in.readNBytes(length), StandardCharsets.UTF_8));
        Pending p;
        synchronized (this) {
          p = waiting.get(form.getOrDefault("state", ""));
        }
        if (p == null) {
          // Not a waiting sign-in's: they go on waiting.
          gms.log("signin", "rejected an answer with another state");
          status = 400;
          body = "This is not the sign-in apksim is waiting for.";
        } else {
          p.answered = true;
          Accounts.Outcome outcome = outcome(port, p, form);
          if (outcome.kind() == Accounts.Kind.OK) keep(p, outcome);
          // Canceled meanwhile (a newer sign-in): the app has had that answer.
          body = !p.finish(outcome) ? "This sign-in has already ended. You can close this tab."
              : outcome.kind() == Accounts.Kind.OK ? "Signed in. You can close this tab and go back to your app."
              : p.ask.silent() ? "Google asks you first: go back to your app. You can close this tab."
              : "Not signed in: " + outcome.why() + ". You can close this tab.";
        }
      } else {
        status = 405;
        body = "Not allowed";
      }
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      socket.getOutputStream().write(("HTTP/1.1 " + status + " \r\nContent-Type: " + type + "; charset=utf-8\r\n"
          + "Content-Length: " + bytes.length + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n"
          + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().write(bytes);
    } catch (IOException | IllegalArgumentException e) {
      // An idle preconnection, or a request that is not HTTP.
    }
  }

  private static String line(InputStream in) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    for (int b = in.read(); b != '\n'; b = in.read()) {
      if (b < 0 || line.size() > MAX_REQUEST_BYTES) throw new IOException("not an HTTP request");
      if (b != '\r') line.write(b);
    }
    return line.toString(StandardCharsets.ISO_8859_1);
  }

  private static Map<String, String> form(String body) {
    Map<String, String> form = new LinkedHashMap<>();
    for (String pair : body.split("&")) {
      int equals = pair.indexOf('=');
      if (equals < 0) continue;
      form.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
          URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
    }
    return form;
  }

  /** What Google's answer, which has this sign-in's state, gives the app. */
  private Accounts.Outcome outcome(int port, Pending p, Map<String, String> form) {
    String error = form.get("error");
    if (error != null) {
      return error.equals("access_denied") ? canceled("access denied in the browser")
          : failed(INTERNAL_ERROR, "Google answered " + error);
    }
    Accounts.Grant grant = null;
    if (p.ask.accessToken() || p.ask.serverAuthCode()) {
      String token = form.get("access_token");
      String code = form.get("code");
      String lasts = form.getOrDefault("expires_in", "");
      if (p.ask.accessToken() && (token == null || !lasts.matches("[0-9]{1,9}"))) {
        return failed(INTERNAL_ERROR, "Google's answer has no access token");
      }
      if (p.ask.serverAuthCode() && code == null) return failed(INTERNAL_ERROR, "Google's answer has no auth code");
      long until = token == null ? 0
          : System.currentTimeMillis() + (Long.parseLong(lasts) - EXPIRY_MARGIN_SECONDS) * 1000;
      Set<String> scopes = new LinkedHashSet<>(List.of(form.getOrDefault("scope", "").split(" ")));
      scopes.remove("");
      grant = new Accounts.Grant(token, until, scopes, code);
    }
    try {
      return new Accounts.Outcome(Accounts.Kind.OK, account(p, form.getOrDefault("id_token", ""), grant), 0, false,
          null, grant);
    } catch (IOException e) {
      return failed(NETWORK_ERROR, "Google's keys were not read: " + e.getMessage());
    } catch (GeneralSecurityException | JSONException | RuntimeException e) {
      return failed(INTERNAL_ERROR, "the ID token is not Google's for this request: " + e.getMessage());
    }
  }

  /** What later requests are answered with, and the web client of those that name none. */
  private void keep(Pending p, Accounts.Outcome outcome) {
    Accounts accounts = Accounts.of(gms);
    accounts.remember(Accounts.CLIENT, p.ask.clientId());
    if (p.ask.prompt() != null && p.ask.prompt().startsWith("consent")) accounts.remember(Accounts.REVOKED, null);
    Accounts.Grant grant = outcome.grant();
    boolean token = grant != null && grant.accessToken() != null;
    synchronized (this) {
      // The older ones this one stands for go, so that clearToken leaves no other to be given out for the same scopes.
      held.removeIf(t -> t.clientId().equals(p.ask.clientId())
          && t.account().email().equalsIgnoreCase(outcome.account().email())
          && (t.accessToken() == null || token && covers(grant.scopes(), t.scopes())));
      // An ID token's hour, as Google's: account() has checked that it has not passed.
      held.add(0, new Held(p.ask.clientId(), outcome.account(), token ? grant.accessToken() : null,
          token ? grant.scopes() : Set.of(),
          token ? grant.until() : System.currentTimeMillis() + (IdToken.LIFETIME - EXPIRY_MARGIN_SECONDS) * 1000));
    }
  }

  /** The token's account, once its signature and claims hold, and grant is the one it was issued with. */
  private Accounts.Account account(Pending p, String token, Accounts.Grant grant)
      throws IOException, GeneralSecurityException, JSONException {
    String[] parts = token.split("\\.");
    if (parts.length != 3) throw new GeneralSecurityException("no ID token");
    JSONObject header = json(parts[0]);
    if (!header.optString("alg").equals("RS256")) throw new GeneralSecurityException("not RS256");
    verify(header.optString("kid"), (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII),
        Base64.getUrlDecoder().decode(parts[2]));
    JSONObject claims = json(parts[1]);
    String issuer = claims.optString("iss");
    if (!issuer.equals("https://accounts.google.com") && !issuer.equals("accounts.google.com")) {
      throw new GeneralSecurityException("issuer " + issuer);
    }
    if (!claims.optString("aud").equals(p.ask.clientId())) throw new GeneralSecurityException("another audience");
    if (!claims.optString("nonce").equals(p.nonce)) throw new GeneralSecurityException("another nonce");
    // Google's clock and this computer's, not the app's (--clock), with a minute between them.
    if (claims.optLong("exp") * 1000 < System.currentTimeMillis() - 60_000) throw new GeneralSecurityException("expired");
    if (grant != null) {
      bound(claims, "at_hash", grant.accessToken());
      bound(claims, "c_hash", grant.serverAuthCode());
    }
    String email = claims.optString("email");
    String sub = claims.optString("sub");
    if (!email.matches(Accounts.EMAIL) || sub.isEmpty()) throw new GeneralSecurityException("no email or subject");
    String name = claims.optString("name");
    return new Accounts.Account(email, name.isEmpty() ? email.substring(0, email.indexOf('@')) : name, sub,
        text(claims, "picture"), new Accounts.Google(token, text(claims, "given_name"), text(claims, "family_name"), text(claims, "hd")));
  }

  /** OpenID Connect's at_hash and c_hash: the left half of the value's SHA-256, where the token says one. */
  private static void bound(JSONObject claims, String claim, String value) throws GeneralSecurityException {
    if (value == null || !claims.has(claim)) return;
    byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
    String expected = Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(hash, hash.length / 2));
    if (!claims.optString(claim).equals(expected)) throw new GeneralSecurityException("another " + claim);
  }

  private static String text(JSONObject claims, String name) {
    String value = claims.optString(name);
    return value.isEmpty() ? null : value;
  }

  private static JSONObject json(String part) throws JSONException {
    return new JSONObject(new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8));
  }

  private static void verify(String kid, byte[] signed, byte[] signature)
      throws IOException, GeneralSecurityException, JSONException {
    JSONArray keys = new JSONObject(fetchKeys()).getJSONArray("keys");
    for (int i = 0; i < keys.length(); i++) {
      JSONObject key = keys.getJSONObject(i);
      if (!key.optString("kid").equals(kid)) continue;
      Base64.Decoder base64 = Base64.getUrlDecoder();
      Signature rsa = Signature.getInstance("SHA256withRSA");
      rsa.initVerify(KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
          new BigInteger(1, base64.decode(key.getString("n"))), new BigInteger(1, base64.decode(key.getString("e"))))));
      rsa.update(signed);
      if (!rsa.verify(signature)) throw new GeneralSecurityException("its signature does not verify");
      return;
    }
    throw new GeneralSecurityException("signed with a key Google does not list");
  }

  /**
   * Google's public keys, fetched as apksim's other requests to Google are ({@link Https}): nothing the app set for its
   * HTTPS applies. A check's fake Google is plain HTTP on the loopback.
   */
  private static String fetchKeys() throws IOException {
    String test = testServer();
    if (test == null) return new String(Https.GOOGLE.get(KEYS_HOST, KEYS_PATH), StandardCharsets.UTF_8);
    HttpURLConnection connection = (HttpURLConnection) URI.create(test + "/certs").toURL().openConnection(Proxy.NO_PROXY);
    connection.setConnectTimeout(15_000);
    connection.setReadTimeout(15_000);
    connection.setInstanceFollowRedirects(false);
    try (InputStream in = connection.getInputStream()) {
      return new String(in.readNBytes(1 << 20), StandardCharsets.UTF_8);
    } finally {
      connection.disconnect();
    }
  }

  private static String random() {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static Accounts.Outcome canceled(String why) {
    return new Accounts.Outcome(Accounts.Kind.CANCEL, null, 0, false, why, null);
  }

  private static Accounts.Outcome failed(int code, String why) {
    return new Accounts.Outcome(Accounts.Kind.ERROR, null, code, false, why, null);
  }
}
