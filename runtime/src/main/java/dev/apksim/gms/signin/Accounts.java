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

/**
 * The one simulated Google account of an Application's sign-ins, what the next one answers, and which accounts have
 * signed in to this app before (kept in the slot, as Google keeps the app's authorization).
 */
final class Accounts {
  /** name is never null: the email's local part when none was given. sub: the account's stable 21-digit ID. */
  record Account(String email, String name, String sub) {
    static Account of(String email, String name) {
      String shown = name == null || name.isBlank() ? email.substring(0, email.indexOf('@')) : name.trim();
      try {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(email.getBytes(StandardCharsets.UTF_8));
        String digits = new BigInteger(1, hash).mod(BigInteger.TEN.pow(20)).toString();
        return new Account(email, shown, "1" + "0".repeat(20 - digits.length()) + digits);
      } catch (NoSuchAlgorithmException e) {
        throw new AssertionError(e);
      }
    }

    String givenName() {
      int space = name.indexOf(' ');
      return space < 0 ? name : name.substring(0, space);
    }

    /** null for a one-word name. */
    String familyName() {
      int space = name.indexOf(' ');
      return space < 0 ? null : name.substring(space + 1).trim();
    }
  }

  enum Kind { OK, NO_ACCOUNT, CANCEL, ERROR }

  /** What a sign-in answers: account with OK only, code with ERROR only. */
  record Outcome(Kind kind, Account account, int code) {}

  private final Gms gms;
  private Account account;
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
      int comma = option.indexOf(',');
      account = comma < 0 ? Account.of(option, null) : Account.of(option.substring(0, comma), option.substring(comma + 1));
    }
  }

  static Accounts of(Gms gms) {
    return gms.state(Accounts.class, () -> new Accounts(gms));
  }

  synchronized void set(Account account) {
    this.account = account;
  }

  /** `gms signin next`: what one request answers; OK clears an earlier choice. */
  synchronized void next(Kind kind, int code) {
    next = kind == Kind.OK ? null : kind;
    nextCode = code;
  }

  /** The answer to one sign-in request, which uses up `gms signin next`. */
  synchronized Outcome take() {
    Kind kind = next;
    next = null;
    if (kind != null) return new Outcome(kind, null, nextCode);
    return account == null ? new Outcome(Kind.NO_ACCOUNT, null, 0) : new Outcome(Kind.OK, account, 0);
  }

  /** Records a request and what it got, for `gms signin`. */
  synchronized void answered(String request, String answer) {
    last = request + " -> " + answer;
    gms.log("signin", last);
  }

  synchronized String status() {
    String who = account == null ? "none" : account.email() + " (" + account.name() + ")";
    String then = next == null ? "ok" : next == Kind.ERROR ? "error " + nextCode : "cancel";
    return "google account " + who + ", next " + then + ", last: " + last + "; " + IdToken.WARNING;
  }

  synchronized boolean isAuthorized(Account account) {
    return authorized().containsKey(account.email());
  }

  synchronized void authorize(Account account) {
    if (authorized().put(account.email(), "1") != null) return;
    Path dir = gms.dir();
    if (dir == null) return;
    try {
      Path temp = dir.resolve("signin.properties.tmp");
      try (Writer out = Files.newBufferedWriter(temp)) {
        authorized.store(out, "accounts that have signed in to this app");
      }
      Files.move(temp, dir.resolve("signin.properties"), StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      gms.log("signin", "not saved: " + e);
    }
  }

  private Properties authorized() {
    if (authorized != null) return authorized;
    authorized = new Properties();
    Path dir = gms.dir();
    if (dir != null && Files.exists(dir.resolve("signin.properties"))) {
      try (Reader in = Files.newBufferedReader(dir.resolve("signin.properties"))) {
        authorized.load(in);
      } catch (IOException e) {
        gms.log("signin", "not read: " + e);
      }
    }
    return authorized;
  }
}
