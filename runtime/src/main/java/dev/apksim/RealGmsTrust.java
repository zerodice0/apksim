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
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManagerFactorySpi;
import javax.net.ssl.X509TrustManager;

/**
 * --play-services real: the default TrustManagerFactory, SunJSSE's PKIX but for Android's Conscrypt, which asks it about
 * a TLS 1.3 server with authType "GENERIC" (Android's trust managers take it). SunJSSE's refused it ("Unknown authType:
 * GENERIC"), and Play services' check-in failed. Roots and checks stay SunJSSE's.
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
      if (managers[i] instanceof X509TrustManager x) managers[i] = new Android(x);
    }
    return managers;
  }

  private record Android(X509TrustManager pkix) implements X509TrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      pkix.checkClientTrusted(chain, "GENERIC".equals(authType) ? "UNKNOWN" : authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      pkix.checkServerTrusted(chain, "GENERIC".equals(authType) ? "UNKNOWN" : authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return pkix.getAcceptedIssuers();
    }
  }
}
