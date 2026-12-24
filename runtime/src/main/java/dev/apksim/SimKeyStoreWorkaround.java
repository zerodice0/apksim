package dev.apksim;

import java.nio.ByteBuffer;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.InvalidParameterException;
import java.security.Key;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.Signature;
import java.security.SignatureException;
import java.security.SignatureSpi;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Locale;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.CipherSpi;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.Mac;
import javax.crypto.MacSpi;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.ShortBufferException;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/**
 * Android's second keystore provider, "AndroidKeyStoreBCWorkaround", which Android installs with "AndroidKeyStore":
 * the ciphers, MACs and signatures for keystore keys, under the names Android gives them (flutter_secure_storage asks
 * it for "RSA/ECB/PKCS1Padding" to wrap its AES key). SimKeyStore's keys are ordinary JCE keys, so each operation is
 * done by the first other provider that takes the key, as on a device the provider hands public-key operations to a
 * software one. Android's meanings are kept where another provider's differ: "PKCS7Padding" is the JDK's
 * "PKCS5Padding" for block ciphers, OAEP with a SHA-2 digest uses MGF1 with SHA-1 unless the app passes its own
 * parameters (as the JDK's does; Bouncy Castle's would use the main digest), and "SHAxwithRSA/PSS" is RSASSA-PSS with
 * MGF1 of the same digest and a salt as long as the digest. It comes after "BC" (SimKeyStore.placeWorkaround:
 * Android puts it before, but takes keystore keys only), so an app that names no provider gets Bouncy Castle for a
 * name both offer. Not done: keys that are not keystore keys are accepted (a device refuses them), the names have no
 * OID aliases, and a PSS signature takes parameters set by the app (with its own digest only), where a device's
 * keystore signature takes none.
 * References only JDK types: this provider is installed for every app.
 */
final class SimKeyStoreWorkaround extends Provider {
  static final String NAME = "AndroidKeyStoreBCWorkaround";

  SimKeyStoreWorkaround() {
    super(NAME, "1.0", "apksim: Android Keystore cipher, MAC and signature names over the other providers");
    for (String d : new String[] {"SHA1", "SHA224", "SHA256", "SHA384", "SHA512"}) put("Mac.Hmac" + d, MacOver.class.getName());
    for (String c : new String[] {"AES/ECB/NoPadding", "AES/ECB/PKCS7Padding", "AES/CBC/NoPadding", "AES/CBC/PKCS7Padding",
        "AES/CTR/NoPadding", "AES/GCM/NoPadding", "DESede/CBC/NoPadding", "DESede/ECB/NoPadding",
        "DESede/CBC/PKCS7Padding", "DESede/ECB/PKCS7Padding"}) {
      put("Cipher." + c, CipherOver.class.getName());
    }
    for (String p : new String[] {"NoPadding", "PKCS1Padding", "OAEPPadding", "OAEPWithSHA-1AndMGF1Padding",
        "OAEPWithSHA-224AndMGF1Padding", "OAEPWithSHA-256AndMGF1Padding", "OAEPWithSHA-384AndMGF1Padding",
        "OAEPWithSHA-512AndMGF1Padding"}) {
      put("Cipher.RSA/ECB/" + p, CipherOver.class.getName());
      put("Alg.Alias.Cipher.RSA/None/" + p, "RSA/ECB/" + p);
    }
    for (String s : new String[] {"NONEwithRSA", "MD5withRSA", "SHA1withRSA", "SHA224withRSA", "SHA256withRSA",
        "SHA384withRSA", "SHA512withRSA", "SHA1withRSA/PSS", "SHA224withRSA/PSS", "SHA256withRSA/PSS",
        "SHA384withRSA/PSS", "SHA512withRSA/PSS", "NONEwithECDSA", "SHA1withECDSA", "SHA224withECDSA",
        "SHA256withECDSA", "SHA384withECDSA", "SHA512withECDSA"}) {
      put("Signature." + s, SignatureOver.class.getName());
    }
    put("Alg.Alias.Signature.ECDSA", "SHA1withECDSA");
  }

  @Override
  public synchronized Service getService(String type, String algorithm) {
    // Each operation needs to know its name; JCA gives the class no argument, so bind it here.
    Service s = super.getService(type, algorithm);
    if (s == null) return null;
    String name = s.getAlgorithm();
    return new Service(this, type, name, s.getClassName(), null, null) {
      @Override
      public Object newInstance(Object param) {
        return switch (type) {
          case "Cipher" -> new CipherOver(name);
          case "Mac" -> new MacOver(name);
          default -> new SignatureOver(name);
        };
      }
    };
  }

