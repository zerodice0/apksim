package dev.apksim.gms.signin;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import dev.apksim.gms.Gms;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.StringJoiner;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The passkeys made for this app: an EC P-256 key pair per relying party and user. Requests and answers are WebAuthn's
 * JSON, as Credential Manager carries them; the attestation is "none" and the signature counter stays 0. Whether the
 * relying party's site names the app (Digital Asset Links) is not looked at.
 */
final class Passkeys {
  /** The request failed with a WebAuthn DOM error; domError is androidx.credentials' name for it. */
  static final class Refused extends Exception {
    private static final long serialVersionUID = 1;
    final String domError;

    Refused(String domError, String message) {
      super(message);
      this.domError = "androidx.credentials.TYPE_" + domError;
    }
  }

  /** COSE's ES256, the one algorithm made. */
  private static final int ES256 = -7;
  /** authenticatorData's flags: user present, user verified, attested credential data included. */
  private static final int USER_PRESENT = 0x01;
  private static final int USER_VERIFIED = 0x04;
  private static final int ATTESTED = 0x40;
  private static final String PROVIDER = "SunEC";  // by name: the app may put its own providers first

  private final Gms gms;
  private final PrivateList saved;

  private Passkeys(Gms gms) {
    this.gms = gms;
    saved = new PrivateList(gms, "passkeys.json");
  }

  static Passkeys of(Gms gms) {
    return gms.state(Passkeys.class, () -> new Passkeys(gms));
  }

  /** The relying party a request names, for the log. */
  static String rpId(String requestJson) {
    try {
      JSONObject request = new JSONObject(requestJson);
      JSONObject rp = request.optJSONObject("rp");
      return rp != null ? rp.optString("id") : request.optString("rpId");
    } catch (JSONException e) {
      return "?";
    }
  }

