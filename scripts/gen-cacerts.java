import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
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
 * <p>Usage: {@code java scripts/gen-cacerts.java OUT SCRIPT [CACERTS]}. SCRIPT is this file's own path (a source-file
 * program cannot ask for it). CACERTS defaults to the running JDK's trust store. OUT is left alone when its {@code .stamp}
 * file holds the SHA-256 of SCRIPT's bytes followed by CACERTS's bytes, so a changed generator or trust store rebuilds it;
 * scripts/build.sh computes the same value in bash ({@code cat SCRIPT CACERTS | shasum -a 256}) and skips starting this
 * program when it matches.
 *
 * <p>The folder is written to a uniquely named folder beside OUT, so two runs never touch each other's files, and moved
 * into place: OUT is renamed away (to another unique name) and the new folder renamed to OUT, then the old folder is
 * deleted. A reader opening OUT's files by path sees either the old folder, the new one, or, for the instant between the
 * two renames, no folder (a directory cannot be renamed over a non-empty one, so there is no single atomic swap; about
 * 1 ms measured): a certificate opened in that instant is not found, and DevicePaths.systemCerts maps the path whether
 * or not the folder is there, so a launch in that instant still gets the new folder. Files already open stay readable.
 * Runs that overlap each end with one complete folder as OUT. A run killed by a signal leaves its uniquely named
 * folders behind; the next run that rebuilds the folder (its stamp differs) deletes those more than an hour old (a
 * concurrent run's are seconds old: an old folder is given the current time as it is moved aside), and
 * scripts/package-release.sh leaves them out of a package.
 */
public class gen_cacerts {
  public static void main(String[] args) throws Exception {
    Path out = Path.of(args[0]).toAbsolutePath();
    Path script = Path.of(args[1]);
    Path store = args.length > 2 ? Path.of(args[2]) : Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    sha.update(Files.readAllBytes(script));
    sha.update(Files.readAllBytes(store));
    String stamp = HexFormat.of().formatHex(sha.digest());
    Path stampFile = out.resolve(".stamp");
    if (Files.isRegularFile(stampFile) && Files.readString(stampFile).strip().equals(stamp)) return;

    // A trust store has no password to read its certificates: passing none skips the integrity check only.
    KeyStore ks = KeyStore.getInstance(store.toFile(), (char[]) null);
    TreeMap<String, X509Certificate> byAlias = new TreeMap<>();  // sorted, so the same store gives the same names
    for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
      String alias = e.nextElement();
      Certificate c = ks.getCertificate(alias);
      if (c instanceof X509Certificate x && ks.isCertificateEntry(alias)) byAlias.put(alias, x);
    }
    if (byAlias.isEmpty()) throw new IOException(store + " holds no trusted certificates");

    Path parent = out.getParent();
    Files.createDirectories(parent);
    deleteLeftovers(parent, out.getFileName().toString());
    // createTempDirectory makes the folder private to the user; the folder is shared like any other build output.
    Path tmp = Files.createTempDirectory(parent, out.getFileName() + ".new.");
    List<Path> aside = new ArrayList<>();
    try {
      Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rwxr-xr-x"));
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
      // rename(2) cannot replace a non-empty folder: when OUT holds one (an earlier build's, or a concurrent run's), move
      // it aside under a name of its own and try again.
      for (int attempt = 0; ; attempt++) {
        try {
          Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE);
          break;
        } catch (IOException e) {
          if (attempt == 10) throw e;
          Path to = parent.resolve(out.getFileName() + ".old." + UUID.randomUUID());
          try {
            // A rename keeps the folder's time, often days old: stamp it now, so a concurrent run's leftover cleanup
            // does not take the folder this run is about to delete itself for a killed run's.
            Files.setLastModifiedTime(out, FileTime.fromMillis(System.currentTimeMillis()));
            Files.move(out, to, StandardCopyOption.ATOMIC_MOVE);
            aside.add(to);
          } catch (NoSuchFileException gone) {
            // OUT is not there (never was, or a concurrent run moved it): the next attempt finds it free
          }
        }
      }
    } finally {
      deleteTree(tmp);  // nothing is left to delete once the folder was moved
      for (Path p : aside) deleteTree(p);
    }
    System.out.println("cacerts: " + byAlias.size() + " certificates in " + out);
  }

  /** Folders of runs killed before their finally ran: NAME.new.* and NAME.old.*, older than an hour. */
  private static void deleteLeftovers(Path parent, String name) throws IOException {
    long hourAgo = System.currentTimeMillis() - 3_600_000;
    try (var list = Files.list(parent)) {
      for (Path p : list.toList()) {
        String f = p.getFileName().toString();
        if (!(f.startsWith(name + ".new.") || f.startsWith(name + ".old."))) continue;
        try {
          if (Files.getLastModifiedTime(p).toMillis() < hourAgo) deleteTree(p);
        } catch (IOException | UncheckedIOException gone) {
          // another run deleted or moved it (Files.walk reports that unchecked)
        }
      }
    }
  }

  private static void deleteTree(Path p) throws IOException {
    if (!Files.exists(p)) return;
    try (var walk = Files.walk(p)) {
      for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(f);
    }
  }
}