  // ---------------------------------------------------------------- choosing the provider

  private interface Make<T> {
    T in(Provider p) throws GeneralSecurityException;
  }

  private interface Use<T> {
    void on(T t) throws InvalidKeyException, InvalidAlgorithmParameterException;
  }

  /**
   * The engine an operation was set up with, or else the first one from another provider that takes the key and
   * parameters, as JCA picks a provider for a key when none is named. Once chosen, an engine is kept: setting it up
   * again (Ciphers' AES/GCM case) must reach the same one.
   */
  private static <T> T setUp(T chosen, String name, Make<T> make, Use<T> use)
      throws InvalidKeyException, InvalidAlgorithmParameterException {
    if (chosen != null) {
      use.on(chosen);
      return chosen;
    }
    GeneralSecurityException first = null;
    for (Provider p : Security.getProviders()) {
      if (p instanceof SimKeyStoreWorkaround || p instanceof AndroidOpenSsl) continue;
      T t;
      try {
        t = make.in(p);
      } catch (GeneralSecurityException e) {
        continue; // this provider does not offer the name
      }
      try {
        use.on(t);
        return t;
      } catch (InvalidKeyException | InvalidAlgorithmParameterException e) {
        if (first == null) first = e;
      }
    }
    if (first instanceof InvalidAlgorithmParameterException e) throw e;
    if (first instanceof InvalidKeyException e) throw e;
    throw new InvalidKeyException("no provider offers " + name);
  }

  /** An engine from the first other provider that offers the name, for what is asked before it is set up. */
  private static <T> T any(String name, Make<T> make) {
    for (Provider p : Security.getProviders()) {
      if (p instanceof SimKeyStoreWorkaround || p instanceof AndroidOpenSsl) continue;
      try {
        return make.in(p);
      } catch (GeneralSecurityException e) {
        // next provider
      }
    }
    throw new IllegalStateException("no provider offers " + name);
  }

  // ---------------------------------------------------------------- Cipher

  /** Cipher.getInstance(transformation, "AndroidKeyStoreBCWorkaround"), and AndroidOpenSsl's full transformations. */
  public static final class CipherOver extends CipherSpi {
    private final String transformation;
    /**
     * OAEP's parameters when the app passes none: Android's MGF1 digest is SHA-1 whatever the main digest, as the
     * JDK's is; Bouncy Castle, which may be the provider that takes the key, uses the main digest.
     */
    private final OAEPParameterSpec oaepDefault;
    private Cipher cipher;

    public CipherOver() {
      this("AES/GCM/NoPadding");
    }

