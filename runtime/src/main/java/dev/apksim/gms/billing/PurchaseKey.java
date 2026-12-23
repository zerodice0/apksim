package dev.apksim.gms.billing;

import dev.apksim.gms.Gms;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The key of --billing-key (-Dapksim.billingKey): purchases are signed with it as Play signs them with the app's key, so
 * an app that checks the signature against this key's public half accepts them. The file is only read and the key is
 * saved nowhere. The app runs in this process, so it can learn the path and read the file: it is a key for testing.
 */
final class PurchaseKey {
  private static final Pattern PEM = Pattern.compile(
      "-----BEGIN (RSA )?PRIVATE KEY-----(.*?)-----END (?:RSA )?PRIVATE KEY-----", Pattern.DOTALL);

  /** Null without the option. */
  private final PrivateKey key;

  private PurchaseKey(PrivateKey key) {
    this.key = key;
  }

  static PurchaseKey of(Gms gms) {
    return gms.state(PurchaseKey.class, PurchaseKey::load);
  }

  private static PurchaseKey load() {
    String file = System.getProperty("apksim.billingKey");
    if (file == null) return new PurchaseKey(null);
    try {
      return new PurchaseKey(parse(Files.readAllBytes(Path.of(file))));
    } catch (IOException e) {
      throw new IllegalArgumentException("bad --billing-key " + file + ": " + e + " (on a Mac, apksim's sandbox does not"
          + " let an instance read ~/.ssh, ~/.config, ~/Documents, ~/Desktop and other private folders: move the file)", e);
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new IllegalArgumentException(
          "bad --billing-key " + file + ": not an unencrypted RSA private key (PEM, or PKCS#8 DER)", e);
    }
  }

  private static PrivateKey parse(byte[] file) throws GeneralSecurityException {
    Matcher pem = PEM.matcher(new String(file, StandardCharsets.ISO_8859_1));
    byte[] der = file;
    if (pem.find()) {
      der = Base64.getMimeDecoder().decode(pem.group(2));
      if (pem.group(1) != null) der = pkcs8(der);
    }
    return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
  }

  /**
   * PKCS#8 around the PKCS#1 key of a "BEGIN RSA PRIVATE KEY" file (what some openssl versions write): version 0, the
   * rsaEncryption algorithm, the key as an OCTET STRING.
   */
  private static byte[] pkcs8(byte[] pkcs1) {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.writeBytes(new byte[] {0x02, 0x01, 0x00, 0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
        (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00});
    der(body, 0x04, pkcs1);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    der(out, 0x30, body.toByteArray());
    return out.toByteArray();
  }

  /** One DER value of up to 65535 bytes (a longer one makes a key that does not parse). */
  private static void der(ByteArrayOutputStream out, int tag, byte[] value) {
    out.write(tag);
    int length = value.length;
    if (length > 255) {
      out.write(0x82);
      out.write(length >> 8);
    } else if (length > 127) {
      out.write(0x81);
    }
    out.write(length);
    out.writeBytes(value);
  }

  /** Whether purchases are signed. */
  boolean signs() {
    return key != null;
  }

  /**
   * INAPP_DATA_SIGNATURE of a purchase's INAPP_PURCHASE_DATA: base64 of SHA1withRSA over its UTF-8 bytes, as Play's;
   * empty without --billing-key.
   */
  String sign(String data) {
    if (key == null) return "";
    try {
      Signature signature = Signature.getInstance("SHA1withRSA");
      signature.initSign(key);
      signature.update(data.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder().encodeToString(signature.sign());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
