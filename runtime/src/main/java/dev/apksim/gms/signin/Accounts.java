package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Google account of an Application's sign-ins (the simulated one, or with --google-account oauth the one the person
 * signs in with), what the next one answers, and which accounts have signed in to this app before (kept in the slot, as
 * Google keeps the app's authorization). The account `gms signin account` chooses is kept in the slot too;
 * --google-account's wins over it.
 */
final class Accounts implements RestartState.Holder {
  /**
   * name is never null: the email's local part when none was given. sub: the account's stable 21-digit ID. photo: the
   * profile picture's URL, or null. google: what Google's ID token of a real sign-in says beyond these; null for a
   * simulated account.
   */
  record Account(String email, String name, String sub, String photo, Google google) {
    static Account of(String email, String name) {
      return of(email, name, null);
    }

    static Account of(String email, String name, String photo) {
      String shown = name == null || name.isBlank() ? email.substring(0, email.indexOf('@')) : name.trim();
      try {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(email.getBytes(StandardCharsets.UTF_8));
        String digits = new BigInteger(1, hash).mod(BigInteger.TEN.pow(20)).toString();
        return new Account(email, shown, "1" + "0".repeat(20 - digits.length()) + digits, photo, null);
      } catch (NoSuchAlgorithmException e) {
        throw new AssertionError(e);
      }
    }

    /**
     * --google-account's EMAIL[,NAME][,PHOTO_URL]: the URL is what follows the first ",http://" or ",https://", so that a
     * name with a comma in it stays a name.
     */
    static Account parse(String spec) {
      String photo = null;
      Matcher url = PHOTO_IN_SPEC.matcher(spec);
      if (url.find()) {
        photo = spec.substring(url.start() + 1);
        spec = spec.substring(0, url.start());
      }
      int comma = spec.indexOf(',');
      return comma < 0 ? of(spec, null, photo) : of(spec.substring(0, comma), spec.substring(comma + 1), photo);
    }

    /**
     * The Google Workspace domain (an ID token's `hd`): a real account's token says it, which may not be its email's; a
     * simulated one's is the address's, but none for a consumer address.
     */
    String hostedDomain() {
      if (google != null) return google.hostedDomain();
      String domain = email.substring(email.indexOf('@') + 1);
      return domain.equalsIgnoreCase("gmail.com") || domain.equalsIgnoreCase("googlemail.com") ? null : domain;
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

  /**
   * What a real flow gives beyond the ID token: an access token and when it is no longer given out (the computer's
   * millis), the scopes Google says it has, and a server auth code. Each null or empty where it was not asked for.
   */
  record Grant(String accessToken, long until, Set<String> scopes, String serverAuthCode) {}

  /**
   * What a sign-in answers: account with OK only, code with ERROR only; preset when `gms signin next ok` chose it, which
   * answers without asking; why: what a real sign-in failed on; grant: a real flow's that asked for access.
   */
  record Outcome(Kind kind, Account account, int code, boolean preset, String why, Grant grant) {}

  /** Why the account is no credential in the hosted domain the app asked for (null: in any), or null. */
  static String domainRefusal(Account account, String hostedDomain) {
    if (hostedDomain == null || hostedDomain.isEmpty()) return null;
    String domain = account.hostedDomain();
    // "*" asks for any hosted (Google Workspace) domain, which a consumer address has not.
    boolean matches = domain != null && (hostedDomain.equals("*") || domain.equalsIgnoreCase(hostedDomain));
    return matches ? null : account.email() + " is not in the hosted domain " + hostedDomain;
  }

  /** What an account's email address is. */
  static final String EMAIL = "[^@,\\s]+@[^@,\\s]+";

  static final String PHOTO_URL = "https?://\\S+";
  private static final Pattern PHOTO_IN_SPEC = Pattern.compile(",(?=https?://)");

  /** Scopes that signing in grants: what an ID token carries. */
  private static final Set<String> BASIC_SCOPES = Set.of("openid", "email", "profile",
      "https://www.googleapis.com/auth/userinfo.email", "https://www.googleapis.com/auth/userinfo.profile");

  private static final String AUTHORIZED = "signin.properties";
  /** A real sign-in's addresses: in gms/private, which recordings leave out. */
  private static final String AUTHORIZED_REAL = "private/signin.properties";
  private static final String CHOSEN = "signin-account.properties";
  /** "scopes.EMAIL": the scopes granted to the app; "cleared.TOKEN": access tokens the app threw away. */
  private static final String GRANTS = "signin-grants.properties";
  private static final String GRANTS_REAL = "private/signin-grants.properties";
  /** What a real sign-in remembers for the requests that do not say (GoogleOAuth). */
  private static final String OAUTH = "private/oauth.properties";
  /** The web client the app last named. */
  static final String CLIENT = "client";
  /** The account that last signed in or allowed something. */
  static final String ACCOUNT = "account";
  /** revokeAccess since the last consent: Google's consent screen is to show again. */
  static final String REVOKED = "revoked";

  private final Gms gms;
  private Account account;
  /** Whether {@link #account} holds the choice: else the slot's is still to be read. */
  private boolean chosen;
  /** --google-account oauth: the loopback port the browser's sign-in comes back to; 0: simulated accounts. */
  private int oauthPort;
  /** `gms signin account` was given at this launch: it then holds over --google-account through a restart. */
  private boolean commanded;
  /** `gms signin next`: OK, CANCEL or ERROR for one request, else null. */
  private Kind next;
  private int nextCode;
  /** `gms signin next wait`: the next GoogleSignIn screen answers nothing. */
  private boolean waits;
  /** `gms signin consent`: what the next consent screen answers without showing; null: it is shown. */
  private Boolean consent;
  private String last = "none";
  /** The accounts that have signed in to the app: the simulated ones, and real sign-ins'. */
  private Properties authorized;
  private Properties authorizedReal;
  /** The grants, and a real sign-in's. */
  private Properties grants;
  private Properties grantsReal;
  private Properties oauth;

  private Accounts(Gms gms) {
    this.gms = gms;
    // Read at the first use, which is after a standby's hand-off.
    String option = System.getProperty("apksim.googleAccount");
    if (option != null) {
      chosen = true;
      if (option.equals("oauth") || option.startsWith("oauth:")) {
        oauthPort = option.length() == 5 ? GoogleOAuth.DEFAULT_PORT : Integer.parseInt(option.substring(6));
      } else {
        account = Account.parse(option);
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
    commanded = true;
    Properties saved = null;
    if (account != null) {
      saved = new Properties();
      saved.setProperty("email", account.email());
      saved.setProperty("name", account.name());
      if (account.photo() != null) saved.setProperty("photo", account.photo());
    }
    save(CHOSEN, saved, "the account of gms signin account");
  }

  synchronized Account account() {
    if (!chosen) {
      chosen = true;
      Properties saved = load(CHOSEN);
      String email = saved.getProperty("email");
      if (email != null && email.matches(EMAIL)) {
        account = Account.of(email, saved.getProperty("name"), saved.getProperty("photo"));
      }
      else if (email != null) gms.log("signin", CHOSEN + " ignored: not an email address");
    }
    return account;
  }

  /** `gms signin next`: what one request answers, in place of what the user would do. */
  synchronized void next(Kind kind, int code) {
    next = kind;
    nextCode = code;
    waits = false;
  }

  @Override
  public synchronized List<String> restartCommands() {
    List<String> commands = new ArrayList<>();
    if (commanded) {
      commands.add("gms signin account " + (account == null ? "none"
          : account.email() + " " + account.name() + (account.photo() == null ? "" : " " + account.photo())));
    }
    if (next != null) {
      commands.add("gms signin next " + (next == Kind.ERROR ? "error " + nextCode : next == Kind.OK ? "ok" : "cancel"));
    }
    if (waits) commands.add("gms signin next wait");
    if (consent != null) commands.add("gms signin consent " + (consent ? "allow" : "deny"));
    return commands;
  }

  synchronized void nextScreenWaits() {
    next = null;
    waits = true;
  }

  /** Whether the GoogleSignIn screen starting now is the one to wait; once. */
  synchronized boolean takeWait() {
    boolean taken = waits;
    waits = false;
    return taken;
  }

  /** The answer to one sign-in request, which uses up `gms signin next`. A Google account then comes from google(). */
  synchronized Outcome take() {
    Kind kind = next;
    next = null;
    if (kind == Kind.CANCEL || kind == Kind.ERROR) return new Outcome(kind, null, nextCode, false, null, null);
    Account account = account();
    return new Outcome(account == null ? Kind.NO_ACCOUNT : Kind.OK, account, 0, kind != null, null, null);
  }

  /** A scope signing in grants: no consent of its own. */
  static boolean basic(String scope) {
    return BASIC_SCOPES.contains(scope);
  }

  synchronized boolean oauth() {
    return oauthPort != 0;
  }

  /** A real sign-in's CLIENT, ACCOUNT or REVOKED, or null. */
  synchronized String remembered(String key) {
    if (oauth == null) oauth = load(OAUTH);
    return oauth.getProperty(key);
  }

  /** null forgets it. */
  synchronized void remember(String key, String value) {
    if (Objects.equals(remembered(key), value)) return;
    if (value == null) oauth.remove(key);
    else oauth.setProperty(key, value);
    save(OAUTH, oauth, "what a real sign-in remembers");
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

  /** Whether any account has signed in to the app in a real sign-in. */
  synchronized boolean anyAuthorized() {
    return !authorized(true).isEmpty();
  }

  /** `gms signin consent`; null shows the screen again. */
  synchronized void consent(Boolean allow) {
    consent = allow;
  }

  /** What `gms signin consent` chose for this consent, which uses it up; null: ask. */
  synchronized Boolean takeConsent() {
    Boolean chosen = consent;
    consent = null;
    return chosen;
  }

  /** The scopes of these the app has not been granted by the account: what a consent screen has to ask. */
  synchronized List<String> ungranted(Account account, Collection<String> scopes) {
    return ungranted(account.email(), account.google() != null, scopes);
  }

  /** As above for an address: real when it is a real sign-in's. */
  synchronized List<String> ungranted(String email, boolean real, Collection<String> scopes) {
    Set<String> granted = granted(email, real);
    boolean signedIn = isAuthorized(email, real);
    List<String> missing = new ArrayList<>();
    for (String scope : scopes) {
      // Google's consent knows email and profile by their userinfo URLs too.
      if (!(real ? GoogleOAuth.has(granted, scope) : granted.contains(scope))
          && !(signedIn && BASIC_SCOPES.contains(scope))) {
        missing.add(scope);
      }
    }
    return missing;
  }

  /** Every scope granted to the app. */
  synchronized Set<String> granted(Account account) {
    return granted(account.email(), account.google() != null);
  }

  synchronized Set<String> granted(String email, boolean real) {
    Set<String> scopes = new LinkedHashSet<>();
    for (String scope : grants(real).getProperty("scopes." + key(email), "").split(" ")) {
      if (!scope.isEmpty()) scopes.add(scope);
    }
    return scopes;
  }

  /** A grant of scopes: the account has also signed in to the app by it. */
  synchronized void grant(Account account, Collection<String> scopes) {
    authorize(account);
    Set<String> all = granted(account);
    if (!all.addAll(scopes)) return;
    boolean real = account.google() != null;
    grants(real).setProperty("scopes." + key(account.email()), String.join(" ", all));
    save(real ? GRANTS_REAL : GRANTS, grants(real), "scopes granted to this app");
  }

  synchronized boolean isCleared(String token) {
    return grants(false).containsKey("cleared." + token);
  }

  /**
   * clearToken: the next token for the same account and scopes is another one. Only apksim's own tokens are kept: any
   * other the app passes may be a real one, and the file is in recordings.
   */
  synchronized void clearToken(String token) {
    if (oauthPort != 0) GoogleOAuth.of(gms).forget(token);
    if (token.startsWith(FakeTokens.ACCESS) && grants(false).put("cleared." + token, "1") == null) {
      save(GRANTS, grants, "scopes granted to this app");
    }
  }

  /** Records a request and what it got, for `gms signin`. */
  synchronized void answered(String request, String answer) {
    last = request + " -> " + answer;
    gms.log("signin", last);
  }

  synchronized String status() {
    Account account = account();
    String who = oauthPort != 0 ? "oauth (browser sign-in, " + GoogleOAuth.redirectUri(oauthPort) + ")"
        : account == null ? "none" : account.email() + " (" + account.name() + ")"
            + (account.photo() == null ? "" : " photo " + account.photo());
    String then = next == null ? "ok" : next == Kind.OK ? "ok without asking"
        : next == Kind.ERROR ? "error " + nextCode : "cancel";
    if (consent != null) then += ", next consent " + (consent ? "allow" : "deny");
    if (waits) then += ", next GoogleSignIn screen waits";
    String tokens = oauthPort == 0 ? IdToken.WARNING
        : GoogleOAuth.testServer() == null ? "tokens and server auth codes are Google's" : "test keys, not Google's";
    return "google account " + who + ", next " + then + ", last: " + last + "; " + tokens;
  }

  synchronized boolean isAuthorized(Account account) {
    return isAuthorized(account.email(), account.google() != null);
  }

  synchronized boolean isAuthorized(String email, boolean real) {
    return authorized(real).containsKey(key(email));
  }

  synchronized void authorize(Account account) {
    boolean real = account.google() != null;
    if (real) remember(ACCOUNT, account.email());  // whom a request that names nobody is for
    Properties accounts = authorized(real);
    if (accounts.put(key(account.email()), "1") != null) return;
    save(real ? AUTHORIZED_REAL : AUTHORIZED, accounts, "accounts that have signed in to this app");
  }

  /** revokeAccess: no account has signed in to this app any more. False when none had. */
  synchronized boolean revoke() {
    // The grants go; the tokens the app threw away stay thrown away.
    Properties cleared = new Properties();
    for (String key : grants(false).stringPropertyNames()) if (key.startsWith("cleared.")) cleared.setProperty(key, "1");
    grants = cleared;
    grantsReal = new Properties();
    save(GRANTS, cleared.isEmpty() ? null : cleared, "scopes granted to this app");
    save(GRANTS_REAL, null, null);
    if (oauthPort != 0) {
      // Google's grant stays; its consent screen is shown again, as after a device's revoke. A request that is out now
      // gives nothing.
      GoogleOAuth.of(gms).forgetAll();
      remember(ACCOUNT, null);
      remember(REVOKED, "1");
    }
    if (authorized(false).isEmpty() && authorized(true).isEmpty()) return false;
    authorized = new Properties();
    authorizedReal = new Properties();
    save(AUTHORIZED, null, null);
    save(AUTHORIZED_REAL, null, null);
    return true;
  }

  private Properties authorized(boolean real) {
    if (!real) {
      if (authorized == null) authorized = byAddress(load(AUTHORIZED), "");
      return authorized;
    }
    if (authorizedReal == null) authorizedReal = byAddress(load(AUTHORIZED_REAL), "");
    return authorizedReal;
  }

  private Properties grants(boolean real) {
    if (!real) {
      if (grants == null) grants = byAddress(load(GRANTS), "scopes.");
      return grants;
    }
    if (grantsReal == null) grantsReal = byAddress(load(GRANTS_REAL), "scopes.");
    return grantsReal;
  }

  /** An address as the slot's files key it: however an app spells it, it is one account. */
  private static String key(String email) {
    return email.toLowerCase(Locale.ROOT);
  }

  /** A file with its keys of prefix and an address (in an earlier one as spelled) under {@link #key}. */
  private static Properties byAddress(Properties saved, String prefix) {
    Properties keyed = new Properties();
    for (String name : saved.stringPropertyNames()) {
      String as = name.startsWith(prefix) ? prefix + key(name.substring(prefix.length())) : name;
      String other = keyed.getProperty(as);
      keyed.setProperty(as, other == null || other.equals(saved.getProperty(name)) ? saved.getProperty(name)
          : other + " " + saved.getProperty(name));
    }
    return keyed;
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
      Path file = dir.resolve(name);
      if (!file.getParent().equals(dir)) {  // gms/private, its user's alone, as PrivateList makes it
        var own = PosixFilePermissions.fromString("rwx------");
        Files.createDirectories(file.getParent(), PosixFilePermissions.asFileAttribute(own));
        Files.setPosixFilePermissions(file.getParent(), own);
      }
      Path temp = dir.resolve(name + ".tmp");
      try (Writer out = Files.newBufferedWriter(temp)) {
        properties.store(out, comment);
      }
      if (!file.getParent().equals(dir)) Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      gms.log("signin", "not saved: " + e);
    }
  }
}