    CipherOver(String androidName) {
      transformation = androidName.replace("PKCS7Padding", "PKCS5Padding");
      // Names are case-insensitive ("OAEPwithSHA-256andMGF1Padding" is common in apps).
      String upper = androidName.toUpperCase(Locale.ROOT);
      String digest = upper.startsWith("RSA/ECB/OAEPWITH") ? androidName.substring(16, upper.indexOf("ANDMGF1")) : null;
      oaepDefault = digest == null ? null
          : new OAEPParameterSpec(digest, "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT);
    }

    private Cipher make(Provider p) throws NoSuchAlgorithmException, NoSuchPaddingException {
      return Cipher.getInstance(transformation, p);
    }

    private Cipher current() {
      return cipher != null ? cipher : any(transformation, this::make);
    }

    @Override
    protected void engineSetMode(String mode) throws NoSuchAlgorithmException {
      throw new NoSuchAlgorithmException(transformation + " has its mode");
    }

    @Override
    protected void engineSetPadding(String padding) throws NoSuchPaddingException {
      throw new NoSuchPaddingException(transformation + " has its padding");
    }

    @Override
    protected int engineGetBlockSize() {
      return current().getBlockSize();
    }

    @Override
    protected int engineGetOutputSize(int inputLen) {
      return current().getOutputSize(inputLen);
    }

    @Override
    protected byte[] engineGetIV() {
      return cipher == null ? null : cipher.getIV();
    }

    @Override
    protected AlgorithmParameters engineGetParameters() {
      return cipher == null ? null : cipher.getParameters();
    }

    @Override
    protected void engineInit(int mode, Key key, SecureRandom random) throws InvalidKeyException {
      try {
        if (oaepDefault != null) {
          cipher = setUp(cipher, transformation, this::make, c -> c.init(mode, key, oaepDefault, random));
        } else {
          cipher = setUp(cipher, transformation, this::make, c -> c.init(mode, key, random));
        }
      } catch (InvalidAlgorithmParameterException e) {
        throw new InvalidKeyException(e.getMessage(), e);
      }
    }

    @Override
    protected void engineInit(int mode, Key key, AlgorithmParameterSpec params, SecureRandom random)
        throws InvalidKeyException, InvalidAlgorithmParameterException {
      AlgorithmParameterSpec spec = params == null ? oaepDefault : params;
      cipher = setUp(cipher, transformation, this::make, c -> c.init(mode, key, spec, random));
    }

    @Override
    protected void engineInit(int mode, Key key, AlgorithmParameters params, SecureRandom random)
        throws InvalidKeyException, InvalidAlgorithmParameterException {
      if (params == null) {
        engineInit(mode, key, (AlgorithmParameterSpec) null, random);
        return;
      }
      cipher = setUp(cipher, transformation, this::make, c -> c.init(mode, key, params, random));
    }

    @Override
    protected byte[] engineUpdate(byte[] input, int offset, int len) {
      return cipher.update(input, offset, len);
    }

    @Override
    protected int engineUpdate(byte[] input, int offset, int len, byte[] output, int outputOffset)
        throws ShortBufferException {
      return cipher.update(input, offset, len, output, outputOffset);
    }

    @Override
    protected void engineUpdateAAD(byte[] src, int offset, int len) {
      cipher.updateAAD(src, offset, len);
    }

    @Override
    protected void engineUpdateAAD(ByteBuffer src) {
      cipher.updateAAD(src);
    }

    @Override
    protected byte[] engineDoFinal(byte[] input, int offset, int len)
        throws IllegalBlockSizeException, BadPaddingException {
      return cipher.doFinal(input, offset, len);
    }

    @Override
    protected int engineDoFinal(byte[] input, int offset, int len, byte[] output, int outputOffset)
        throws ShortBufferException, IllegalBlockSizeException, BadPaddingException {
      return cipher.doFinal(input, offset, len, output, outputOffset);
    }

    @Override
    protected byte[] engineWrap(Key key) throws IllegalBlockSizeException, InvalidKeyException {
      return cipher.wrap(key);
    }

    @Override
    protected Key engineUnwrap(byte[] wrapped, String algorithm, int type)
        throws InvalidKeyException, NoSuchAlgorithmException {
      return cipher.unwrap(wrapped, algorithm, type);
    }
  }

  // ---------------------------------------------------------------- Mac

  /** Mac.getInstance("HmacSHA256", "AndroidKeyStoreBCWorkaround") and the like. */
  public static final class MacOver extends MacSpi {
    private final String algorithm;
    private Mac mac;

    public MacOver() {
      this("HmacSHA256");
    }

    MacOver(String algorithm) {
      this.algorithm = algorithm;
    }

    private Mac make(Provider p) throws NoSuchAlgorithmException {
      return Mac.getInstance(algorithm, p);
    }

    @Override
    protected int engineGetMacLength() {
      return (mac != null ? mac : any(algorithm, this::make)).getMacLength();
    }

    @Override
    protected void engineInit(Key key, AlgorithmParameterSpec params)
        throws InvalidKeyException, InvalidAlgorithmParameterException {
      mac = setUp(mac, algorithm, this::make, m -> m.init(key, params));
    }

    @Override
    protected void engineUpdate(byte input) {
      mac.update(input);
    }

    @Override
    protected void engineUpdate(byte[] input, int offset, int len) {
      mac.update(input, offset, len);
    }

    @Override
    protected byte[] engineDoFinal() {
      return mac.doFinal();
    }

    @Override
    protected void engineReset() {
      if (mac != null) mac.reset();
    }
  }

  // ---------------------------------------------------------------- Signature

  /** Signature.getInstance("SHA256withECDSA", "AndroidKeyStoreBCWorkaround") and the like. */
  public static final class SignatureOver extends SignatureSpi {
    private final String algorithm;
    /** For "SHAxwithRSA/PSS": the JDK's RSASSA-PSS with Android's parameters. */
    private final PSSParameterSpec pss;
    /** Parameters the app set before the engine was chosen: applied to it when it is. */
    private AlgorithmParameterSpec params;
    private Signature signature;

    public SignatureOver() {
      this("SHA256withECDSA");
    }

