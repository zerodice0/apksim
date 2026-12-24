package dev.apksim.gms.signin;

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
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * --google-account oauth: the person signs in with Google in the computer's browser, and the app gets the ID token Google
 * issued for the server client ID it asked for. OpenID Connect's implicit flow (response_type=id_token), which needs no
 * client secret: Google sends the browser back to a page on the loopback with the token in the URL's fragment, and that
 * page posts it here. apksim never sees a password. One sign-in waits at a time: a new one cancels the last, so that an
 * app can try again after its tab was closed. A closed or forgotten tab is a cancel after {@link #TIMEOUT_SECONDS}.
 */
final class GoogleOAuth {
  static final int DEFAULT_PORT = 8642;
  private static final String PATH = "/apksim-oauth";
  private static final String AUTHORIZATION = "https://accounts.google.com/o/oauth2/v2/auth";
  private static final String KEYS_HOST = "www.googleapis.com";
  private static final String KEYS_PATH = "/oauth2/v3/certs";
  private static final int TIMEOUT_SECONDS = 300;
  private static final int MAX_REQUEST_BYTES = 64 << 10;
  /** CommonStatusCodes. */
  private static final int NETWORK_ERROR = 7;
  private static final int INTERNAL_ERROR = 8;
  private static final int DEVELOPER_ERROR = 10;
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

  /** What one sign-in asks of Google. nonce, hostedDomain and loginHint: null when the app named none. */
  record Ask(String clientId, String nonce, String hostedDomain, String loginHint) {}

  private final class Pending {
    final int port;
    final Ask ask;
    final String state = random();
    /** The app's nonce, or one of apksim's: the implicit flow requires one. */
    final String nonce;
    final Consumer<Accounts.Outcome> then;
    volatile boolean done;
    /** An answer with this sign-in's state is being checked: the time limit no longer ends it. */
    volatile boolean answered;

    Pending(int port, Ask ask, Consumer<Accounts.Outcome> then) {
      this.port = port;
      this.ask = ask;
      this.nonce = ask.nonce() == null || ask.nonce().isEmpty() ? random() : ask.nonce();
      this.then = then;
    }

    /** Gives the sign-in its answer, on the main thread, once: false when it already had one. */
    boolean finish(Accounts.Outcome outcome) {
      synchronized (GoogleOAuth.this) {
        if (done) return false;
        done = true;
        if (pending == this) pending = null;
      }
      gms.onMain(() -> then.accept(outcome));
      return true;
    }
  }

  private final Gms gms;
  private Pending pending;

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

  /** The checks' fake Google (APKSIM_GOOGLE_OAUTH_TEST), or null: then everything a sign-in trusts is Google's. */
  static String testServer() {
    return System.getProperty("apksim.googleOAuthTest");
  }

  static String redirectUri(int port) {
    return "http://localhost:" + port + PATH;
  }

  /** Opens the sign-in and answers {@code then} later, on the main thread: OK with the account, CANCEL or ERROR. */
  void signIn(int port, Ask ask, Consumer<Accounts.Outcome> then) {
    Pending made = new Pending(port, ask, then);
    Pending last;
    synchronized (this) {
      last = pending;
      pending = made;
    }
    if (last != null) last.finish(canceled("a new sign-in replaced it"));
    if (ask.clientId() == null || ask.clientId().isEmpty()) {
      made.finish(failed(DEVELOPER_ERROR, "the request names no server client ID"));
    } else if (Net.offline()) {
      made.finish(failed(NETWORK_ERROR, "the network is offline"));
    } else {
      new Thread(() -> serve(made), "apksim-gms-oauth").start();
    }
  }

  private void close() {
    Pending last;
    synchronized (this) {
      last = pending;
      pending = null;
    }
    if (last != null) last.done = true;  // its client is gone
  }

  /** Listens on the loopback, opens the browser there and waits until the sign-in has its answer. */
  private void serve(Pending p) {
    String timeout = System.getProperty("apksim.googleOAuthTimeout");
    long seconds = timeout != null && timeout.matches("[0-9]{1,5}") ? Integer.parseInt(timeout) : TIMEOUT_SECONDS;
    long deadline = System.nanoTime() + seconds * 1_000_000_000L;
    try (Selector selector = Selector.open()) {
      List<ServerSocketChannel> servers = new ArrayList<>(2);
      try {
        // "localhost" is either, as the browser resolves it. Where there is an IPv6 loopback it must be apksim's too:
        // whatever else holds the port there would get the browser's answer.
        servers.add(listen(selector, "127.0.0.1", p.port));
        if (NetworkInterface.getByInetAddress(InetAddress.getByName("::1")) != null) {
          servers.add(listen(selector, "::1", p.port));
        }
        if (p.done) return;
        open(p);
        while (!p.done) {
          if (!p.answered && System.nanoTime() >= deadline) {
            p.finish(canceled("no answer from the browser in " + seconds + " s"));
            break;
          }
          selector.select(100);
          for (SelectionKey key : selector.selectedKeys()) {
            SocketChannel accepted = ((ServerSocketChannel) key.channel()).accept();
            if (accepted == null) continue;
            accepted.configureBlocking(true);
            // A thread each: a browser may open a connection it sends nothing on.
            new Thread(() -> handle(p, accepted.socket()), "apksim-gms-oauth-request").start();
          }
          selector.selectedKeys().clear();
        }
      } finally {
        for (ServerSocketChannel server : servers) server.close();
      }
    } catch (IOException | RuntimeException e) {
      p.finish(failed(INTERNAL_ERROR, "cannot wait for the browser on " + redirectUri(p.port) + ": " + e));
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

  private void open(Pending p) {
    Map<String, String> query = new LinkedHashMap<>();
    query.put("client_id", p.ask.clientId());
    query.put("redirect_uri", redirectUri(p.port));
    query.put("response_type", "id_token");
    query.put("scope", "openid email profile");
    query.put("nonce", p.nonce);
    query.put("state", p.state);
    // Always the chooser: without it a browser that is signed in and has consented answers with no one asked.
    query.put("prompt", "select_account");
    if (p.ask.hostedDomain() != null && !p.ask.hostedDomain().isEmpty()) query.put("hd", p.ask.hostedDomain());
    if (p.ask.loginHint() != null) query.put("login_hint", p.ask.loginHint());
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
  private void handle(Pending p, Socket socket) {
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
        if (!p.state.equals(form.get("state")) || p.done) {
          // Not this sign-in's: it goes on waiting.
          gms.log("signin", "rejected an answer with another state");
          status = 400;
          body = "This is not the sign-in apksim is waiting for.";
        } else {
          p.answered = true;
          Accounts.Outcome outcome = outcome(p, form);
          // Canceled meanwhile (a newer sign-in): the app has had that answer.
          body = !p.finish(outcome) ? "This sign-in has already ended. You can close this tab."
              : outcome.kind() == Accounts.Kind.OK ? "Signed in. You can close this tab and go back to your app."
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
  private Accounts.Outcome outcome(Pending p, Map<String, String> form) {
    String error = form.get("error");
    if (error != null) {
      return error.equals("access_denied") ? canceled("access denied in the browser")
          : failed(INTERNAL_ERROR, "Google answered " + error);
    }
    try {
      return new Accounts.Outcome(Accounts.Kind.OK, account(p, form.getOrDefault("id_token", "")), 0, false, null);
    } catch (IOException e) {
      return failed(NETWORK_ERROR, "Google's keys were not read: " + e.getMessage());
    } catch (GeneralSecurityException | JSONException | RuntimeException e) {
      return failed(INTERNAL_ERROR, "the ID token is not Google's for this request: " + e.getMessage());
    }
  }

  /** The token's account, once its signature and claims hold. */
  private Accounts.Account account(Pending p, String token)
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
    String email = claims.optString("email");
    String sub = claims.optString("sub");
    if (!email.matches(Accounts.EMAIL) || sub.isEmpty()) throw new GeneralSecurityException("no email or subject");
    String name = claims.optString("name");
    return new Accounts.Account(email, name.isEmpty() ? email.substring(0, email.indexOf('@')) : name, sub,
        text(claims, "picture"), new Accounts.Google(token, text(claims, "given_name"), text(claims, "family_name"), text(claims, "hd")));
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
    return new Accounts.Outcome(Accounts.Kind.CANCEL, null, 0, false, why);
  }

  private static Accounts.Outcome failed(int code, String why) {
    return new Accounts.Outcome(Accounts.Kind.ERROR, null, code, false, why);
  }
}
