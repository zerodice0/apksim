package dev.apksim.serve;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/**
 * Checks what {@link ApkSigners} says of APKs whose key was rotated (scripts/check-apk-rotation.sh makes them): the new
 * key signs, the old one is its history. Arguments: the old certificate, the new one (DER files) and the APKs.
 */
final class ApkRotationCheck {
  private ApkRotationCheck() {}

  public static void main(String[] a) throws Exception {
    byte[] old = Files.readAllBytes(Path.of(a[0])), current = Files.readAllBytes(Path.of(a[1]));
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(current));
    int failures = 0;
    for (int i = 2; i < a.length; i++) {
      Path apk = Path.of(a[i]);
      ApkSigners.Certificates c = ApkSigners.certificatesOf(apk);
      boolean signer = c.certs().size() == 1 && java.util.Arrays.equals(c.certs().get(0), current);
      boolean history = c.lineage().size() == 2 && java.util.Arrays.equals(c.lineage().get(0), old)
          && java.util.Arrays.equals(c.lineage().get(1), current);
      ApkSigners.Signers verified = ApkSigners.of(apk);
      boolean same = verified.certs().equals(List.of(digest));
      boolean ok = signer && history && same;
      System.out.println((ok ? "ok   " : "FAIL ") + apk.getFileName() + ": signs with the new key " + signer
          + ", history old then new " + history + ", verified signer is the new one " + same + " (" + c.scheme() + ")");
      if (!ok) failures++;
    }
    System.exit(failures == 0 ? 0 : 1);
  }
}
