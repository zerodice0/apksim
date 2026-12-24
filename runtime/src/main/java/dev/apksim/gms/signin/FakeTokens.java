package dev.apksim.gms.signin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collection;
import java.util.TreeSet;

/**
 * Server auth codes and access tokens in the shape of Google's, derived from what was asked, so that a run has the same
 * ones every time. No server accepts them: Google's token endpoint refuses the code, and its APIs the token.
 */
final class FakeTokens {
  /** How apksim's access tokens begin. */
  static final String ACCESS = "ya29.apksim-";

  private FakeTokens() {}

  /** For the account and the server's client ID. */
  static String serverAuthCode(Accounts.Account account, String clientId) {
    return "4/apksim-" + hash("code\n" + account.sub() + "\n" + clientId);
  }

  /** For the account and these scopes, in any order; another one once the app has cleared it. */
  static String accessToken(Accounts accounts, Accounts.Account account, Collection<String> scopes) {
    String asked = account.sub() + "\n" + String.join(" ", new TreeSet<>(scopes));
    for (int i = 0; ; i++) {
      String token = ACCESS + hash("access\n" + asked + "\n" + i);
      if (!accounts.isCleared(token)) return token;
    }
  }

  private static String hash(String of) {
    try {
      return Base64.getUrlEncoder().withoutPadding()
          .encodeToString(MessageDigest.getInstance("SHA-256").digest(of.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }
}
