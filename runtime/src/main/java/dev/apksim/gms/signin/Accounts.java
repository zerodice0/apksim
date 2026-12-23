package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Properties;
import java.util.function.Consumer;

/**
 * The Google account of an Application's sign-ins (the simulated one, or with --google-account oauth the one the person
 * signs in with), what the next one answers, and which accounts have signed in to this app before (kept in the slot, as
 * Google keeps the app's authorization). The account `gms signin account` chooses is kept in the slot too;
 * --google-account's wins over it.
 */
final class Accounts {
  /**
   * name is never null: the email's local part when none was given. sub: the account's stable ID, 21 digits. google: what
   * Google's ID token of a real sign-in says beyond these; null for a simulated account.
   */
  record Account(String email, String name, String sub, Google google) {
    static Account of(String email, String name) {
      String shown = name == null || name.isBlank() ? email.substring(0, email.indexOf('@')) : name.trim();
      try {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(email.getBytes(StandardCharsets.UTF_8));
        String digits = new BigInteger(1, hash).mod(BigInteger.TEN.pow(20)).toString();
        return new Account(email, shown, "1" + "0".repeat(20 - digits.length()) + digits, null);
      } catch (NoSuchAlgorithmException e) {
        throw new AssertionError(e);
      }
    }

    /** A real account's is null where its token has none. */
    String givenName() {
      if (google != null) return google.givenName();
      int space = name.indexOf(' ');
      return space < 0 ? name : name.substring(0, space);
    }

    /** null for a one-word name. */
    String familyName() {
      if (google != null) return google.familyName();
      int space = name.indexOf(' ');
      return space < 0 ? null : name.substring(space + 1).trim();
    }
  }

  /** A real sign-in's ID token, Google's, and its claims. All but the token: null when it has none. */
  record Google(String idToken, String givenName, String familyName, String hostedDomain) {}

  enum Kind { OK, NO_ACCOUNT, CANCEL, ERROR }

  /** What a sign-in answers: account with OK only, code with ERROR only; why: what a real sign-in failed on. */
  record Outcome(Kind kind, Account account, int code, String why) {}

  /** Why the account is no credential in the hosted domain the app asked for (null: in any), or null. */
  static String domainRefusal(Account account, String hostedDomain) {
    if (hostedDomain == null || hostedDomain.isEmpty()) return null;
    String domain = account.email().substring(account.email().indexOf('@') + 1);
    // A real account's token says its hosted domain (hd), which may not be its email's.
    if (account.google() != null) domain = account.google().hostedDomain();
    // "*" asks for any hosted (Google Workspace) domain, which a consumer address has not.
    boolean matches = hostedDomain.equals("*")
        ? domain != null && !domain.equalsIgnoreCase("gmail.com") && !domain.equalsIgnoreCase("googlemail.com")
        : hostedDomain.equalsIgnoreCase(domain);
    return matches ? null : account.email() + " is not in the hosted domain " + hostedDomain;
  }

  /** What an account's email address is. */
  static final String EMAIL = "[^@,\\s]+@[^@,\\s]+";

  private static final String AUTHORIZED = "signin.properties";
  private static final String CHOSEN = "signin-account.properties";

  private final Gms gms;
  private Account account;
  /** Whether {@link #account} holds the choice: else the slot's is still to be read. */
  private boolean chosen;
  /** --google-account oauth: the loopback port the browser's sign-in comes back to; 0: simulated accounts. */
  private int oauthPort;
  /** `gms signin next`: CANCEL or ERROR for one request, else null. */
  private Kind next;
  private int nextCode;
  private String last = "none";
  private Properties authorized;

  private Accounts(Gms gms) {
    this.gms = gms;
    // Read at the first use, which is after a standby's hand-off.
    String option = System.getProperty("apksim.googleAccount");
    if (option != null) {
      chosen = true;
      if (option.equals("oauth") || option.startsWith("oauth:")) {
        oauthPort = option.length() == 5 ? GoogleOAuth.DEFAULT_PORT : Integer.parseInt(option.substring(6));
      } else {
        int comma = option.indexOf(',');
        account = comma < 0 ? Account.of(option, null)
            : Account.of(option.substring(0, comma), option.substring(comma + 1));
      }
    }
  }

  static Accounts of(Gms gms) {
    return gms.state(Accounts.class, () -> new Accounts(gms));
  }

