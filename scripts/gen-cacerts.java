import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.*;

/**
 * Writes the JDK's trusted root certificates as Android's root certificate folder: one PEM file per certificate, named
 * HASH.N where HASH is OpenSSL's `subject_hash_old` of the certificate's subject (the first four bytes of the MD5 of the
 * subject's DER, as a little-endian number, in 8 hex digits) and N counts certificates whose subjects share a hash.
 * That is the layout of /system/etc/security/cacerts and /apex/com.android.conscrypt/cacerts, which an app's native
 * TLS (Dart's dart:io in a Flutter app) reads through BoringSSL's hash-directory lookup; native/devicepaths.c shows
 * this folder at those paths (docs/internals/storage-and-device.md "system root certificates").
 *
 * <p>Usage: {@code java scripts/gen-cacerts.java OUT [CACERTS]}. CACERTS defaults to the running JDK's trust store. The
 * folder is built beside OUT and renamed into place, so a reader never sees half of it; OUT is left alone when it
 * already holds this trust store's certificates (a stamp file records the store's size and modification time).
 */
public class gen_cacerts {
  public static void main(String[] args) throws Exception {
    Path out = Path.of(args[0]).toAbsolutePath();
    Path store = args.length > 1 ? Path.of(args[1]) : Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
    String stamp = Files.size(store) + " " + Files.getLastModifiedTime(store).toMillis();
    Path stampFile = out.resolve(".stamp");
    if (Files.isRegularFile(stampFile) && Files.readString(stampFile).equals(stamp)) return;

    // A trust store has no password to read its certificates: passing none skips the integrity check only.
    KeyStore ks = KeyStore.getInstance(store.toFile(), (char[]) null);
    TreeMap<String, X509Certificate> byAlias = new TreeMap<>();  // sorted, so the same store gives the same names
    for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
      String alias = e.nextElement();
      Certificate c = ks.getCertificate(alias);
      if (c instanceof X509Certificate x && ks.isCertificateEntry(alias)) byAlias.put(alias, x);
    }
    if (byAlias.isEmpty()) throw new IOException(store + " holds no trusted certificates");

    Path tmp = out.resolveSibling(out.getFileName() + ".new");
    deleteTree(tmp);
    Files.createDirectories(tmp);
    Map<String, Integer> next = new HashMap<>();
    Base64.Encoder pem = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
    for (X509Certificate c : byAlias.values()) {
      byte[] md5 = MessageDigest.getInstance("MD5").digest(c.getSubjectX500Principal().getEncoded());
      int h = (md5[0] & 0xff) | (md5[1] & 0xff) << 8 | (md5[2] & 0xff) << 16 | (md5[3] & 0xff) << 24;
      String hash = String.format("%08x", h);
      int n = next.merge(hash, 1, Integer::sum) - 1;
      String body = "-----BEGIN CERTIFICATE-----\n" + pem.encodeToString(c.getEncoded()) + "\n-----END CERTIFICATE-----\n";
      Files.writeString(tmp.resolve(hash + "." + n), body, StandardCharsets.US_ASCII);
    }
    Files.writeString(tmp.resolve(".stamp"), stamp);
    deleteTree(out);
    Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE);
    System.out.println("cacerts: " + byAlias.size() + " certificates in " + out);
  }

  private static void deleteTree(Path p) throws IOException {
    if (!Files.exists(p)) return;
    try (var walk = Files.walk(p)) {
      for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(f);
    }
  }
}
