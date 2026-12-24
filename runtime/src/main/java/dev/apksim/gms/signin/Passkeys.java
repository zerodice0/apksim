package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.URI;
import java.nio.ByteBuffer;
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
import java.util.Locale;
import java.util.StringJoiner;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The passkeys made for this app: an EC P-256 key pair per relying party and user, on the device (synced, as Google
 * Password Manager's) or on a virtual security key (`gms signin securitykey`). Requests and answers are WebAuthn's JSON,
 * as Credential Manager carries them; the attestation is "none".
 *
 * <p>As on a device, the relying party's site has to name the app (Digital Asset Links, AssetLinks) for a passkey to be
 * made or used; so register and signIn fetch and are not for the main thread. A site that cannot be asked allows only
 * the sign-in with a passkey made while it named this app. A browser that asks for a web origin is not asked of the site.
 */
final class Passkeys implements RestartState.Holder {
  /** The request failed with a WebAuthn DOM error (domError: androidx.credentials' name for it), or was canceled. */
  static final class Refused extends Exception {
    private static final long serialVersionUID = 1;
    final String domError;
    /** The site does not vouch for the app: other options of the request may still answer, as on a device. */
    final boolean unverified;
    /** Nothing could answer and the user gave up: not a DOM error. */
    final boolean canceled;

    Refused(String domError, String message) {
      this(domError, message, false, false);
    }

    private Refused(String domError, String message, boolean unverified, boolean canceled) {
      super(message);
      this.domError = "androidx.credentials.TYPE_" + domError;
      this.unverified = unverified;
      this.canceled = canceled;
    }

    static Refused unverified(String domError, String message) {
      return new Refused(domError, message, true, false);
    }

    static Refused canceled(String message) {
      return new Refused("NOT_ALLOWED_ERROR", message, false, true);
    }
  }

  /**
   * A browser's: the web origin it asks for, and the hash it made of its own clientDataJSON. Both null for an app's own
   * request.
   */
  record Caller(String origin, byte[] clientDataHash) {}

  /** COSE's ES256, the one algorithm made. */
  private static final int ES256 = -7;
  /** authenticatorData's flags. */
  private static final int USER_PRESENT = 0x01;
  private static final int USER_VERIFIED = 0x04;
  /** A synced passkey's: it may be backed up, and is. */
  private static final int BACKUP_ELIGIBLE = 0x08;
  private static final int BACKED_UP = 0x10;
  private static final int ATTESTED = 0x40;
  private static final String PROVIDER = "SunEC";  // by name: the app may put its own providers first

  private final Gms gms;
  private final PrivateList synced;
  private final PrivateList onKey;
  /** The security key: null when none is connected, else whether it can verify the user (it has a PIN). */
  private Boolean keyVerifies;

  private Passkeys(Gms gms) {
    this.gms = gms;
    synced = new PrivateList(gms, "passkeys.json");
    onKey = new PrivateList(gms, "securitykey.json");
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

  /** The security key is as connected after the app's restart as before: its credentials are kept in the slot. */
  @Override
  public synchronized List<String> restartCommands() {
    return keyVerifies == null ? List.of() : List.of("gms signin securitykey connect" + (keyVerifies ? "" : " no-uv"));
  }

  /** `gms signin securitykey connect`: verifies, when the key has a PIN. */
  synchronized void connectKey(boolean verifies) {
    keyVerifies = verifies;
  }

  synchronized void disconnectKey() {
    keyVerifies = null;
  }

  synchronized String keyStatus() {
    return keyVerifies == null ? "disconnected" : keyVerifies ? "connected" : "connected, without user verification";
  }

  /** `gms signin securitykey reset`: the key forgets its credentials. */
  synchronized void resetKey() {
    onKey.entries().clear();
    onKey.save();
  }

  /** What a creation request asks for, as far as it is acted on. */
  private record Creation(String rpId, String userId, String userName, String challenge, List<String> excluded,
      String attachment, String residentKey, String verification, JSONObject extensions) {}

  /** A creation request that can be carried out; create() makes the passkey. */
  final class Registration {
    private final Creation asked;
    private final Caller caller;
    private final boolean securityKey;

    private Registration(Creation asked, Caller caller, boolean securityKey) {
      this.asked = asked;
      this.caller = caller;
      this.securityKey = securityKey;
    }

    String label() {
      return asked.userName() + (securityKey ? " (security key)" : " (passkey)");
    }

    /** Makes the passkey, replacing the same user's at the same relying party; answers a RegistrationResponseJSON. */
    String create() throws Refused, GeneralSecurityException {
      try {
        return make(asked, caller);
      } catch (JSONException | IllegalArgumentException e) {
        throw new Refused("DATA_ERROR", "not a WebAuthn creation request: " + e.getMessage());
      }
    }
  }

  /** Checks a creation request as far as can be before the user agrees. Not for the main thread: the site is asked. */
  Registration registration(String requestJson, Caller caller) throws Refused, GeneralSecurityException {
    Creation creation;
    try {
      JSONObject request = new JSONObject(requestJson);
      String rpId = request.getJSONObject("rp").getString("id");
      JSONObject user = request.getJSONObject("user");
      JSONArray algorithms = request.optJSONArray("pubKeyCredParams");
      boolean es256 = algorithms == null || algorithms.length() == 0;  // WebAuthn's default includes it
      for (int i = 0; !es256 && i < algorithms.length(); i++) es256 = algorithms.getJSONObject(i).optInt("alg") == ES256;
      if (!es256) throw new Refused("NOT_SUPPORTED_ERROR", "apksim makes ES256 passkeys only");
      JSONObject selection = request.optJSONObject("authenticatorSelection");
      if (selection == null) selection = new JSONObject();
      String residentKey = selection.optString("residentKey", selection.optBoolean("requireResidentKey") ? "required" : "");
      JSONObject extensions = request.optJSONObject("extensions");
      creation = new Creation(rpId, base64url(user.getString("id")), user.getString("name"),
          base64url(request.getString("challenge")), ids(request.optJSONArray("excludeCredentials")),
          selection.optString("authenticatorAttachment"), residentKey, selection.optString("userVerification"),
          extensions == null ? new JSONObject() : extensions);
    } catch (JSONException | IllegalArgumentException e) {
      throw new Refused("DATA_ERROR", "not a WebAuthn creation request: " + e.getMessage());
    }
    if (vouched(creation.rpId(), caller) != AssetLinks.Site.LISTED) {
      throw Refused.unverified("DATA_ERROR", "RP ID cannot be validated.");
    }
    return new Registration(creation, caller, onSecurityKey(creation));
  }

  /** Whether the request's passkey goes on the security key; refuses what the authenticator cannot do. */
  private synchronized boolean onSecurityKey(Creation asked) throws Refused, GeneralSecurityException {
    boolean securityKey = switch (asked.attachment()) {
      case "platform" -> false;
      case "cross-platform" -> {
        if (keyVerifies == null) {
          throw Refused.canceled("no security key is connected (gms signin securitykey connect)");
        }
        yield true;
      }
      default -> keyVerifies != null;
    };
    if (!asked.excluded().isEmpty()
        && !find(securityKey ? onKey : synced, asked.rpId(), asked.excluded(), false).isEmpty()) {
      throw new Refused("INVALID_STATE_ERROR", "a passkey of excludeCredentials is already saved for " + asked.rpId());
    }
    verified(securityKey, asked.verification());
    JSONObject largeBlob = asked.extensions().optJSONObject("largeBlob");
    if (largeBlob != null) {
      if (largeBlob.has("read") || largeBlob.has("write")) {
        throw new Refused("NOT_SUPPORTED_ERROR", "largeBlob read and write are for signing in");
      }
      // Stored with a discoverable credential only (CTAP 2.1).
      if (!resident(securityKey, asked) && largeBlob.optString("support").equals("required")) {
        throw new Refused("NOT_SUPPORTED_ERROR", "largeBlob needs a discoverable credential on this authenticator");
      }
    }
    JSONObject prf = asked.extensions().optJSONObject("prf");
    if (prf != null && prf.has("evalByCredential")) {
      throw new Refused("NOT_SUPPORTED_ERROR", "prf evalByCredential is for signing in");
    }
    if (prf != null) checkEval(prf.optJSONObject("eval"));
    return securityKey;
  }

  /** A discoverable credential: always the device's, a security key's when asked for. */
  private static boolean resident(boolean securityKey, Creation asked) {
    return !securityKey || asked.residentKey().equals("required") || asked.residentKey().equals("preferred");
  }

  private synchronized String make(Creation asked, Caller caller)
      throws Refused, GeneralSecurityException, JSONException {
    boolean securityKey = onSecurityKey(asked);  // again: the key may have been taken out since
    PrivateList list = securityKey ? onKey : synced;
    boolean verified = verified(securityKey, asked.verification());
    boolean resident = resident(securityKey, asked);
    JSONObject outputs = new JSONObject();
    if (asked.extensions().optBoolean("credProps")) outputs.put("credProps", new JSONObject().put("rk", resident));
    if (asked.extensions().optJSONObject("largeBlob") != null) outputs.put("largeBlob", new JSONObject().put("supported", resident));
    JSONObject prf = asked.extensions().optJSONObject("prf");

    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", PROVIDER);
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair pair = generator.generateKeyPair();
    byte[] id = new byte[16];
    new SecureRandom().nextBytes(id);
    String credentialId = encode(id);
    if (prf != null) {
      JSONObject output = new JSONObject().put("enabled", true);
      JSONObject eval = prf.optJSONObject("eval");
      if (eval != null) output.put("results", prfResults(pair.getPrivate(), eval));
      outputs.put("prf", output);
    }

    int flags = USER_PRESENT | (verified ? USER_VERIFIED : 0) | (securityKey ? 0 : BACKUP_ELIGIBLE | BACKED_UP);
    ByteArrayOutputStream data = authenticatorData(asked.rpId(), flags | ATTESTED, 0);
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

    String response = credential(credentialId, securityKey, new JSONObject()
        .put("clientDataJSON", encode(clientData("webauthn.create", asked.challenge(), caller)))
        .put("attestationObject", encode(attestation.toByteArray()))
        .put("authenticatorData", encode(authData))
        .put("publicKey", encode(pair.getPublic().getEncoded()))
        .put("publicKeyAlgorithm", ES256)
        .put("transports", new JSONArray().put(securityKey ? "usb" : "internal")), outputs);
    JSONObject entry = new JSONObject().put("rpId", asked.rpId()).put("userId", asked.userId())
        .put("userName", asked.userName()).put("id", credentialId)
        .put("key", encode(pair.getPrivate().getEncoded())).put("rk", resident);
    if (caller.origin() == null) entry.put("verified", origin());
    if (!securityKey) entry.put("backup", true);  // what it is registered as, a sign-in has to say too
    if (resident) {
      list.entries().removeIf(k -> k.optString("rpId").equals(asked.rpId())
          && k.optString("userId").equals(asked.userId()) && k.optBoolean("rk", true));
    }
    list.entries().add(entry);
    list.save();
    return response;
  }

  /** What a sign-in request asks for, as far as it is acted on. */
  private record Assertion(String rpId, String challenge, List<String> allowed, String verification,
      JSONObject extensions) {}

  /** A passkey that can answer a sign-in request; sign() gives the AuthenticationResponseJSON. */
  final class Offer {
    private final Assertion asked;
    private final Caller caller;
    private final Found found;
    private final boolean securityKey;

    private Offer(Assertion asked, Caller caller, Found found, boolean securityKey) {
      this.asked = asked;
      this.caller = caller;
      this.found = found;
      this.securityKey = securityKey;
    }

    String label() {
      return found.passkey().optString("userName") + (securityKey ? " (security key)" : " (passkey)");
    }

    String sign() throws Refused, GeneralSecurityException {
      try {
        return assertion(asked, caller, found, securityKey);
      } catch (JSONException | IllegalArgumentException e) {
        throw new Refused("DATA_ERROR", "not a WebAuthn request: " + e.getMessage());
      }
    }
  }

  /**
   * The passkeys the request allows, the security key's first and then the device's, each newest first; empty when there
   * is none. Not for the main thread: the site is asked.
   */
  List<Offer> offers(String requestJson, Caller caller) throws Refused, GeneralSecurityException {
    Assertion asked;
    try {
      JSONObject request = new JSONObject(requestJson);
      JSONObject extensions = request.optJSONObject("extensions");
      asked = new Assertion(request.getString("rpId"), base64url(request.getString("challenge")),
          ids(request.optJSONArray("allowCredentials")), request.optString("userVerification"),
          extensions == null ? new JSONObject() : extensions);
    } catch (JSONException | IllegalArgumentException e) {
      throw new Refused("DATA_ERROR", "not a WebAuthn request: " + e.getMessage());
    }
    checkExtensions(asked);
    AssetLinks.Site site = vouched(asked.rpId(), caller);
    return offers(asked, caller, site);
  }

  private synchronized List<Offer> offers(Assertion asked, Caller caller, AssetLinks.Site site)
      throws Refused, GeneralSecurityException {
    List<Offer> offers = new ArrayList<>();
    // With no allowCredentials, a security key gives only what is discoverable.
    if (keyVerifies != null) {
      for (Found found : find(onKey, asked.rpId(), asked.allowed(), asked.allowed().isEmpty())) {
        offers.add(new Offer(asked, caller, found, true));
      }
    }
    for (Found found : find(synced, asked.rpId(), asked.allowed(), false)) {
      offers.add(new Offer(asked, caller, found, false));
    }
    // A site that cannot be asked allows only a passkey made while it named this app.
    if (site == AssetLinks.Site.UNREACHABLE) {
      String origin = origin();
      offers.removeIf(offer -> !offer.found.passkey().optString("verified").equals(origin));
    }
    if (site != AssetLinks.Site.LISTED && (site != AssetLinks.Site.UNREACHABLE || offers.isEmpty())) {
      throw Refused.unverified("DATA_ERROR", "RP ID cannot be validated.");
    }
    return offers;
  }

  /** prf's inputs, base64url as WebAuthn's JSON has bytes: refused before the user is asked. */
  private static void checkEval(JSONObject eval) throws Refused {
    if (eval == null) return;
    try {
      Base64.getUrlDecoder().decode(eval.getString("first"));
      if (eval.has("second")) Base64.getUrlDecoder().decode(eval.getString("second"));
    } catch (JSONException | IllegalArgumentException e) {
      throw new Refused("DATA_ERROR", "not prf inputs: " + e.getMessage());
    }
  }

  private static void checkExtensions(Assertion asked) throws Refused {
    JSONObject largeBlob = asked.extensions().optJSONObject("largeBlob");
    if (largeBlob != null) {
      if (largeBlob.has("support")) throw new Refused("NOT_SUPPORTED_ERROR", "largeBlob support is for registering");
      if (largeBlob.optBoolean("read") && largeBlob.has("write")) {
        throw new Refused("NOT_SUPPORTED_ERROR", "largeBlob reads or writes, not both");
      }
      if (largeBlob.has("write") && asked.allowed().size() != 1) {
        throw new Refused("NOT_SUPPORTED_ERROR", "largeBlob write needs one credential in allowCredentials");
      }
    }
    JSONObject prf = asked.extensions().optJSONObject("prf");
    JSONObject byCredential = prf == null ? null : prf.optJSONObject("evalByCredential");
    if (prf != null) checkEval(prf.optJSONObject("eval"));
    if (byCredential != null && byCredential.length() > 0) {
      if (asked.allowed().isEmpty()) {
        throw new Refused("NOT_SUPPORTED_ERROR", "prf evalByCredential needs allowCredentials");
      }
      for (java.util.Iterator<String> ids = byCredential.keys(); ids.hasNext(); ) {
        String id = ids.next();
        if (!asked.allowed().contains(id)) {
          throw new Refused("SYNTAX_ERROR", "prf evalByCredential names a credential not in allowCredentials");
        }
        checkEval(byCredential.optJSONObject(id));
      }
    }
  }

  private synchronized String assertion(Assertion asked, Caller caller, Found found, boolean securityKey)
      throws Refused, GeneralSecurityException, JSONException {
    if (securityKey && keyVerifies == null) {
      throw Refused.canceled("the security key was taken out (gms signin securitykey disconnect)");
    }
    JSONObject passkey = found.passkey();
    boolean verified = verified(securityKey, asked.verification());
    boolean resident = passkey.optBoolean("rk", true);
    String credentialId = passkey.optString("id");

    JSONObject outputs = new JSONObject();
    boolean changed = false;
    JSONObject largeBlob = asked.extensions().optJSONObject("largeBlob");
    if (largeBlob != null) {
      JSONObject output = new JSONObject();
      if (largeBlob.has("write")) {
        if (resident) {
          passkey.put("blob", base64url(largeBlob.getString("write")));
          changed = true;
        }
        output.put("written", resident);
      } else if (largeBlob.optBoolean("read") && passkey.has("blob")) {
        output.put("blob", passkey.getString("blob"));
      }
      outputs.put("largeBlob", output);
    }
    JSONObject prf = asked.extensions().optJSONObject("prf");
    if (prf != null) {
      JSONObject byCredential = prf.optJSONObject("evalByCredential");
      JSONObject eval = byCredential == null ? null : byCredential.optJSONObject(credentialId);
      if (eval == null) eval = prf.optJSONObject("eval");
      if (eval != null) outputs.put("prf", new JSONObject().put("results", prfResults(found.key(), eval)));
    }

    // A synced passkey's counter stays 0, which WebAuthn takes as none; a security key counts.
    int count = 0;
    if (securityKey) {
      count = passkey.optInt("count") + 1;
      passkey.put("count", count);
      changed = true;
    }
    // A passkey saved before these were set was registered without them.
    int flags = USER_PRESENT | (verified ? USER_VERIFIED : 0)
        | (passkey.optBoolean("backup") ? BACKUP_ELIGIBLE | BACKED_UP : 0);
    byte[] authData = authenticatorData(asked.rpId(), flags, count).toByteArray();
    byte[] clientData = clientData("webauthn.get", asked.challenge(), caller);
    Signature signature = Signature.getInstance("SHA256withECDSA", PROVIDER);
    signature.initSign(found.key());
    signature.update(authData);
    signature.update(caller.clientDataHash() != null ? caller.clientDataHash() : sha256(clientData));
    JSONObject response = new JSONObject()
        .put("clientDataJSON", encode(clientData))
        .put("authenticatorData", encode(authData))
        .put("signature", encode(signature.sign()));
    if (resident) response.put("userHandle", passkey.optString("userId"));
    if (changed) (securityKey ? onKey : synced).save();
    return credential(credentialId, securityKey, response, outputs);
  }

  /** Whether the authenticator verifies the user for this userVerification; the device's always does. */
  private boolean verified(boolean securityKey, String verification) throws Refused {
    if (!securityKey) return true;
    if (verification.equals("required") && !keyVerifies) {
      throw new Refused("NOT_ALLOWED_ERROR", "the security key cannot verify the user (connected with no-uv)");
    }
    return keyVerifies && !verification.equals("discouraged");
  }

  /** What the relying party's site says of this app, or of the browser's origin that it has nothing to say. */
  private AssetLinks.Site vouched(String rpId, Caller caller) throws Refused, GeneralSecurityException {
    String invalid = AssetLinks.invalid(rpId);
    if (invalid != null) throw Refused.unverified("DATA_ERROR", invalid);
    if (caller.origin() != null) {
      // A privileged browser's: the RP ID has to be the origin's host, or a parent domain of it anyone cannot register
      // under.
      URI origin;
      try {
        origin = URI.create(caller.origin());
      } catch (IllegalArgumentException e) {
        throw Refused.unverified("SECURITY_ERROR", "not an origin: " + caller.origin());
      }
      String host = origin.getHost() == null ? "" : origin.getHost().toLowerCase(Locale.ROOT);
      boolean secure = "https".equals(origin.getScheme()) || "http".equals(origin.getScheme()) && host.equals("localhost");
      String id = rpId.toLowerCase(Locale.ROOT);
      if (!secure || !host.equals(id) && (!host.endsWith("." + id) || AssetLinks.publicSuffix(id))) {
        throw Refused.unverified("SECURITY_ERROR", "the RP ID " + rpId + " is not of the origin " + caller.origin());
      }
      return AssetLinks.Site.LISTED;
    }
    if (AssetLinks.publicSuffix(rpId)) throw Refused.unverified("DATA_ERROR", "RP ID cannot be validated.");
    return AssetLinks.of(gms).check(rpId);
  }

  /**
   * WebAuthn's PRF: HMAC-SHA-256 with a secret of the credential (here made from its private key) over
   * SHA-256("WebAuthn PRF" 0 input), for eval's first and second.
   */
  private static JSONObject prfResults(PrivateKey key, JSONObject eval) throws GeneralSecurityException, JSONException {
    MessageDigest secret = MessageDigest.getInstance("SHA-256");
    secret.update("apksim prf".getBytes(StandardCharsets.US_ASCII));
    secret.update(key.getEncoded());
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.digest(), "HmacSHA256"));
    JSONObject results = new JSONObject();
    for (String name : new String[] {"first", "second"}) {
      if (name.equals("second") && !eval.has(name)) continue;
      MessageDigest salt = MessageDigest.getInstance("SHA-256");
      salt.update("WebAuthn PRF\0".getBytes(StandardCharsets.US_ASCII));
      salt.update(Base64.getUrlDecoder().decode(eval.getString(name)));
      results.put(name, encode(mac.doFinal(salt.digest())));
    }
    return results;
  }

  /** One line: each passkey's relying party, user and credential ID. */
  synchronized String list() {
    return list(synced, "no passkeys");
  }

  /** `gms signin securitykey list`. */
  synchronized String keyList() {
    return list(onKey, "no credentials on the security key");
  }

  private static String list(PrivateList list, String empty) {
    StringJoiner line = new StringJoiner(", ");
    line.setEmptyValue(empty);
    for (JSONObject k : list.entries()) {
      line.add((k.optString("rpId") + " " + k.optString("userName")).replaceAll("[\\r\\n]+", " ") + " "
          + k.optString("id") + (k.optBoolean("rk", true) ? "" : " (not discoverable)"));
    }
    return line.toString();
  }

  synchronized void clear() {
    synced.entries().clear();
    synced.save();
  }

  private record Found(JSONObject passkey, PrivateKey key) {}

  /**
   * The passkeys of the relying party with one of these IDs (empty: any), newest first; residentOnly leaves out those
   * that are not discoverable. A saved one whose ID or key is damaged counts as absent.
   */
  private List<Found> find(PrivateList list, String rpId, List<String> ids, boolean residentOnly)
      throws GeneralSecurityException {
    KeyFactory factory = KeyFactory.getInstance("EC", PROVIDER);
    List<JSONObject> entries = list.entries();
    List<Found> found = new ArrayList<>();
    for (int i = entries.size() - 1; i >= 0; i--) {
      JSONObject k = entries.get(i);
      String id = k.optString("id");
      if (!k.optString("rpId").equals(rpId) || !ids.isEmpty() && !ids.contains(id)
          || residentOnly && !k.optBoolean("rk", true)) {
        continue;
      }
      try {
        byte[] key = Base64.getUrlDecoder().decode(k.optString("key"));
        if (!id.isEmpty()) {
          found.add(new Found(k, factory.generatePrivate(new PKCS8EncodedKeySpec(key))));
          continue;
        }
      } catch (IllegalArgumentException | InvalidKeySpecException e) {
        // Logged below, without e.
      }
      gms.log("signin", (list == onKey ? "securitykey.json" : "passkeys.json") + ": a damaged passkey of " + rpId
          + " ignored");
    }
    return found;
  }

  /** The credential IDs of a descriptor list. */
  private static List<String> ids(JSONArray descriptors) throws JSONException {
    List<String> ids = new ArrayList<>();
    if (descriptors == null) return ids;
    for (int i = 0; i < descriptors.length(); i++) ids.add(base64url(descriptors.getJSONObject(i).getString("id")));
    return ids;
  }

  private static String credential(String id, boolean securityKey, JSONObject response, JSONObject extensions)
      throws JSONException {
    return new JSONObject().put("id", id).put("rawId", id).put("type", "public-key")
        .put("authenticatorAttachment", securityKey ? "cross-platform" : "platform").put("response", response)
        .put("clientExtensionResults", extensions).toString();
  }

  /** The caller's own clientDataJSON when it gave its hash: then only a placeholder goes back. */
  private byte[] clientData(String type, String challenge, Caller caller) throws GeneralSecurityException {
    if (caller.clientDataHash() != null) return "{}".getBytes(StandardCharsets.US_ASCII);
    try {
      return new JSONObject().put("type", type).put("challenge", challenge)
          .put("origin", caller.origin() != null ? caller.origin() : origin()).toString()
          .getBytes(StandardCharsets.UTF_8);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** An Android app's WebAuthn origin: its signing certificate's SHA-256. */
  private String origin() throws GeneralSecurityException {
    return "android:apk-key-hash:" + encode(sha256(AssetLinks.signing(gms).getApkContentsSigners()[0].toByteArray()));
  }


  /** rpIdHash, flags and the signature counter. */
  private static ByteArrayOutputStream authenticatorData(String rpId, int flags, int count)
      throws GeneralSecurityException {
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    data.writeBytes(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
    data.write(flags);
    data.writeBytes(ByteBuffer.allocate(4).putInt(count).array());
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