    SignatureOver(String androidName) {
      if (androidName.endsWith("/PSS")) {
        String digest = switch (androidName) {
          case "SHA1withRSA/PSS" -> "SHA-1";
          case "SHA224withRSA/PSS" -> "SHA-224";
          case "SHA256withRSA/PSS" -> "SHA-256";
          case "SHA384withRSA/PSS" -> "SHA-384";
          default -> "SHA-512";
        };
        int saltLength = switch (digest) {
          case "SHA-1" -> 20;
          case "SHA-224" -> 28;
          case "SHA-256" -> 32;
          case "SHA-384" -> 48;
          default -> 64;
        };
        algorithm = "RSASSA-PSS";
        pss = new PSSParameterSpec(digest, "MGF1", new MGF1ParameterSpec(digest), saltLength, PSSParameterSpec.TRAILER_FIELD_BC);
      } else {
        algorithm = androidName;
        pss = null;
      }
    }

    private Signature make(Provider p) throws GeneralSecurityException {
      Signature s = Signature.getInstance(algorithm, p);
      if (params != null) {
        s.setParameter(params);
      } else if (pss != null) {
        s.setParameter(pss);
      }
      return s;
    }

    /**
     * Checked here, before an engine is chosen: a PSS signature takes PSS parameters whose digest and MGF1 digest are
     * its own (RSASSA-PSS, which does the work, would take any), or null for its defaults; the others take none.
     * Digests are told by name ("SHA-256" or "SHA256"), not by OID. A device's keystore signature takes no parameters
     * at all; Bouncy Castle's PSS takes the same, and OIDs too.
     */
    @Override
    protected void engineSetParameter(AlgorithmParameterSpec spec) throws InvalidAlgorithmParameterException {
      String name = pss == null ? algorithm : "SHA" + pss.getDigestAlgorithm().substring(4) + "withRSA/PSS";
      if (pss == null) {
        if (spec != null) throw new InvalidAlgorithmParameterException(name + " takes no parameters");
      } else if (spec != null) {
        if (!(spec instanceof PSSParameterSpec p)) throw new InvalidAlgorithmParameterException(name + " takes PSSParameterSpec");
        String digest = pss.getDigestAlgorithm();
        if (!sameDigest(p.getDigestAlgorithm(), digest)
            || !(p.getMGFParameters() instanceof MGF1ParameterSpec m) || !sameDigest(m.getDigestAlgorithm(), digest)) {
          throw new InvalidAlgorithmParameterException(name + " takes parameters with " + digest + " and MGF1 of it");
        }
      }
      if (signature != null) signature.setParameter(spec != null ? spec : pss);
      params = spec;
    }

    private static boolean sameDigest(String a, String b) {
      return a.replace("-", "").equalsIgnoreCase(b.replace("-", ""));
    }

    @Override
    protected void engineInitVerify(PublicKey key) throws InvalidKeyException {
      try {
        signature = setUp(signature, algorithm, this::make, s -> s.initVerify(key));
      } catch (InvalidAlgorithmParameterException e) {
        throw new InvalidKeyException(e.getMessage(), e);
      }
    }

    @Override
    protected void engineInitSign(PrivateKey key) throws InvalidKeyException {
      engineInitSign(key, null);
    }

    @Override
    protected void engineInitSign(PrivateKey key, SecureRandom random) throws InvalidKeyException {
      try {
        signature = setUp(signature, algorithm, this::make, s -> {
          if (random == null) s.initSign(key); else s.initSign(key, random);
        });
      } catch (InvalidAlgorithmParameterException e) {
        throw new InvalidKeyException(e.getMessage(), e);
      }
    }

    @Override
    protected void engineUpdate(byte b) throws SignatureException {
      signature.update(b);
    }

    @Override
    protected void engineUpdate(byte[] b, int off, int len) throws SignatureException {
      signature.update(b, off, len);
    }

    @Override
    protected byte[] engineSign() throws SignatureException {
      return signature.sign();
    }

    @Override
    protected boolean engineVerify(byte[] sigBytes) throws SignatureException {
      return signature.verify(sigBytes);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void engineSetParameter(String param, Object value) {
      throw new InvalidParameterException("no parameter " + param);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected Object engineGetParameter(String param) {
      throw new InvalidParameterException("no parameter " + param);
    }

    @Override
    protected AlgorithmParameters engineGetParameters() {
      return signature == null ? null : signature.getParameters();
    }
  }
}
