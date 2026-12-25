package dev.apksim.gms.signin;

import android.accounts.Account;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.net.Net;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * GoogleAuthUtil's service (com.google.android.gms.auth.GetToken, IAuthManagerService, which the library binds by name):
 * getToken for "oauth2:SCOPES" gives AuthorizationClient's access token once granted, and before that the NeedPermission
 * error whose recovery Intent opens the consent screen; "audience:server:client_id:ID" gives an ID token, and
 * getAccountId the account's ID. clearToken throws a token away. With --google-account oauth they are Google's: what the
 * account allowed this app before is fetched silently while the caller waits, as a device's fetch does, and everything
 * else is a NeedPermission whose Intent opens the browser.
 */
public final class TokenService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.auth.IAuthManagerService";
  private static final int CLEAR_TOKEN = 2;
  private static final int GET_TOKEN = 5;
  private static final String OAUTH2 = "oauth2:";
  private static final String AUDIENCE = "audience:server:client_id:";
  private static final String ACCOUNT_ID = "^^_account_id_^^";

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        Accounts accounts = Accounts.of(gms);
        Bundle result;
        if (code == GET_TOKEN) {
          Account account = data.readInt() != 0 ? Account.CREATOR.createFromParcel(data) : null;
          result = token(gms, accounts, account, data.readString());
        } else if (code == CLEAR_TOKEN) {
          String token = data.readString();
          if (token != null) accounts.clearToken(token);
          accounts.answered("GoogleAuthUtil clearToken", "ok");
          result = new Bundle();
          result.putBoolean("booleanResult", true);
        } else {
          return false;
        }
        reply.writeNoException();
        reply.writeInt(1);
        result.writeToParcel(reply, 0);
        return true;
      }
    };
  }

  /** The Bundle GoogleAuthUtil reads: "tokenDetails", or "Error" and for a consent "userRecoveryIntent". */
  private static Bundle token(Gms gms, Accounts accounts, Account named, String scope) {
    String asked = "GoogleAuthUtil scope=" + scope;
    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.ERROR) {
      // CommonStatusCodes.NETWORK_ERROR is the one the library has a name and an exception of its own for.
      return error(accounts, asked, outcome.code() == 7 ? "NetworkError" : "Unknown");
    }
    if (accounts.oauth()) return real(gms, accounts, named, scope, outcome);
    Accounts.Account account = accounts.account();
    if (account == null || named == null || !named.name.equalsIgnoreCase(account.email())) {
      return error(accounts, asked, "BadUsername");
    }
    if (ACCOUNT_ID.equals(scope)) return token(gms, accounts, asked, account, account.sub(), List.of());
    if (scope != null && scope.startsWith(AUDIENCE)) {
      String idToken = IdToken.make(account, scope.substring(AUDIENCE.length()), null, IdToken.now());
      accounts.authorize(account);
      return token(gms, accounts, asked + IdToken.mark(account), account, idToken, List.of());
    }
    if (scope == null || !scope.startsWith(OAUTH2)) return error(accounts, asked, "INVALID_SCOPE");
    List<String> scopes = List.of(scope.substring(OAUTH2.length()).trim().split("\\s+"));
    boolean cancel = outcome.kind() == Accounts.Kind.CANCEL;
    if (!cancel && accounts.ungranted(account, scopes).isEmpty()) {
      accounts.grant(account, scopes);
      return token(gms, accounts, asked, account, FakeTokens.accessToken(accounts, account, scopes), scopes);
    }
    return needPermission(gms, accounts, asked, cancel
        ? Screens.answer(Screens.Result::canceled)
        : Screens.consent(accounts, account, null, scopes, asked, allowed -> Screens.Result.ok(new Intent())));
  }

  /** The error whose recovery Intent shows screen. */
  private static Bundle needPermission(Gms gms, Accounts accounts, String asked, Screens.Content screen) {
    Intent recovery = Screens.intent(gms, screen);
    Bundle result = error(accounts, asked, "NeedPermission");
    result.putParcelable("userRecoveryIntent", recovery);
    result.putParcelable("userRecoveryPendingIntent", Screens.pending(gms, recovery));
    return result;
  }

  /** getToken with --google-account oauth: any address may be a Google account of the person's, so none is refused. */
  private static Bundle real(Gms gms, Accounts accounts, Account named, String scope, Accounts.Outcome taken) {
    String asked = "GoogleAuthUtil scope=" + scope;
    if (named == null || !named.name.matches(Accounts.EMAIL)) return error(accounts, asked, "BadUsername");
    String email = named.name;
    boolean access = scope != null && scope.startsWith(OAUTH2);
    boolean audience = scope != null && scope.startsWith(AUDIENCE);
    if (!access && !audience && !ACCOUNT_ID.equals(scope)) return error(accounts, asked, "INVALID_SCOPE");
    List<String> scopes = access ? List.of(scope.substring(OAUTH2.length()).trim().split("\\s+")) : List.of();
    GoogleOAuth oauth = GoogleOAuth.of(gms);
    String clientId = oauth.clientId(audience ? scope.substring(AUDIENCE.length()) : null);
    // What a device says of an app whose OAuth client is missing.
    if (clientId == null) return error(accounts, asked + " (no web client ID)", "UNREGISTERED_ON_API_CONSOLE");
    if (taken.kind() == Accounts.Kind.CANCEL) {
      return needPermission(gms, accounts, asked, Screens.answer(Screens.Result::canceled));
    }
    BooleanSupplier granted = () -> access ? accounts.ungranted(email, true, scopes).isEmpty()
        : accounts.isAuthorized(email, true);
    GoogleOAuth.Held held = granted.getAsBoolean() ? oauth.held(clientId, email, scopes, access) : null;
    if (held == null) {
      if (Net.offline()) return error(accounts, asked, "NetworkError");
      // Silently only for what this app was allowed here, and not after revokeAccess. The library refuses the main
      // thread itself, which the browser's answer comes on.
      if (granted.getAsBoolean() && accounts.remembered(Accounts.REVOKED) == null
          && Looper.myLooper() != Looper.getMainLooper()) {
        Accounts.Outcome silent = silently(accounts, taken,
            new GoogleOAuth.Ask(clientId, null, null, email, scopes, access, false, "none"));
        if (silent != null && silent.kind() == Accounts.Kind.ERROR && silent.code() == GoogleOAuth.NETWORK_ERROR) {
          return error(accounts, asked, "NetworkError");
        }
        held = oauth.held(clientId, email, scopes, access);
      }
    }
    if (held != null) {
      Accounts.Account account = held.account();
      if (access) accounts.grant(account, scopes);
      String token = access ? held.accessToken() : audience ? account.google().idToken() : account.sub();
      return token(gms, accounts, asked, account, token, scopes);
    }
    Supplier<GoogleOAuth.Ask> onScreen = () -> new GoogleOAuth.Ask(clientId, null, null, email, scopes, access, false,
        granted.getAsBoolean() && accounts.remembered(Accounts.REVOKED) == null ? null : "consent");
    return needPermission(gms, accounts, asked, Screens.browser(accounts, taken, onScreen, asked, answer -> {
      Accounts.Account account = answer.account();
      if (!email.equalsIgnoreCase(account.email())) {
        accounts.answered(asked, "canceled (" + account.email() + " signed in, not " + email + ")");
        return Screens.Result.canceled();
      }
      List<String> given = access
          ? scopes.stream().filter(s -> GoogleOAuth.has(answer.grant().scopes(), s)).toList() : scopes;
      accounts.grant(account, given);
      if (given.size() < scopes.size()) {
        accounts.answered(asked, "canceled (not every scope was allowed)");
        return Screens.Result.canceled();
      }
      accounts.answered(asked, "ok " + account.email());
      return Screens.Result.ok(new Intent());
    }));
  }

  /** The silent flow's answer, waited for as a device's fetch is; null when none came. */
  private static Accounts.Outcome silently(Accounts accounts, Accounts.Outcome taken, GoogleOAuth.Ask ask) {
    CompletableFuture<Accounts.Outcome> answer = new CompletableFuture<>();
    accounts.google(taken, ask, answer::complete);
    try {
      return answer.get(GoogleOAuth.SILENT_TIMEOUT_SECONDS + 10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException | TimeoutException e) {
      return null;
    }
  }

  private static Bundle error(Accounts accounts, String asked, String error) {
    accounts.answered(asked, error);
    Bundle result = new Bundle();
    result.putString("Error", error);
    return result;
  }

  /**
   * {"tokenDetails": {"TokenData": ...}}: TokenData is the app's own class (ReflectedParcelable): 1 version, 2 token,
   * 4, 5 booleans, 6 scopes.
   */
  private static Bundle token(Gms gms, Accounts accounts, String asked, Accounts.Account account, String token,
      List<String> scopes) {
    Bundle result = new Bundle();
    Parcel p = Parcel.obtain();
    try {
      Parcelable.Creator<?> creator = (Parcelable.Creator<?>) gms.app().getClassLoader()
          .loadClass("com.google.android.gms.auth.TokenData").getField("CREATOR").get(null);
      int start = SafeParcel.beginWrite(p);
      SafeParcel.writeInt(p, 1, 1);
      SafeParcel.writeString(p, 2, token);
      SafeParcel.writeBoolean(p, 4, false);
      SafeParcel.writeBoolean(p, 5, false);
      SafeParcel.writeStringList(p, 6, scopes);
      SafeParcel.endWrite(p, start);
      p.setDataPosition(0);
      Bundle details = new Bundle();
      details.putParcelable("TokenData", (Parcelable) creator.createFromParcel(p));
      result.putBundle("tokenDetails", details);
    } catch (ReflectiveOperationException | LinkageError e) {
      return error(accounts, asked + " failed: " + e, "InternalError");
    } finally {
      p.recycle();
    }
    accounts.answered(asked, "ok " + account.email());
    return result;
  }
}
