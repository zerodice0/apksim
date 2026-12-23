package dev.apksim.gms.signin;

import dev.apksim.SimClock;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * An ID token in shape only: a JWT of the account's claims whose signature is fixed bytes, not Google's. Whatever
 * verifies the signature (Google's tokeninfo, Firebase Auth, an app server's Google library) rejects it; a server that
 * only decodes it, or Firebase Auth's emulator, may accept it.
 */
final class IdToken {
  static final String WARNING = "ID tokens are fake: anything that verifies the signature rejects them; a server that "
      + "only decodes them, or Firebase Auth's emulator, may accept them";
  /** Said of each sign-in that gave one out. */
  static final String MARK = " (fake ID token)";
  /** Seconds a token lasts, as Google's do. */
  static final long LIFETIME = 3600;

  private IdToken() {}

  /** Now on the app's clock, in seconds. */
  static long now() {
    return SimClock.currentTimeMillis() / 1000;
  }

  /** {@code audience}: the server client ID asked for. {@code nonce}: null when the request had none. */
  static String make(Accounts.Account account, String audience, String nonce, long issuedAt) {
    try {
      JSONObject header = new JSONObject().put("alg", "RS256").put("kid", "apksim").put("typ", "JWT");
      JSONObject claims = new JSONObject().put("iss", "https://accounts.google.com").put("azp", audience)
          .put("aud", audience).put("sub", account.sub()).put("email", account.email()).put("email_verified", true)
          .put("name", account.name()).put("given_name", account.givenName()).putOpt("family_name", account.familyName())
          .putOpt("nonce", nonce).put("iat", issuedAt).put("exp", issuedAt + LIFETIME);
      byte[] signature = new byte[256];  // an RS256 signature's length
      Arrays.fill(signature, (byte) 0x5a);
      Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
      return base64.encodeToString(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
          + base64.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8)) + "."
          + base64.encodeToString(signature);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
