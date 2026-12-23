package dev.apksim.gms.fcm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

/**
 * The proxy the JVM was given for real FCM's connections (checkin, register3 and MCS): {@code https.proxyHost} and
 * {@code https.proxyPort} (an HTTP proxy, asked to {@code CONNECT}), else {@code socksProxyHost} and
 * {@code socksProxyPort} (SOCKS 5), with {@code http.nonProxyHosts} and {@code socksNonProxyHosts} as the JDK reads
 * them. Read from the system properties when real FCM's state is made, before any of the app's code, so that what the
 * app sets later (those properties, a {@code ProxySelector}, an {@code Authenticator}) does not move Google's traffic.
 *
 * <p>Both handshakes are written on the connected socket, so that a connection through a proxy is connected, shaped and
 * listed like a direct one. The TLS to Google's server goes through the tunnel and is checked as always: the proxy sees
 * the server's name and port, and no more.
 *
 * <p>An HTTP proxy's password comes from the JVM's default {@link Authenticator}, taken at the same moment (one a
 * {@code -javaagent} installs), and goes as HTTP Basic with the {@code CONNECT} itself. A SOCKS proxy that asks for one
 * is not supported.
 */
record JvmProxy(Type type, String host, int port, Authenticator authenticator) {
  enum Type { HTTP, SOCKS }

  JvmProxy(Type type, String host, int port) {
    this(type, host, port, null);
  }

  private static final String LOCAL = "localhost|127.*|[::1]";

  /** The proxy for a connection to {@code target}, or null to connect directly. */
  interface Selector {
    JvmProxy to(String target);
  }

  /** No proxy. */
  static final Selector NONE = target -> null;

  /** The system properties as they are now. */
  static Selector fromSystem() {
    String https = System.getProperty("https.proxyHost", "").strip();
    if (!https.isEmpty()) {
      return selector(Type.HTTP, https, System.getProperty("https.proxyPort"), 443,
          System.getProperty("http.nonProxyHosts", LOCAL));
    }
    String socks = System.getProperty("socksProxyHost", "").strip();
    if (!socks.isEmpty()) {
      return selector(Type.SOCKS, socks, System.getProperty("socksProxyPort"), 1080,
          System.getProperty("socksNonProxyHosts", LOCAL));
    }
    return NONE;
  }

  private static Selector selector(Type type, String host, String port, int fallback, String excluded) {
    int p = fallback;
    if (port != null && !port.isBlank()) {
      try {
        p = Integer.parseInt(port.strip());
      } catch (NumberFormatException e) {
        // the JDK takes the default for one it cannot read
      }
    }
    JvmProxy proxy = new JvmProxy(type, host, p, type == Type.HTTP ? Authenticator.getDefault() : null);
    return target -> excluded(target, excluded) ? null : proxy;
  }

  /** Whether {@code patterns} ({@code a|*.b|c*}) names the host. */
  private static boolean excluded(String target, String patterns) {
    String name = target.toLowerCase(Locale.ROOT);
    for (String pattern : patterns.toLowerCase(Locale.ROOT).split("\\|")) {
      if (pattern.isEmpty()) continue;
      if (pattern.equals("*") || pattern.equals(name)
          || pattern.startsWith("*") && name.endsWith(pattern.substring(1))
          || pattern.endsWith("*") && name.startsWith(pattern.substring(0, pattern.length() - 1))) {
        return true;
      }
    }
    return false;
  }

  @Override
  public String toString() {
    return type + " proxy " + host + ":" + port;
  }

  /** Asks the proxy, on the connection to it, to carry everything after this to {@code target}:{@code targetPort}. */
  void tunnel(Socket s, String target, int targetPort) throws IOException {
    InputStream in = s.getInputStream();
    OutputStream out = s.getOutputStream();
    if (type == Type.HTTP) connect(in, out, target, targetPort);
    else socks(in, out, target, targetPort);
  }

  private void connect(InputStream in, OutputStream out, String target, int targetPort) throws IOException {
    String authority = target + ":" + targetPort;
    out.write(("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n" + authorization() + "\r\n")
        .getBytes(StandardCharsets.US_ASCII));
    out.flush();
    String status = line(in);
    String[] parts = status.split(" ", 3);
    if (parts.length < 2 || !parts[0].startsWith("HTTP/1.")) throw new IOException(this + ": not an HTTP proxy");
    // Byte by byte to the empty line: what follows is the server's.
    int headers = 0;
    while (!line(in).isEmpty()) {
      if (++headers > 100) throw new IOException(this + ": too many headers");
    }
    if (!parts[1].startsWith("2")) throw new IOException(this + " refused " + authority + ": " + status);
  }

  /** The {@code Proxy-Authorization} line for the authenticator's password, or "". */
  private String authorization() {
    if (authenticator == null) return "";
    PasswordAuthentication answer = Authenticator.requestPasswordAuthentication(authenticator, host, null, port,
        "http", null, "basic", null, Authenticator.RequestorType.PROXY);
    if (answer == null) return "";
    String pair = answer.getUserName() + ":" + String.valueOf(answer.getPassword());
    return "Proxy-Authorization: Basic "
        + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)) + "\r\n";
  }

  /** RFC 1928 with no authentication, the name left to the proxy to look up. */
  private void socks(InputStream in, OutputStream out, String target, int targetPort) throws IOException {
    out.write(new byte[] {5, 1, 0});
    out.flush();
    byte[] method = in.readNBytes(2);
    if (method.length != 2 || method[0] != 5) throw new IOException(this + ": not a SOCKS 5 proxy");
    if (method[1] != 0) throw new IOException(this + " asks for a password");
    byte[] name = target.getBytes(StandardCharsets.US_ASCII);
    byte[] request = new byte[7 + name.length];
    request[0] = 5;
    request[1] = 1; // connect
    request[3] = 3; // a domain name
    request[4] = (byte) name.length;
    System.arraycopy(name, 0, request, 5, name.length);
    request[5 + name.length] = (byte) (targetPort >> 8);
    request[6 + name.length] = (byte) targetPort;
    out.write(request);
    out.flush();
    byte[] reply = in.readNBytes(4);
    if (reply.length != 4 || reply[0] != 5) throw new IOException(this + ": bad answer");
    if (reply[1] != 0) throw new IOException(this + " refused " + target + ":" + targetPort + ": error " + reply[1]);
    // The address the proxy connected from, then the port.
    int address = switch (reply[3]) {
      case 1 -> 4;
      case 4 -> 16;
      case 3 -> in.read();
      default -> -1;
    };
    if (address < 0 || in.readNBytes(address + 2).length != address + 2) throw new IOException(this + ": bad answer");
  }

  private String line(InputStream in) throws IOException {
    StringBuilder line = new StringBuilder();
    for (int b = in.read(); b != '\n'; b = in.read()) {
      if (b < 0) throw new IOException(this + " closed the connection");
      if (line.length() == 8 << 10) throw new IOException(this + ": header line too long");
      if (b != '\r') line.append((char) b);
    }
    return line.toString();
  }
}
