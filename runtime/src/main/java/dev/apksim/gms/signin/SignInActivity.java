package dev.apksim.gms.signin;

import android.accounts.Account;
import android.app.Activity;
import android.content.Intent;
import android.os.Parcel;
import android.os.Parcelable;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import dev.apksim.gms.SafeParcel;
import java.util.ArrayList;
import java.util.List;

/**
 * The screen of the old GoogleSignIn API (action GOOGLE_SIGN_IN, started by the library's SignInHubActivity), answered
 * without a chooser, or with --google-account oauth by a sign-in in the browser, which needs a web client ID:
 * requestIdToken's or requestServerAuthCode's, or else the app's (GoogleOAuth.clientId). requestServerAuthCode and the
 * scopes beyond the basic ones are Google's there too. With a hosted domain and no simulated account in it the screen to add one comes up, as on a
 * device. The hub reads a SignInAccount Parcelable, one of the app's own classes: it is made from
 * SafeParcel bytes by the class's CREATOR, whose class name and field R8 keeps (SignInAccount implements
 * ReflectedParcelable, and play-services-basement's consumer rules keep those names and every CREATOR). A failure is
 * an int extra, errorCode, from which the hub makes the Status itself.
 */
public final class SignInActivity implements GmsActivity {
  private static final String ACCOUNT_CLASS = "com.google.android.gms.auth.api.signin.SignInAccount";
  /** GoogleSignInStatusCodes. */
  private static final int SIGN_IN_CANCELLED = 12501;
  /** CommonStatusCodes. */
  private static final int INVALID_ACCOUNT = 5;
  private static final int INTERNAL_ERROR = 8;

  /** What the app asked for: GoogleSignInOptions' fields. */
  private static final class Options {
    final List<String> scopes = new ArrayList<>();
    boolean idToken;
    boolean serverAuthCode;
    boolean forceCode;
    String serverClientId;
    /** setAccountName's and setHostedDomain's: an account that is not these does not sign in. */
    Account account;
    String hostedDomain;
  }

  @Override
  public void start(GmsActivityRequest request) {
    Accounts accounts = Accounts.of(request.gms());
    if (accounts.takeWait()) {
      // As a device's screen that nobody touches: no result, so a test can hand the app one of its own.
      accounts.answered("google-sign-in", "the screen waits (gms signin next wait)");
      return;
    }
    Accounts.Outcome outcome = accounts.take();
    String asked = "google-sign-in";
    // The config and the account are the app's own classes: a library version this does not read fails the sign-in,
    // not the app.
    try {
      ClassLoader loader = request.gms().app().getClassLoader();
      Intent intent = request.intent();
      intent.setExtrasClassLoader(loader);
      Options options = options(intent.getParcelableExtra("config"));
      asked += " serverClientId=" + options.serverClientId + " idToken=" + options.idToken
          + (options.serverAuthCode ? " serverAuthCode=true" : "")
          + (options.account == null ? "" : " account=" + options.account.name)
          + (options.hostedDomain == null ? "" : " hostedDomain=" + options.hostedDomain);
      if (outcome.kind() == Accounts.Kind.CANCEL || outcome.kind() == Accounts.Kind.ERROR) {
        finish(request, accounts, asked, loader, outcome, options);
      } else {
        GoogleOAuth.Ask ask = ask(request.gms(), accounts, options);
        if (ask == null) {
          accounts.answered(asked, "no account (--google-account oauth needs a web client ID: requestIdToken's)");
          fail(request, SIGN_IN_CANCELLED);
          return;
        }
        String said = asked;
        accounts.google(outcome, ask, signedIn -> finish(request, accounts, said, loader, signedIn, options));
      }
    } catch (RuntimeException | LinkageError e) {
      accounts.answered(asked, "failed: " + e);
      fail(request, INTERNAL_ERROR);
    }
  }

  /** What the browser is to ask; null with --google-account oauth and no web client to ask as. */
  private static GoogleOAuth.Ask ask(Gms gms, Accounts accounts, Options options) {
    String account = options.account == null ? null : options.account.name;
    if (!accounts.oauth()) {
      return new GoogleOAuth.Ask(options.serverClientId, null, options.hostedDomain, account);
    }
    String clientId = GoogleOAuth.of(gms).clientId(options.serverClientId);
    if (clientId == null) return null;
    boolean access = options.serverAuthCode || !options.scopes.stream().allMatch(Accounts::basic);
    boolean consent = options.forceCode || access && accounts.remembered(Accounts.REVOKED) != null;
    return new GoogleOAuth.Ask(clientId, null, options.hostedDomain, account, access ? options.scopes : List.of(),
        access, options.serverAuthCode, consent ? "consent select_account" : "select_account", true);
  }

  private static void finish(GmsActivityRequest request, Accounts accounts, String asked, ClassLoader loader,
      Accounts.Outcome outcome, Options options) {
    try {
      switch (outcome.kind()) {
        case OK, NO_ACCOUNT ->
            answer(request, accounts, asked, loader, outcome.account(), outcome.grant(), options);
        case CANCEL -> {
          accounts.answered(asked, "canceled" + (outcome.why() == null ? "" : " (" + outcome.why() + ")"));
          fail(request, SIGN_IN_CANCELLED);
        }
        case ERROR -> {
          accounts.answered(asked, "error " + outcome.code() + (outcome.why() == null ? "" : ": " + outcome.why()));
          fail(request, outcome.code());
        }
      }
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      accounts.answered(asked, "failed: " + e);
      fail(request, INTERNAL_ERROR);
    }
  }

