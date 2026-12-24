package dev.apksim.gms.fcm;

import dev.apksim.net.Net;
import dev.apksim.net.OwnConnection;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * TLS to Google's servers, and the two kinds of HTTPS request apksim makes itself: checkin's and register3's POSTs, and
 * the GET of the keys a real sign-in's ID token is checked with. The app runs in this JVM, while Play services is a
 * process of its own, so nothing the app can set for its HTTPS may apply here: each connection has its own context from
 * the JDK's own provider and trust store, the server's name is always checked, and the request is written on the socket,
 * past HttpsURLConnection's default factory and verifier, cookies, authenticator and proxy selector. Real FCM's
 * connections use a proxy the JVM was given at launch ({@link #google}, {@link JvmProxy}); the keys' GET goes direct.
 * The app's network tap and conditions do apply ({@link OwnConnection}): the tap gets a copy of each exchange with its
 * secrets blanked, not the bytes sent.
 */
public final class Https {
  /** Google's servers: their names' addresses in the system's DNS (not --network-host's), the JDK's trust store. */
  public static final Https GOOGLE = new Https(null, Net::ownAddress);

  /** {@link #GOOGLE}, through the proxy the JVM has now. */
  static Https google() {
    return new Https(null, Net::ownAddress, JvmProxy.fromSystem());
  }

  private static final int PORT = 443;
  private static final int TIMEOUT_MILLIS = 30_000;
  private static final int MAX_BODY_BYTES = 4 << 20;
  private static final int MAX_LINE_BYTES = 16 << 10;

  private final KeyStore trust;
  private final BiFunction<String, Integer, InetSocketAddress> resolve;
  private final JvmProxy.Selector proxies;

  /** For a check against a server of its own: what to trust (null: the JDK's) and where a name and port lead. */
  Https(KeyStore trust, BiFunction<String, Integer, InetSocketAddress> resolve) {
    this(trust, resolve, JvmProxy.NONE);
  }

  Https(KeyStore trust, BiFunction<String, Integer, InetSocketAddress> resolve, JvmProxy.Selector proxies) {
    this.trust = trust;
    this.resolve = resolve;
    this.proxies = proxies;
  }

  /**
   * Connects TCP, which then carries bytes to HOST and PORT: directly, or through a tunnel of the JVM's proxy, whose
   * name the proxy looks up.
   */
  void connect(Socket tcp, String host, int port, int timeoutMillis) throws IOException {
    JvmProxy proxy = proxies.to(host);
    if (proxy == null) {
      Net.connectOwn(tcp, resolve.apply(host, port), host, timeoutMillis);
      return;
    }
    Net.connectOwnViaProxy(tcp, Net.ownAddress(proxy.host(), proxy.port()), proxy.host(), timeoutMillis);
    try {
      int before = tcp.getSoTimeout();
      tcp.setSoTimeout(timeoutMillis);
      proxy.tunnel(tcp, host, port);
      tcp.setSoTimeout(before);
    } catch (IOException e) {
      if (!tcp.isClosed()) OwnConnection.failed(host, port, e.toString()); // closed: this side called the attempt off
      throw e;
    }
  }

  /** An unconnected socket that goes direct: a plain one would ask the app's ProxySelector for a SOCKS proxy. */
  static Socket socket() {
    return new Socket(Proxy.NO_PROXY);
  }

  /** TLS over the connected TCP, which closes with it; the handshake fails unless the certificate is HOST's. */
  SSLSocket wrap(Socket tcp, String host, int port) throws IOException {
    SSLContext context;
    try {
      TrustManagerFactory managers = TrustManagerFactory.getInstance("PKIX", "SunJSSE");
      // The JDK's own store by its file: init(null) would follow javax.net.ssl.trustStore, which the app can set.
      managers.init(trust != null ? trust
          : KeyStore.getInstance(new File(System.getProperty("java.home"), "lib/security/cacerts"), (char[]) null));
      context = SSLContext.getInstance("TLS", "SunJSSE");
      context.init(null, managers.getTrustManagers(), null);
    } catch (GeneralSecurityException e) {
      throw new IOException("no TLS in this JDK", e);
    }
    SSLSocket ssl = (SSLSocket) context.getSocketFactory().createSocket(tcp, host, port, true);
    SSLParameters parameters = ssl.getSSLParameters();
    parameters.setEndpointIdentificationAlgorithm("HTTPS");
    ssl.setSSLParameters(parameters);
    return ssl;
  }

  /** An answer, whatever its status; the body is decompressed. */
  record Response(int status, byte[] body) {}

  /**
   * A POST's bodies as the network tap may keep them, with their secrets blanked. The request's `Authorization` header
   * is blanked in any case.
   */
  record Shown(UnaryOperator<byte[]> request, UnaryOperator<byte[]> response) {}

  /**
   * One POST, as HTTP/1.0 so that the answer is never chunked. Redirects are not followed, and an answer over 4 MiB,
   * compressed or not, is an error.
   */
  Response post(String host, String path, Map<String, String> headers, byte[] body, Shown shown) throws IOException {
    try (Socket tcp = socket()) {
      long t0 = System.nanoTime();
      connect(tcp, host, PORT, TIMEOUT_MILLIS);
      long connectMs = (System.nanoTime() - t0) / 1_000_000;
      SSLSocket ssl = wrap(tcp, host, PORT);
      ssl.setSoTimeout(TIMEOUT_MILLIS);
      handshake(ssl, tcp, host);
      OwnConnection seen = OwnConnection.observe(tcp, ssl, host, PORT, connectMs);
      try {
        if (seen != null) {
          Map<String, String> safe = new LinkedHashMap<>(headers);
          safe.computeIfPresent("Authorization", (name, value) -> "REDACTED");
          safe.remove("Content-Encoding"); // the body shown is not compressed
          byte[] copy = copy(shown.request(), body);
          seen.shown(true, head(host, path, safe, copy.length));
          seen.shown(true, copy);
        }
        OutputStream out = ssl.getOutputStream();
        out.write(head(host, path, headers, body.length));
        out.write(body);
        out.flush();
        StringBuilder answer = seen == null ? null : new StringBuilder();
        Response response = read(new BufferedInputStream(ssl.getInputStream()), answer);
        if (seen != null) {
          byte[] copy = copy(shown.response(), response.body());
          answer.append("Content-Length: ").append(copy.length).append("\r\n\r\n");
          seen.shown(false, answer.toString().getBytes(StandardCharsets.UTF_8));
          seen.shown(false, copy);
          seen.end(true, null);
        }
        return response;
      } catch (IOException e) {
        if (seen != null) seen.end(false, e.toString());
        throw e;
      }
    }
  }

  /**
   * The body of one GET of a public document, as HTTP/1.0; any status but 200 is an error. The network tap gets the
   * exchange as it is.
   */
  public byte[] get(String host, String path) throws IOException {
    try (Socket tcp = socket()) {
      long t0 = System.nanoTime();
      connect(tcp, host, PORT, TIMEOUT_MILLIS);
      long connectMs = (System.nanoTime() - t0) / 1_000_000;
      SSLSocket ssl = wrap(tcp, host, PORT);
      ssl.setSoTimeout(TIMEOUT_MILLIS);
      handshake(ssl, tcp, host);
      OwnConnection seen = OwnConnection.observe(tcp, ssl, host, PORT, connectMs);
      Response response;
      try {
        byte[] request = ("GET " + path + " HTTP/1.0\r\nHost: " + host + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        if (seen != null) seen.shown(true, request);
        ssl.getOutputStream().write(request);
        ssl.getOutputStream().flush();
        StringBuilder answer = seen == null ? null : new StringBuilder();
        response = read(new BufferedInputStream(ssl.getInputStream()), answer);
        if (seen != null) {
          answer.append("Content-Length: ").append(response.body().length).append("\r\n\r\n");
          seen.shown(false, answer.toString().getBytes(StandardCharsets.UTF_8));
          seen.shown(false, response.body());
          seen.end(true, null);
        }
      } catch (IOException e) {
        if (seen != null) seen.end(false, e.toString());
        throw e;
      }
      if (response.status() != 200) throw new IOException(host + " answered " + response.status());
      return response.body();
    }
  }

  /** The TLS handshake over TCP; the network tap lists one that failed. */
  private static void handshake(SSLSocket ssl, Socket tcp, String host) throws IOException {
    try {
      ssl.startHandshake();
    } catch (IOException e) {
      // Not one going offline or shaping called off (the SSL socket has closed the TCP one either way).
      if (!Net.offline() && !Net.closedHere(tcp)) OwnConnection.failed(host, PORT, "TLS handshake: " + e);
      throw e;
    }
  }

  /** What the tap keeps of a body. Making it must not fail the request: a body it cannot be made of is blanked whole. */
  private static byte[] copy(UnaryOperator<byte[]> shown, byte[] body) {
    try {
      return shown.apply(body);
    } catch (RuntimeException e) {
      return "REDACTED".getBytes(StandardCharsets.UTF_8);
    }
  }

  private static byte[] head(String host, String path, Map<String, String> headers, int length) {
    StringBuilder head = new StringBuilder("POST ").append(path).append(" HTTP/1.0\r\nHost: ").append(host)
        .append("\r\nContent-Length: ").append(length).append("\r\n");
    headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
    return head.append("\r\n").toString().getBytes(StandardCharsets.UTF_8);
  }

  /** `kept`, or null: the status line and the headers, but for those of the body as it was sent. */
  private static Response read(InputStream in, StringBuilder kept) throws IOException {
    String statusLine = line(in);
    if (kept != null) kept.append(statusLine).append("\r\n");
    String[] status = statusLine.split(" ", 3);
    if (status.length < 2 || !status[0].startsWith("HTTP/1.")) throw new IOException("not an HTTP answer");
    int code;
    long length = -1;
    boolean gzip = false;
    try {
      code = Integer.parseInt(status[1]);
      for (String header = line(in); !header.isEmpty(); header = line(in)) {
        int colon = header.indexOf(':');
        if (colon < 0) continue;
        String value = header.substring(colon + 1).trim();
        switch (header.substring(0, colon).toLowerCase(Locale.ROOT)) {
          case "content-length" -> length = Long.parseLong(value);
          case "content-encoding" -> gzip = value.equalsIgnoreCase("gzip");
          case "transfer-encoding" -> throw new IOException("a transfer encoding in an HTTP/1.0 answer");
          default -> {
            if (kept != null) kept.append(header).append("\r\n");
          }
        }
      }
    } catch (NumberFormatException e) {
      throw new IOException("not an HTTP answer", e);
    }
    if (length > MAX_BODY_BYTES) throw new IOException("answer of " + length + " bytes");
    byte[] body = bounded(in, length < 0 ? MAX_BODY_BYTES + 1 : (int) length);
    if (body.length < length) throw new EOFException("connection closed inside the answer");
    if (gzip) body = bounded(new GZIPInputStream(new ByteArrayInputStream(body)), MAX_BODY_BYTES + 1);
    return new Response(code, body);
  }

  private static byte[] bounded(InputStream in, int limit) throws IOException {
    byte[] bytes = in.readNBytes(limit);
    if (bytes.length > MAX_BODY_BYTES) throw new IOException("answer over " + MAX_BODY_BYTES + " bytes");
    return bytes;
  }

  private static String line(InputStream in) throws IOException {
    StringBuilder line = new StringBuilder();
    for (int b = in.read(); b != '\n'; b = in.read()) {
      if (b < 0) throw new EOFException("connection closed inside the headers");
      if (line.length() == MAX_LINE_BYTES) throw new IOException("header line too long");
      if (b != '\r') line.append((char) b);
    }
    return line.toString();
  }
}
