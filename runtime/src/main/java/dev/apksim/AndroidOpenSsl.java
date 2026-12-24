package dev.apksim;

import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Security;
import java.util.Set;
import javax.crypto.Cipher;

/**
 * "AndroidOpenSSL", the name of Android's own provider (its Conscrypt), which apps and framework code ask for by name:
 * {@code SSLContext.getInstance("TLS", "AndroidOpenSSL")}, {@code Cipher.getInstance(..., "AndroidOpenSSL")},
 * {@code Security.getProvider("AndroidOpenSSL")}. Without it they failed with NoSuchProviderException. Its engines are
 * the ones an app gets here with no provider named: the JDK's (TLS among them, so its sockets and their certificate
 * checks are those of every other socket), then Bouncy Castle's for a name the JDK lacks. It is last in the list, after
 * "BC" (SimKeyStore.placeWorkaround), so it answers nothing for a caller that names no provider. Not done: the names no
 * provider here has ("ChaCha20/Poly1305/NoPadding"), names Android's lacks are answered too ("RIPEMD160"), and
 * getServices() lists nothing.
 * References only JDK types: this provider is installed for every app.
 */
final class AndroidOpenSsl extends Provider {
  static final String NAME = "AndroidOpenSSL";

  /** The service types Android's provider has: it has no KeyStore, TrustManagerFactory or KeyManagerFactory. */
  private static final Set<String> TYPES = Set.of("AlgorithmParameters", "CertificateFactory", "Cipher", "KeyAgreement",
      "KeyFactory", "KeyGenerator", "KeyPairGenerator", "Mac", "MessageDigest", "SecretKeyFactory", "SecureRandom",
      "Signature", "SSLContext");

  private static final String[] ENGINES = {"SunJCE", "SunEC", "SunRsaSign", "SUN", "SunJSSE", "BC"};

  AndroidOpenSsl() {
    super(NAME, "1.0", "apksim: Android's provider name over the JDK's providers");
  }

  @Override
  public Service getService(String type, String algorithm) {
    if (!TYPES.contains(type)) return null;
    if (type.equals("Cipher") && algorithm.indexOf('/') > 0) return transformation(algorithm);
    for (String name : ENGINES) {
      Provider p = Security.getProvider(name);
      Service s = p == null ? null : p.getService(type, algorithm);
      if (s == null) continue;
      return new Service(this, type, s.getAlgorithm(), s.getClassName(), null, null) {
        @Override
        public Object newInstance(Object parameter) throws NoSuchAlgorithmException {
          return s.newInstance(parameter);
        }
      };
    }
    return null;
  }

  /**
   * A full transformation: the JDK registers "AES" and takes mode and padding afterwards, which a Service of another
   * provider cannot pass on, and calls PKCS7 padding PKCS5. So the engine is a Cipher that forwards to whichever
   * provider offers the whole name, as the keystore's (SimKeyStoreWorkaround).
   */
  private Service transformation(String requested) {
    // Android's "RSA/None/..." is "RSA/ECB/..." (its OAEP's MGF1 digest too); Bouncy Castle's "None" is not.
    String name = requested.regionMatches(true, 0, "RSA/None/", 0, 9) ? "RSA/ECB/" + requested.substring(9) : requested;
    String asked = name.replace("PKCS7Padding", "PKCS5Padding");
    for (Provider p : Security.getProviders()) {
      if (p instanceof AndroidOpenSsl || p instanceof SimKeyStoreWorkaround) continue;
      try {
        Cipher.getInstance(asked, p);
      } catch (GeneralSecurityException e) {
        continue; // this provider does not offer the name
      }
      return new Service(this, "Cipher", name, SimKeyStoreWorkaround.CipherOver.class.getName(), null, null) {
        @Override
        public Object newInstance(Object parameter) {
          return new SimKeyStoreWorkaround.CipherOver(name);
        }
      };
    }
    return null;
  }
}