  /** Makes a passkey, replacing the same user's at the same relying party; answers a RegistrationResponseJSON. */
  synchronized String register(String requestJson) throws Refused, GeneralSecurityException {
    String rpId;
    String userId;
    String userName;
    String challenge;
    List<String> excluded;
    try {
      JSONObject request = new JSONObject(requestJson);
      rpId = request.getJSONObject("rp").getString("id");
      JSONObject user = request.getJSONObject("user");
      userId = base64url(user.getString("id"));
      userName = user.getString("name");
      challenge = base64url(request.getString("challenge"));
      JSONArray algorithms = request.optJSONArray("pubKeyCredParams");
      boolean es256 = algorithms == null || algorithms.length() == 0;  // WebAuthn's default includes it
      for (int i = 0; !es256 && i < algorithms.length(); i++) es256 = algorithms.getJSONObject(i).optInt("alg") == ES256;
      if (!es256) throw new Refused("NOT_SUPPORTED_ERROR", "apksim makes ES256 passkeys only");
      excluded = ids(request.optJSONArray("excludeCredentials"));
    } catch (JSONException | IllegalArgumentException e) {
      throw new Refused("DATA_ERROR", "not a WebAuthn creation request: " + e.getMessage());
    }
    if (!excluded.isEmpty() && find(rpId, excluded) != null) {
      throw new Refused("INVALID_STATE_ERROR", "a passkey of excludeCredentials is already saved for " + rpId);
    }

    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", PROVIDER);
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair pair = generator.generateKeyPair();
    byte[] id = new byte[16];
    new SecureRandom().nextBytes(id);
    String credentialId = encode(id);

    ByteArrayOutputStream data = authenticatorData(rpId, USER_PRESENT | USER_VERIFIED | ATTESTED);
    data.writeBytes(new byte[16]);  // AAGUID
    data.write(0);
    data.write(id.length);
    data.writeBytes(id);
    data.writeBytes(coseKey((ECPublicKey) pair.getPublic()));
    byte[] authData = data.toByteArray();

    ByteArrayOutputStream attestation = new ByteArrayOutputStream();  // CBOR {fmt: "none", attStmt: {}, authData}
    attestation.write(0xa3);
    cborText(attestation, "fmt");
    cborText(attestation, "none");
    cborText(attestation, "attStmt");
    attestation.write(0xa0);
    cborText(attestation, "authData");
    attestation.write(0x58);  // a byte string of fewer than 256
    attestation.write(authData.length);
    attestation.writeBytes(authData);

    try {
      String response = credential(credentialId, new JSONObject()
          .put("clientDataJSON", encode(clientData("webauthn.create", challenge)))
          .put("attestationObject", encode(attestation.toByteArray()))
          .put("authenticatorData", encode(authData))
          .put("publicKey", encode(pair.getPublic().getEncoded()))
          .put("publicKeyAlgorithm", ES256)
          .put("transports", new JSONArray().put("internal")));
      saved.entries().removeIf(k -> k.optString("rpId").equals(rpId) && k.optString("userId").equals(userId));
      saved.entries().add(new JSONObject().put("rpId", rpId).put("userId", userId).put("userName", userName)
          .put("id", credentialId).put("key", encode(pair.getPrivate().getEncoded())));
      saved.save();
      return response;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** An AuthenticationResponseJSON from the newest passkey the request allows, or null when there is none. */
  synchronized String signIn(String requestJson) throws Refused, GeneralSecurityException {
    String rpId;
    String challenge;
    List<String> allowed;
    try {
      JSONObject request = new JSONObject(requestJson);
      rpId = request.getString("rpId");
      challenge = base64url(request.getString("challenge"));
      allowed = ids(request.optJSONArray("allowCredentials"));
    } catch (JSONException | IllegalArgumentException e) {
      throw new Refused("DATA_ERROR", "not a WebAuthn request: " + e.getMessage());
    }
    Found found = find(rpId, allowed);
    if (found == null) return null;
    JSONObject passkey = found.passkey();
    byte[] authData = authenticatorData(rpId, USER_PRESENT | USER_VERIFIED).toByteArray();
    byte[] clientData = clientData("webauthn.get", challenge);
    Signature signature = Signature.getInstance("SHA256withECDSA", PROVIDER);
    signature.initSign(found.key());
    signature.update(authData);
    signature.update(sha256(clientData));
    try {
      return credential(passkey.optString("id"), new JSONObject()
          .put("clientDataJSON", encode(clientData))
          .put("authenticatorData", encode(authData))
          .put("signature", encode(signature.sign()))
          .put("userHandle", passkey.optString("userId")));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** One line: each passkey's relying party, user and credential ID. */
  synchronized String list() {
    StringJoiner line = new StringJoiner(", ");
    line.setEmptyValue("no passkeys");
    for (JSONObject k : saved.entries()) {
      line.add((k.optString("rpId") + " " + k.optString("userName")).replaceAll("[\\r\\n]+", " ") + " "
          + k.optString("id"));
    }
    return line.toString();
  }

  synchronized void clear() {
    saved.entries().clear();
    saved.save();
  }

  private record Found(JSONObject passkey, PrivateKey key) {}

  /**
   * The newest passkey of the relying party with one of these IDs (empty: any), or null. A saved one whose ID or key is
   * damaged counts as absent.
   */
  private Found find(String rpId, List<String> ids) throws GeneralSecurityException {
    KeyFactory factory = KeyFactory.getInstance("EC", PROVIDER);
    List<JSONObject> entries = saved.entries();
    for (int i = entries.size() - 1; i >= 0; i--) {
      JSONObject k = entries.get(i);
      String id = k.optString("id");
      if (!k.optString("rpId").equals(rpId) || !ids.isEmpty() && !ids.contains(id)) continue;
      try {
        byte[] key = Base64.getUrlDecoder().decode(k.optString("key"));
        if (!id.isEmpty()) return new Found(k, factory.generatePrivate(new PKCS8EncodedKeySpec(key)));
      } catch (IllegalArgumentException | InvalidKeySpecException e) {
        // Logged below, without e.
      }
      gms.log("signin", "passkeys.json: a damaged passkey of " + rpId + " ignored");
    }
    return null;
  }

  /** The credential IDs of a descriptor list. */
  private static List<String> ids(JSONArray descriptors) throws JSONException {
    List<String> ids = new ArrayList<>();
    if (descriptors == null) return ids;
    for (int i = 0; i < descriptors.length(); i++) ids.add(base64url(descriptors.getJSONObject(i).getString("id")));
    return ids;
  }

  private static String credential(String id, JSONObject response) throws JSONException {
    return new JSONObject().put("id", id).put("rawId", id).put("type", "public-key")
        .put("authenticatorAttachment", "platform").put("response", response)
        .put("clientExtensionResults", new JSONObject()).toString();
  }

  private byte[] clientData(String type, String challenge) throws GeneralSecurityException {
    try {
      return new JSONObject().put("type", type).put("challenge", challenge).put("origin", origin()).toString()
          .getBytes(StandardCharsets.UTF_8);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** An Android app's WebAuthn origin: its signing certificate's SHA-256. */
  private String origin() throws GeneralSecurityException {
    Application app = gms.app();
    PackageInfo info;
    try {
      info = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);  // the app's own package
    }
    android.content.pm.Signature[] signers =
        info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    if (signers == null || signers.length == 0) throw new GeneralSecurityException("the APK has no signing certificate");
    return "android:apk-key-hash:" + encode(sha256(signers[0].toByteArray()));
  }

  /** rpIdHash, flags and a signature counter of 0, which WebAuthn takes as no counter. */
  private static ByteArrayOutputStream authenticatorData(String rpId, int flags) throws GeneralSecurityException {
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    data.writeBytes(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
    data.write(flags);
    data.writeBytes(new byte[4]);
    return data;
  }

  /** The COSE_Key of a P-256 public key: {kty: EC2, alg: ES256, crv: P-256, x, y} in canonical CBOR. */
  private static byte[] coseKey(ECPublicKey key) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(77);
    out.writeBytes(new byte[] {(byte) 0xa5, 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21, 0x58, 32});
    out.writeBytes(coordinate(key.getW().getAffineX()));
    out.writeBytes(new byte[] {0x22, 0x58, 32});
    out.writeBytes(coordinate(key.getW().getAffineY()));
    return out.toByteArray();
  }

  private static byte[] coordinate(BigInteger value) {
    byte[] bytes = value.toByteArray();
    byte[] out = new byte[32];
    int length = Math.min(bytes.length, 32);  // 33 with a sign byte
    System.arraycopy(bytes, bytes.length - length, out, 32 - length, length);
    return out;
  }

  /** A CBOR text string of fewer than 24 ASCII characters. */
  private static void cborText(ByteArrayOutputStream out, String text) {
    out.write(0x60 + text.length());
    out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] sha256(byte[] bytes) throws GeneralSecurityException {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }

  private static String encode(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** The request's base64url value without padding; throws IllegalArgumentException for anything else. */
  private static String base64url(String value) {
    return encode(Base64.getUrlDecoder().decode(value));
  }
}
