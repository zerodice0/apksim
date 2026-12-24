package dev.apksim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.Provider;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Checks {@link RealGmsTrust} on a plain JVM (scripts/check-real-trust.sh makes the certificates): as the default trust
 * manager, under SunJSSE and under Conscrypt (which Play services use), a server on the loopback whose certificate is for
 * another name is refused, one for "localhost" is taken, and authType "RSA" (Cronet's) passes for an ECDSA key.
 */
final class RealGmsTrustCheck {
  private static final char[] PASSWORD = "changeit".toCharArray();
  private static int failures;

  private RealGmsTrustCheck() {}

  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0]);
    KeyStore roots = load(dir.resolve("roots.p12"));
    KeyStore right = load(dir.resolve("localhost.p12")), wrong = load(dir.resolve("wrong.p12"));

    RealGmsTrust.install();
    TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(roots);
    TrustManager[] managers = factory.getTrustManagers();

    X509Certificate[] chain = chain(right);
    check("plain SunJSSE refuses authType RSA for the ECDSA certificate (else the next line says nothing)",
        refused(plain(roots), chain));
    check("authType RSA passes for an ECDSA certificate", !refused((X509TrustManager) managers[0], chain));

    Provider conscrypt = (Provider) Class.forName("org.conscrypt.OpenSSLProvider").getConstructor().newInstance();
    for (Provider provider : new Provider[] {SSLContext.getDefault().getProvider(), conscrypt}) {
      SSLContext client = SSLContext.getInstance("TLS", provider);
      client.init(null, managers, null);
      for (boolean named : new boolean[] {true, false}) {
        try (SSLServerSocket server = serve(named ? right : wrong)) {
          String what = provider.getName() + ", a certificate for " + (named ? "localhost" : "another name") + ": ";
          check(what + "HttpsURLConnection " + (named ? "takes it" : "refuses it"), url(client, server.getLocalPort()) == named);
          check(what + "SSLSocket with HTTPS identification " + (named ? "takes it" : "refuses it"),
              socket(client, server.getLocalPort()) == named);
        }
      }
    }
    System.exit(failures == 0 ? 0 : 1);
  }

  private static void check(String what, boolean ok) {
    System.out.println((ok ? "ok   " : "FAIL ") + what);
    if (!ok) failures++;
  }

  private static KeyStore load(Path file) throws Exception {
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(file)) {
      store.load(in, PASSWORD);
    }
    return store;
  }

  private static X509Certificate[] chain(KeyStore store) throws Exception {
    java.security.cert.Certificate[] c = store.getCertificateChain("server");
    return java.util.Arrays.copyOf(c, c.length, X509Certificate[].class);
  }

  private static X509TrustManager plain(KeyStore roots) throws Exception {
    TrustManagerFactory pkix = TrustManagerFactory.getInstance("PKIX", "SunJSSE");
    pkix.init(roots);
    return (X509TrustManager) pkix.getTrustManagers()[0];
  }

  private static boolean refused(X509TrustManager manager, X509Certificate[] chain) {
    try {
      manager.checkServerTrusted(chain, "RSA");
      return false;
    } catch (CertificateException e) {
      return true;
    }
  }

  private static SSLServerSocket serve(KeyStore key) throws Exception {
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(key, PASSWORD);
    SSLContext context = SSLContext.getInstance("TLS", "SunJSSE");
    context.init(keys.getKeyManagers(), null, null);
    SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory()
        .createServerSocket(0, 8, InetAddress.getByName("localhost"));
    Thread t = new Thread(() -> {
      while (true) {
        try (SSLSocket s = (SSLSocket) server.accept()) {
          s.getInputStream().read(new byte[4096]);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
          out.flush();
        } catch (IOException e) {
          if (server.isClosed()) return;  // else a handshake the client gave up: the next one
        }
      }
    }, "apksim-trust-check");
    t.setDaemon(true);
    t.start();
    return server;
  }

  private static boolean url(SSLContext client, int port) {
    try {
      HttpsURLConnection c = (HttpsURLConnection) URI.create("https://localhost:" + port + "/").toURL()
          .openConnection(java.net.Proxy.NO_PROXY);
      c.setSSLSocketFactory(client.getSocketFactory());
      return c.getResponseCode() == 200;
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean socket(SSLContext client, int port) {
    try (SSLSocket s = (SSLSocket) client.getSocketFactory().createSocket("localhost", port)) {
      SSLParameters parameters = s.getSSLParameters();
      parameters.setEndpointIdentificationAlgorithm("HTTPS");
      s.setSSLParameters(parameters);
      s.startHandshake();
      return true;
    } catch (IOException e) {
      return false;
    }
  }
}
