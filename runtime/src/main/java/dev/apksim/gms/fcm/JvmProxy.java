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
 * <p>A proxy's password is taken at the same moment: from the JVM's default {@link Authenticator} (one a
 * {@code -javaagent} installs), else from {@code https.proxyUser} and {@code https.proxyPassword} (an HTTP proxy) or
 * {@code java.net.socks.username} and {@code java.net.socks.password} (SOCKS, as the JDK's own sockets read them). An
 * HTTP proxy gets it as Basic with the {@code CONNECT} itself, a SOCKS one when it asks (RFC 1929).
 */
record JvmProxy(Type type, String host, int port, PasswordAuthentication login) {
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
    JvmProxy proxy = new JvmProxy(type, host, p, login(type, host, p));
    return target -> excluded(target, excluded) ? null : proxy;
  }

  /** The user and password for the proxy, or null: it is asked without. */
  private static PasswordAuthentication login(Type type, String host, int port) {
    boolean http = type == Type.HTTP;
    Authenticator authenticator = Authenticator.getDefault();
    if (authenticator != null) {
      PasswordAuthentication answer = Authenticator.requestPasswordAuthentication(authenticator, host, null, port,
          http ? "http" : "SOCKS5", null, http ? "basic" : null, null,
          http ? Authenticator.RequestorType.PROXY : Authenticator.RequestorType.SERVER);  // as the JDK asks for SOCKS
      if (answer != null) return answer;
    }
    String user = System.getProperty(http ? "https.proxyUser" : "java.net.socks.username", "");
    if (user.isEmpty()) return null;
    String password = System.getProperty(http ? "https.proxyPassword" : "java.net.socks.password", "");
    return new PasswordAuthentication(user, password.toCharArray());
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

  /** The {@code Proxy-Authorization} line for the password, or "". */
  private String authorization() {
    if (login == null) return "";
    String pair = login.getUserName() + ":" + String.valueOf(login.getPassword());
    return "Proxy-Authorization: Basic "
        + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)) + "\r\n";
  }

  /** RFC 1929: the user and password, each at most 255 bytes. */
  private void signIn(InputStream in, OutputStream out) throws IOException {
    byte[] user = login.getUserName().getBytes(StandardCharsets.UTF_8);
    byte[] password = String.valueOf(login.getPassword()).getBytes(StandardCharsets.UTF_8);
    if (user.length > 255 || password.length > 255) throw new IOException(this + ": a user or password over 255 bytes");
    byte[] request = new byte[3 + user.length + password.length];
    request[0] = 1;
    request[1] = (byte) user.length;
    System.arraycopy(user, 0, request, 2, user.length);
    request[2 + user.length] = (byte) password.length;
    System.arraycopy(password, 0, request, 3 + user.length, password.length);
    out.write(request);
    out.flush();
    byte[] answer = in.readNBytes(2);
    if (answer.length != 2 || answer[1] != 0) throw new IOException(this + " refused the password");
  }

  /** RFC 1928, the name left to the proxy to look up. */
  private void socks(InputStream in, OutputStream out, String target, int targetPort) throws IOException {
    out.write(login == null ? new byte[] {5, 1, 0} : new byte[] {5, 2, 0, 2});
    out.flush();
    byte[] method = in.readNBytes(2);
    if (method.length != 2 || method[0] != 5) throw new IOException(this + ": not a SOCKS 5 proxy");
    if (method[1] == 2 && login != null) signIn(in, out);
    else if (method[1] != 0) throw new IOException(this + " asks for a password");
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