  /** account: the simulated one or the browser's, or null for none; grant: the browser's, when access was asked for. */
  private static void answer(GmsActivityRequest request, Accounts accounts, String asked, ClassLoader loader,
      Accounts.Account account, Accounts.Grant grant, Options options) throws ReflectiveOperationException {
    // An account the app names that the device has not: a device answers this with no screen.
    if (options.account != null && (account == null || !options.account.name.equalsIgnoreCase(account.email()))) {
      accounts.answered(asked, "invalid account (no account " + options.account.name + ")");
      fail(request, INVALID_ACCOUNT);
      return;
    }
    String refusal = account == null ? "no account" : Accounts.domainRefusal(account, options.hostedDomain);
    if (refusal == null) {
      signIn(request, accounts, asked, loader, account, grant, options);
    } else if (accounts.oauth() || options.hostedDomain == null || options.hostedDomain.isEmpty()) {
      // Adding an account there would be a simulated one, which ends the sign-in in the browser.
      accounts.answered(asked, "no account (" + refusal + ")");
      fail(request, SIGN_IN_CANCELLED);
    } else {
      accounts.answered(asked, "account screen (" + refusal + ")");
      Screens.show(request.gms(), (page, screen, column) ->
          Screens.choose(page, screen, column, accounts, options.hostedDomain, added -> {
            page.close();
            try {
              signIn(request, accounts, asked, loader, added, null, options);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
              accounts.answered(asked, "failed: " + e);
              fail(request, INTERNAL_ERROR);
            }
          }), () -> {
            accounts.answered(asked, "canceled");
            fail(request, SIGN_IN_CANCELLED);
          });
    }
  }

  private static void signIn(GmsActivityRequest request, Accounts accounts, String asked, ClassLoader loader,
      Accounts.Account account, Accounts.Grant grant, Options options) throws ReflectiveOperationException {
    // Of a real account's scopes, those Google's screen was left ticked for.
    List<String> scopes = grant == null ? options.scopes : options.scopes.stream()
        .filter(s -> Accounts.basic(s) || GoogleOAuth.has(grant.scopes(), s)).toList();
    Intent result = new Intent().putExtra("signInAccount", account(loader, account, grant, scopes, options));
    accounts.grant(account, scopes);
    accounts.answered(asked, "ok " + account.email() + (options.idToken ? IdToken.mark(account) : ""));
    request.finish(Activity.RESULT_OK, result);
  }

  private static void fail(GmsActivityRequest request, int code) {
    request.finish(Activity.RESULT_CANCELED, new Intent().putExtra("errorCode", code));
  }

  /** config is a SignInConfiguration (5: GoogleSignInOptions), read through its own writeToParcel. */
  private static Options options(Parcelable config) {
    Options options = new Options();
    if (config == null) return options;
    Parcel p = Parcel.obtain();
    try {
      config.writeToParcel(p, 0);
      p.setDataPosition(0);
      int end = SafeParcel.beginRead(p);
      while (p.dataPosition() < end) {
        int h = SafeParcel.header(p);
        if (SafeParcel.id(h) == 5) SafeParcel.readObject(p, h, q -> readOptions(q, options));
        else SafeParcel.skip(p, h);
      }
      return options;
    } finally {
      p.recycle();
    }
  }

  /**
   * GoogleSignInOptions: 2 scopes, 3 account, 4 idTokenRequested, 5 serverAuthCode, 6 forceCodeForRefreshToken,
   * 7 serverClientId, 8 hostedDomain.
   */
  private static Options readOptions(Parcel p, Options options) {
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 2 -> options.scopes.addAll(Parcels.readScopes(p, h));
        case 3 -> options.account = SafeParcel.readParcelable(p, h, Account.CREATOR);
        case 4 -> options.idToken = SafeParcel.readBoolean(p, h);
        case 5 -> options.serverAuthCode = SafeParcel.readBoolean(p, h);
        case 6 -> options.forceCode = SafeParcel.readBoolean(p, h);
        case 7 -> options.serverClientId = SafeParcel.readString(p, h);
        case 8 -> options.hostedDomain = SafeParcel.readString(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return options;
  }

  private static Parcelable account(ClassLoader loader, Accounts.Account account, Accounts.Grant grant,
      List<String> scopes, Options options) throws ReflectiveOperationException {
    Parcelable.Creator<?> creator =
        (Parcelable.Creator<?>) loader.loadClass(ACCOUNT_CLASS).getField("CREATOR").get(null);
    Parcel p = Parcel.obtain();
    try {
      // SignInAccount: 4 email, 7 GoogleSignInAccount, 8 user ID. Its constructor requires 4 and 8.
      int start = SafeParcel.beginWrite(p);
      SafeParcel.writeString(p, 4, account.email());
      long issuedAt = IdToken.now();
      String idToken = options.idToken ? IdToken.make(account, options.serverClientId, null, issuedAt) : null;
      String code = !options.serverAuthCode ? null
          : account.google() == null ? FakeTokens.serverAuthCode(account, options.serverClientId)
          : grant == null ? null : grant.serverAuthCode();
      SafeParcel.writeObject(p, 7, account,
          (q, a) -> Parcels.writeGoogleAccount(q, a, scopes, idToken, code, issuedAt));
      SafeParcel.writeString(p, 8, account.sub());
      SafeParcel.endWrite(p, start);
      p.setDataPosition(0);
      return (Parcelable) creator.createFromParcel(p);
    } finally {
      p.recycle();
    }
  }
}
