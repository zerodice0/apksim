package dev.apksim;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.net.SSLCertificateSocketFactory;
import android.util.Log;
import dev.apksim.net.Net;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.util.reflector.Accessor;
import org.robolectric.util.reflector.ForType;

/**
 * android.net.SSLCertificateSocketFactory over the JDK's TLS, the sockets an app gets here. The framework's casts every
 * socket to Conscrypt's OpenSSLSocketImpl, so each createSocket threw ClassCastException (after "no such provider:
 * AndroidOpenSSL"); org.apache.http's old HTTPS path goes through it.
 *
 * Checks are the framework's: the chain against the factory's trust managers (none set: the system's roots; getInsecure:
 * none), and the certificate's host name in createSocket with a host name, but not for the unconnected socket or the
 * InetAddress forms, whose caller checks it (verifyHostname, HttpsURLConnection, org.apache.http's verifier).
 *
 * Not done: the handshake timeout where createSocket makes no handshake, a write timeout, the persistent session cache.
 * References only JDK and framework types: this shadow is installed for every app.
 */
@Implements(SSLCertificateSocketFactory.class)
public class ShadowSimSSLCertificateSocketFactory {
  @RealObject private SSLCertificateSocketFactory real;

  @ForType(SSLCertificateSocketFactory.class)
  interface Factory {
    @Accessor("mSecure")
    boolean getSecure();

    @Accessor("mHandshakeTimeoutMillis")
    int getHandshakeTimeoutMillis();

    @Accessor("mAlpnProtocols")
    byte[] getAlpnProtocols();

    SSLSocketFactory getDelegate();
  }

  @Implementation
  protected SSLSocketFactory makeSocketFactory(KeyManager[] keyManagers, TrustManager[] trustManagers) {
    try {
      // By name, as the framework: not a provider the app put first.
      SSLContext context = SSLContext.getInstance("TLS", AndroidOpenSsl.NAME);
      context.init(keyManagers, trustManagers, null);
      return context.getSocketFactory();
    } catch (NoSuchAlgorithmException | NoSuchProviderException | KeyManagementException e) {
      Log.wtf("SSLCertificateSocketFactory", e); // as the framework: the default factory
      return (SSLSocketFactory) SSLSocketFactory.getDefault();
    }
  }

  @Implementation
  protected static void verifyHostname(Socket socket, String hostname) throws IOException {
    if (!(socket instanceof SSLSocket ssl)) throw new IllegalArgumentException("Attempt to verify non-SSL socket");
    Net.handshake(ssl);  // a handshaken socket is not to be renegotiated
    if (!Net.defaultHostnameVerifier().verify(hostname, ssl.getSession())) {
      throw new SSLPeerUnverifiedException("Cannot verify hostname: " + hostname);
    }
  }

  @Implementation
  protected Socket createSocket(Socket k, String host, int port, boolean close) throws IOException {
    return verified(configured(delegate().createSocket(k, host, port, close)), host, false);
  }

  @Implementation
  protected Socket createSocket() throws IOException {
    return configured(delegate().createSocket());
  }

  @Implementation
  protected Socket createSocket(InetAddress addr, int port, InetAddress localAddr, int localPort) throws IOException {
    return configured(delegate().createSocket(addr, port, localAddr, localPort));
  }

  @Implementation
  protected Socket createSocket(InetAddress addr, int port) throws IOException {
    return configured(delegate().createSocket(addr, port));
  }

  @Implementation
  protected Socket createSocket(String host, int port, InetAddress localAddr, int localPort) throws IOException {
    return verified(configured(delegate().createSocket(host, port, localAddr, localPort)), host, true);
  }

  @Implementation
  protected Socket createSocket(String host, int port) throws IOException {
    return verified(configured(delegate().createSocket(host, port)), host, true);
  }

  private SSLSocketFactory delegate() {
    return reflector(Factory.class, real).getDelegate();
  }

  /**
   * The factory's ALPN protocols, set with setAlpnProtocols as a length-prefixed list. Not on a connection apksim makes
   * for one of the app's: it offers the server what the app's socket there offers, which these never reach.
   */
  private SSLSocket configured(Socket socket) {
    SSLSocket ssl = Net.handshakingOnce((SSLSocket) socket);
    byte[] list = reflector(Factory.class, real).getAlpnProtocols();
    if (list != null && !Net.handshakesItself()) {
      List<String> protocols = new ArrayList<>();
      for (int i = 0; i < list.length; i += 1 + (list[i] & 0xff)) {
        protocols.add(new String(list, i + 1, list[i] & 0xff, StandardCharsets.ISO_8859_1));
      }
      SSLParameters params = ssl.getSSLParameters();
      params.setApplicationProtocols(protocols.toArray(new String[0]));
      ssl.setSSLParameters(params);
    }
    return ssl;
  }

  /**
   * For a factory that checks: the handshake, under the factory's timeout, and the certificate's host name. A failed
   * socket the factory connected itself ([owned]) is closed, as its caller never gets it.
   */
  private SSLSocket verified(SSLSocket ssl, String host, boolean owned) throws IOException {
    Factory factory = reflector(Factory.class, real);
    if (!factory.getSecure() || Net.byAddress()) return ssl;
    int timeout = factory.getHandshakeTimeoutMillis();
    int before = ssl.getSoTimeout();
    if (timeout > 0) ssl.setSoTimeout(timeout);
    boolean passed = false;
    try {
      verifyHostname(ssl, host);
      passed = true;
      return ssl;
    } finally {
      if (timeout > 0 && !ssl.isClosed()) ssl.setSoTimeout(before);
      if (!passed && owned) ssl.close();
    }
  }

  private static SSLSocket own(Socket socket) {
    if (socket instanceof SSLSocket ssl) return ssl;
    throw new IllegalArgumentException("Socket not created by this factory: " + socket);
  }

  @Implementation
  protected void setUseSessionTickets(Socket socket, boolean useSessionTickets) {
    own(socket); // the JDK's client sends the session ticket extension by default
  }

  @Implementation
  protected void setHostname(Socket socket, String hostName) {
    SSLSocket ssl = own(socket);
    List<SNIServerName> names = new ArrayList<>();
    // SNI names a host, as Android's AddressUtils.isValidSniHostname has it: no address, a dot unless it is
    // "localhost", none at the end.
    if (hostName != null && (hostName.equalsIgnoreCase("localhost") || hostName.indexOf('.') > 0)
        && !hostName.endsWith(".") && hostName.indexOf(':') < 0 && !hostName.matches("[0-9.]+")) {
      try {
        names.add(new SNIHostName(hostName));
      } catch (IllegalArgumentException e) {
        // a name the JDK's SNI refuses (an underscore, a space), which Android's takes: none is sent
      }
    }
    SSLParameters params = ssl.getSSLParameters();
    params.setServerNames(names);
    ssl.setSSLParameters(params);
  }

  @Implementation
  protected void setSoWriteTimeout(Socket socket, int writeTimeoutMilliseconds) throws SocketException {
    own(socket);
  }

  @Implementation
  protected byte[] getAlpnSelectedProtocol(Socket socket) {
    String protocol = own(socket).getApplicationProtocol();
    return protocol == null || protocol.isEmpty() ? null : protocol.getBytes(StandardCharsets.ISO_8859_1);
  }

  @Implementation
  protected byte[] getNpnSelectedProtocol(Socket socket) {
    own(socket);
    return null; // Android's TLS dropped NPN
  }
}
