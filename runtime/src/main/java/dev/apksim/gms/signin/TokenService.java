package dev.apksim.gms.signin;

import android.accounts.Account;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import java.util.List;

/**
 * GoogleAuthUtil's service (com.google.android.gms.auth.GetToken, IAuthManagerService, which the library binds by name):
 * getToken for "oauth2:SCOPES" gives AuthorizationClient's access token once granted, and before that the NeedPermission
 * error whose recovery Intent opens the consent screen; "audience:server:client_id:ID" gives an ID token, and
 * getAccountId the account's ID. clearToken throws a token away.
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
    // A sign-in in the browser gives an ID token for the client that asked, and no access to anything.
    if (accounts.oauth()) return error(accounts, asked + " (not simulated with --google-account oauth)", "Unknown");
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
    Intent recovery = Screens.intent(gms, cancel
        ? Screens.answer(Screens.Result::canceled)
        : Screens.consent(accounts, account, null, scopes, asked, allowed -> Screens.Result.ok(new Intent())));
    Bundle result = error(accounts, asked, "NeedPermission");
    result.putParcelable("userRecoveryIntent", recovery);
    result.putParcelable("userRecoveryPendingIntent", Screens.pending(gms, recovery));
    return result;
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
