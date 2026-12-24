package dev.apksim.gms.signin;

import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A sign-in's ID token. A real sign-in's (--google-account oauth) is the one Google issued. A simulated account's is as
 * Google's, but signed with this computer's test key ({@link TestKeys}), not Google's: whatever checks it against
 * Google's keys (Google's tokeninfo, Firebase Auth, an app server's Google library) rejects it; a test server given the
 * test key's JWKS accepts it, as does one that only decodes it. The issuer is Google's, so that such a server changes
 * nothing but where it takes the keys from.
 */
final class IdToken {
  static final String WARNING = "ID tokens are fake: signed with apksim's test key, not Google's, so Google and Firebase "
      + "reject them; a server that trusts `gms signin jwks` accepts them";
  /** Said of each sign-in that gave one out. */
  static String mark(Accounts.Account account) {
    if (account.google() == null) return " (fake ID token)";
    return GoogleOAuth.testServer() == null ? " (Google's ID token)" : " (a test server's ID token, not Google's)";
  }
  /** Seconds a token lasts, as Google's do. */
  static final long LIFETIME = 3600;

  private IdToken() {}

  /** Now on the app's clock, in seconds. */
  static long now() {
    return SimClock.currentTimeMillis() / 1000;
  }

  static TestKeys keys(Gms gms) {
    return gms.state(TestKeys.class,
        () -> new TestKeys(System.getProperty("apksim.gmsKey"), line -> gms.log("signin", line)));
  }

  /**
   * {@code audience}: the server client ID asked for. {@code nonce}: null when the request had none. A real account's
   * token was issued for these when it signed in (Accounts.google), so it is given as it is.
   */
  static String make(Accounts.Account account, String audience, String nonce, long issuedAt) {
    if (account.google() != null) return account.google().idToken();
    TestKeys keys = keys(Gms.current());
    try {
      JSONObject header = new JSONObject().put("alg", "RS256").put("kid", keys.kid()).put("typ", "JWT");
      JSONObject claims = new JSONObject().put("iss", "https://accounts.google.com").put("azp", audience)
          .put("aud", audience).put("sub", account.sub()).put("email", account.email()).put("email_verified", true)
          .put("name", account.name()).put("given_name", account.givenName()).putOpt("family_name", account.familyName())
          .putOpt("hd", account.hostedDomain()).putOpt("picture", account.photo())
          .putOpt("nonce", nonce).put("iat", issuedAt).put("exp", issuedAt + LIFETIME);
      Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
      String signed = base64.encodeToString(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
          + base64.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
      return signed + "." + base64.encodeToString(keys.sign(signed.getBytes(StandardCharsets.US_ASCII)));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
