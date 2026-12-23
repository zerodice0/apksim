package dev.apksim.gms.signin;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.Consumer;

/**
 * The RSA key that signs the fake ID tokens, and its public half as a JWKS for a test server. One per computer, in
 * apksim's user settings folder (the launcher names the file), outside every data slot and recording; a PKCS#8 PEM file
 * that only its user reads. JDK types only: the launcher also runs {@link #main} on a plain JVM, to make the file before
 * an instance's sandbox, which may only read it, and for `apksim gms-jwks`.
 */
public final class TestKeys {
  private final String file;
  private final Consumer<String> log;
  private RSAPrivateCrtKey key;
  private String kid;
  private String jwks;

  /** {@code file}: null when the launch named none. Nothing is read or made until the first use. */
  TestKeys(String file, Consumer<String> log) {
    this.file = file;
    this.log = log;
  }

  /** The key's ID: its JWK thumbprint (RFC 7638). */
  synchronized String kid() {
    load();
    return kid;
  }

  /** One line. */
  synchronized String jwks() {
    load();
    return jwks;
  }

  /** RS256. */
  synchronized byte[] sign(byte[] data) {
    load();
    try {
      Signature signature = Signature.getInstance("SHA256withRSA");
      signature.initSign(key);
      signature.update(data);
      return signature.sign();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The file's key; where it cannot be read or made (a sandbox that refuses it, a damaged file), one for this process,
   * so that sign-in still answers, and the log says that a server given the file's JWKS rejects its tokens.
   */
  private void load() {
    if (key != null) return;
    try {
      if (file == null) throw new IOException("this launch names no key file");
      use(open(Path.of(file)));
    } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
      log.accept("WARNING: cannot read or make the test key " + file + " (" + e + "). ID tokens are signed with a "
          + "temporary key instead: a server given `apksim gms-jwks` REJECTS them, and only this instance's "
          + "`gms signin jwks` gives their public key");
      try {
        use((RSAPrivateCrtKey) generator().generateKeyPair().getPrivate());
      } catch (NoSuchAlgorithmException impossible) {
        throw new AssertionError(impossible);
      }
    }
  }

  private void use(RSAPrivateCrtKey key) throws NoSuchAlgorithmException {
    String n = base64(key.getModulus());
    String e = base64(key.getPublicExponent());
    // RFC 7638: the required members, in this order.
    byte[] members = ("{\"e\":\"" + e + "\",\"kty\":\"RSA\",\"n\":\"" + n + "\"}").getBytes(StandardCharsets.US_ASCII);
    kid = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(members));
    jwks = "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\"" + kid + "\",\"n\":\"" + n
        + "\",\"e\":\"" + e + "\"}]}";
    this.key = key;
  }

  /** The number's bytes, unsigned, as a JWK has them. */
  private static String base64(BigInteger number) {
    byte[] bytes = number.toByteArray();
    if (bytes.length > 1 && bytes[0] == 0) bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static KeyPairGenerator generator() throws NoSuchAlgorithmException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    return generator;
  }

  /** The file's key, made first when there is none. */
  private static RSAPrivateCrtKey open(Path file) throws IOException, GeneralSecurityException {
    if (!Files.exists(file)) make(file);
    String base64 = Files.readString(file).replaceAll("-----[A-Z ]+-----", "");
    var key = KeyFactory.getInstance("RSA")
        .generatePrivate(new PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(base64)));
    if (key instanceof RSAPrivateCrtKey rsa) return rsa;
    throw new GeneralSecurityException("not an RSA private key with its public exponent");
  }

  /** Written whole and then linked into place: of two processes making it at once, both read the one that won. */
  private static void make(Path file) throws IOException, GeneralSecurityException {
    String pem = "-----BEGIN PRIVATE KEY-----\n"
        + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(generator().generateKeyPair().getPrivate().getEncoded())
        + "\n-----END PRIVATE KEY-----\n";
    Path dir = file.toAbsolutePath().getParent();
    // Not createDirectories alone: it refuses a folder that is a link (a settings folder kept among dotfiles).
    if (!Files.isDirectory(dir)) Files.createDirectories(dir);
    Path temp = Files.createTempFile(dir, ".gms-signin-key", ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      Files.writeString(temp, pem);
      try {
        Files.createLink(file, temp);
      } catch (FileAlreadyExistsException e) {
        // Another process's, which open reads.
      }
    } finally {
      Files.delete(temp);
    }
  }

  /** {@code FILE}: makes the key if there is none and prints its JWKS. Never a temporary key: it fails instead. */
  public static void main(String[] args) {
    try {
      TestKeys keys = new TestKeys(args[0], line -> {});
      keys.use(open(Path.of(args[0])));
      System.out.println(keys.jwks);
    } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
      System.err.println("apksim: cannot use the test key " + args[0] + ": " + e);
      System.exit(1);
    }
  }
}