  /** `gms signin account`: kept for the slot's later launches; null: no account. */
  synchronized void set(Account account) {
    this.account = account;
    chosen = true;
    oauthPort = 0;
    Properties saved = null;
    if (account != null) {
      saved = new Properties();
      saved.setProperty("email", account.email());
      saved.setProperty("name", account.name());
    }
    save(CHOSEN, saved, "the account of gms signin account");
  }

  private Account account() {
    if (!chosen) {
      chosen = true;
      Properties saved = load(CHOSEN);
      String email = saved.getProperty("email");
      if (email != null && email.matches(EMAIL)) account = Account.of(email, saved.getProperty("name"));
      else if (email != null) gms.log("signin", CHOSEN + " ignored: not an email address");
    }
    return account;
  }

  /** `gms signin next`: what one request answers; OK clears an earlier choice. */
  synchronized void next(Kind kind, int code) {
    next = kind == Kind.OK ? null : kind;
    nextCode = code;
  }

  /** The answer to one sign-in request, which uses up `gms signin next`. A Google account then comes from google(). */
  synchronized Outcome take() {
    Kind kind = next;
    next = null;
    if (kind != null) return new Outcome(kind, null, nextCode, null);
    Account account = account();
    return account == null ? new Outcome(Kind.NO_ACCOUNT, null, 0, null) : new Outcome(Kind.OK, account, 0, null);
  }

  synchronized boolean oauth() {
    return oauthPort != 0;
  }

  /**
   * Where every request for a Google account and its ID token (IdToken.make) goes, once take() said OK or NO_ACCOUNT:
   * a simulated sign-in answers {@code taken} at once; with --google-account oauth the person signs in in the browser,
   * and the answer comes later, on the main thread.
   */
  void google(Outcome taken, GoogleOAuth.Ask ask, Consumer<Outcome> then) {
    int port;
    synchronized (this) {
      port = oauthPort;
    }
    if (port == 0) then.accept(taken);
    else GoogleOAuth.of(gms).signIn(port, ask, then);
  }

  synchronized boolean anyAuthorized() {
    return !authorized().isEmpty();
  }

  /** Records a request and what it got, for `gms signin`. */
  synchronized void answered(String request, String answer) {
    last = request + " -> " + answer;
    gms.log("signin", last);
  }

  synchronized String status() {
    Account account = account();
    String who = oauthPort != 0 ? "oauth (browser sign-in, " + GoogleOAuth.redirectUri(oauthPort) + ")"
        : account == null ? "none" : account.email() + " (" + account.name() + ")";
    String then = next == null ? "ok" : next == Kind.ERROR ? "error " + nextCode : "cancel";
    return "google account " + who + ", next " + then + ", last: " + last + "; "
        + (oauthPort != 0 ? "ID tokens are Google's" : IdToken.WARNING);
  }

  synchronized boolean isAuthorized(Account account) {
    return authorized().containsKey(account.email());
  }

  synchronized void authorize(Account account) {
    if (authorized().put(account.email(), "1") != null) return;
    save(AUTHORIZED, authorized, "accounts that have signed in to this app");
  }

  /** revokeAccess: no account has signed in to this app any more. False when none had. */
  synchronized boolean revoke() {
    if (authorized().isEmpty()) return false;
    authorized = new Properties();
    save(AUTHORIZED, null, null);
    return true;
  }

  private Properties authorized() {
    if (authorized == null) authorized = load(AUTHORIZED);
    return authorized;
  }

  /** The slot's file, empty when there is none (or no slot: a test run keeps all in memory). */
  private Properties load(String name) {
    Properties saved = new Properties();
    Path dir = gms.dir();
    if (dir != null && Files.exists(dir.resolve(name))) {
      try (Reader in = Files.newBufferedReader(dir.resolve(name))) {
        saved.load(in);
      } catch (IOException e) {
        gms.log("signin", "not read: " + e);
      } catch (IllegalArgumentException e) {  // a broken unicode escape
        gms.log("signin", name + " not read: damaged");
        return new Properties();
      }
    }
    return saved;
  }

  /** Replaces the slot's file; null removes it. */
  private void save(String name, Properties properties, String comment) {
    Path dir = gms.dir();
    if (dir == null) return;
    try {
      if (properties == null) {
        Files.deleteIfExists(dir.resolve(name));
        return;
      }
      Path temp = dir.resolve(name + ".tmp");
      try (Writer out = Files.newBufferedWriter(temp)) {
        properties.store(out, comment);
      }
      Files.move(temp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      gms.log("signin", "not saved: " + e);
    }
  }
}
