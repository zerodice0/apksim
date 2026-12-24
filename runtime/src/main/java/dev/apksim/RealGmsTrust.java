package dev.apksim;

import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.Provider;
import java.security.Security;
import java.security.InvalidAlgorithmParameterException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.net.Socket;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManagerFactorySpi;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * --play-services real: the default TrustManagerFactory, SunJSSE's PKIX but for authType, which Android's trust manager
 * does not read for a server. SunJSSE's does: it refused Conscrypt's "GENERIC" (TLS 1.3; Play services' check-in failed)
 * and Cronet's "RSA" for a certificate whose key may only sign (the sign-in's token exchange failed with
 * ERR_CERT_AUTHORITY_INVALID). Roots and every other check stay SunJSSE's, the host name among them: its trust manager
 * checks that in the calls that carry the connection, so this one is an X509ExtendedTrustManager too. Wrapped in a plain
 * X509TrustManager, Conscrypt took a certificate for any name (scripts/check-real-trust.sh).
 */
public final class RealGmsTrust extends TrustManagerFactorySpi {
  private static final String ALGORITHM = "ApksimAndroid";

  private final TrustManagerFactory pkix;

  public RealGmsTrust() throws NoSuchAlgorithmException, NoSuchProviderException {
    pkix = TrustManagerFactory.getInstance("PKIX", "SunJSSE");
  }

  /** Makes it the default algorithm (ssl.TrustManagerFactory.algorithm), once. */
  static synchronized void install() {
    if (Security.getProvider(ALGORITHM) != null) return;
    Security.addProvider(new Provider(ALGORITHM, "1", "Android's authType for SunJSSE's trust manager") {
      {
        putService(new Service(this, "TrustManagerFactory", ALGORITHM, RealGmsTrust.class.getName(), null, null) {
          @Override
          public Object newInstance(Object parameter) throws NoSuchAlgorithmException {
            try {
              return new RealGmsTrust();
            } catch (NoSuchProviderException e) {
              throw new NoSuchAlgorithmException(e);
            }
          }
        });
      }
    });
    Security.setProperty("ssl.TrustManagerFactory.algorithm", ALGORITHM);
  }

  @Override
  protected void engineInit(KeyStore ks) throws KeyStoreException {
    pkix.init(ks);
  }

  @Override
  protected void engineInit(ManagerFactoryParameters spec) throws InvalidAlgorithmParameterException {
    pkix.init(spec);
  }

  @Override
  protected TrustManager[] engineGetTrustManagers() {
    TrustManager[] managers = pkix.getTrustManagers();
    for (int i = 0; i < managers.length; i++) {
      if (managers[i] instanceof X509ExtendedTrustManager x) managers[i] = new Android(x);
    }
    return managers;
  }

  private static final class Android extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager pkix;

    Android(X509ExtendedTrustManager pkix) {
      this.pkix = pkix;
    }

    // A client's certificate is checked as asked, but for Conscrypt's "GENERIC", which SunJSSE does not know.
    private static String client(String authType) {
      return "GENERIC".equals(authType) ? "UNKNOWN" : authType;
    }

    // A server's: "UNKNOWN" asks only that the key may sign, as every TLS server's now does.
    private static final String SERVER = "UNKNOWN";

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      pkix.checkClientTrusted(chain, client(authType));
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
      pkix.checkClientTrusted(chain, client(authType), socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
      pkix.checkClientTrusted(chain, client(authType), engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      pkix.checkServerTrusted(chain, SERVER);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
      pkix.checkServerTrusted(chain, SERVER, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
      pkix.checkServerTrusted(chain, SERVER, engine);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return pkix.getAcceptedIssuers();
    }
  }
}
