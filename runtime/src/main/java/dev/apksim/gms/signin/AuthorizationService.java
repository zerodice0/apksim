package dev.apksim.gms.signin;

import android.accounts.Account;
import android.app.PendingIntent;
import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Identity.getAuthorizationClient: IAuthorizationService. authorize answers with a fake access token and, for offline
 * access, a fake server auth code when the account has granted every scope, and else with a PendingIntent whose screen
 * asks for consent. revokeAccess forgets what was granted, and clearToken throws an access token away.
 */
public final class AuthorizationService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.auth.api.identity.internal.IAuthorizationService";
  private static final String CALLBACK = "com.google.android.gms.auth.api.identity.internal.IAuthorizationCallback";
  private static final int AUTHORIZE = 1;
  private static final int REVOKE_ACCESS = 3;
  private static final int CLEAR_TOKEN = 4;
  /** CommonStatusCodes. */
  private static final int INVALID_ACCOUNT = 5;
  /** CommonStatusCodes. */
  private static final int INTERNAL_ERROR = 8;

  @Override
  public Feature[] features() {
    return new Feature[] {new Feature("auth_api_credentials_authorize", 1),
        new Feature("auth_api_credentials_revoke_access", 1), new Feature("auth_api_credentials_clear_token", 1)};
  }

  /** AuthorizationRequest's parts. */
  private static final class Request {
    List<String> scopes = new ArrayList<>();
    String serverClientId;
    boolean offline;
    boolean forceCode;
    boolean onlyRequested;
    Account account;
    String hostedDomain;
  }

  /** AuthorizationResult's parts. */
  private record Authorized(String serverAuthCode, String accessToken, List<String> scopes, Accounts.Account account) {}

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        if (code != AUTHORIZE && code != REVOKE_ACCESS && code != CLEAR_TOKEN) return false;
        IBinder callback = data.readStrongBinder();
        boolean given = data.readInt() != 0;
        reply.writeNoException();
        Accounts accounts = Accounts.of(gms);
        if (code == AUTHORIZE) {
          Request request = new Request();
          if (given) read(data, request);
          authorize(gms, accounts, request, callback);
        } else if (code == REVOKE_ACCESS) {
          accounts.revoke();
          accounts.answered("authorization revokeAccess", "ok");
          Wire.statusCallback(gms, callback, Wire.Status.SUCCESS);
        } else {
          String token = given ? token(data) : null;
          if (token != null) accounts.clearToken(token);
          accounts.answered("authorization clearToken", "ok");
          Wire.statusCallback(gms, callback, Wire.Status.SUCCESS);
        }
        return true;
      }
    };
  }

  private static void authorize(Gms gms, Accounts accounts, Request request, IBinder callback) {
    String asked = "authorization scopes=" + String.join(",", request.scopes)
        + (request.offline ? " offline serverClientId=" + request.serverClientId : "")
        + (request.hostedDomain == null ? "" : " hostedDomain=" + request.hostedDomain);
    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.ERROR) {
      accounts.answered(asked, "error " + outcome.code());
      answer(gms, callback, new Wire.Status(outcome.code(), "error " + outcome.code() + " (gms signin next error)", null),
          null, null);
      return;
    }
    if (accounts.oauth()) {
      // A sign-in in the browser gives an ID token for the client that asked, and no access to anything.
      accounts.answered(asked, "error " + INTERNAL_ERROR + " (not simulated with --google-account oauth)");
      answer(gms, callback, new Wire.Status(INTERNAL_ERROR, "apksim: --google-account oauth authorizes nothing", null),
          null, null);
      return;
    }
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      resolve(gms, callback, Screens.answer(() -> {
        accounts.answered(asked, "canceled");
        return Screens.Result.canceled();
      }));
      return;
    }
    Accounts.Account account = outcome.account();
    if (request.account != null && (account == null || !request.account.name.equalsIgnoreCase(account.email()))) {
      accounts.answered(asked, "invalid account (no account " + request.account.name + ")");
      answer(gms, callback, new Wire.Status(INVALID_ACCOUNT, null, null), null, null);
      return;
    }
    if (account != null && Accounts.domainRefusal(account, request.hostedDomain) != null) account = null;
    if (account != null && !request.forceCode && accounts.ungranted(account, request.scopes).isEmpty()) {
      accounts.grant(account, request.scopes);
      accounts.answered(asked, "ok " + account.email());
      answer(gms, callback, Wire.Status.SUCCESS, authorized(accounts, account, request), null);
      return;
    }
    accounts.answered(asked, "needs consent");
    resolve(gms, callback, Screens.consent(accounts, account, request.hostedDomain, request.scopes, asked,
        allowed -> Screens.Result.ok("authorization_result",
            Parcels.bytes(p -> write(p, authorized(accounts, allowed, request), null)))));
  }

  private static void resolve(Gms gms, IBinder callback, Screens.Content screen) {
    answer(gms, callback, Wire.Status.SUCCESS, null, Screens.pending(gms, screen));
  }

  /** As on a device, the scopes granted before come too, unless the request opts out. */
  private static Authorized authorized(Accounts accounts, Accounts.Account account, Request request) {
    Set<String> scopes = new LinkedHashSet<>(request.scopes);
    if (!request.onlyRequested) scopes.addAll(accounts.granted(account));
    String code = request.offline ? FakeTokens.serverAuthCode(account, request.serverClientId) : null;
    return new Authorized(code, FakeTokens.accessToken(accounts, account, scopes), List.copyOf(scopes), account);
  }

  private static void answer(Gms gms, IBinder callback, Wire.Status status, Authorized result, PendingIntent pending) {
    gms.reply(() -> {
      Parcel data = Wire.call(CALLBACK);
      data.writeInt(1);
      Wire.writeStatus(data, status);
      if (result == null && pending == null) {
        data.writeInt(0);
      } else {
        data.writeInt(1);
        write(data, result, pending);
      }
      Wire.send(callback, 1, data);
    });
  }

  /**
   * AuthorizationResult: 1 serverAuthCode, 2 accessToken, 4 grantedScopes, 5 the GoogleSignInAccount, 6 PendingIntent.
   */
  private static void write(Parcel p, Authorized result, PendingIntent pending) {
    int start = SafeParcel.beginWrite(p);
    List<String> scopes = result == null ? List.of() : result.scopes();
    if (result != null) {
      SafeParcel.writeString(p, 1, result.serverAuthCode());
      SafeParcel.writeString(p, 2, result.accessToken());
    }
    SafeParcel.writeStringList(p, 4, scopes);
    if (result != null) {
      SafeParcel.writeObject(p, 5, result.account(), (q, account) -> Parcels.writeGoogleAccount(q, account, scopes, null,
          result.serverAuthCode(), IdToken.now()));
    }
    SafeParcel.writeParcelable(p, 6, pending);
    SafeParcel.endWrite(p, start);
  }

  /**
   * AuthorizationRequest: 1 scopes, 2 serverClientId, 3 offline access, 5 account, 6 hostedDomain,
   * 8 forceCodeForRefreshToken, 10 optOutIncludingGrantedScopes.
   */
  private static void read(Parcel p, Request request) {
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> request.scopes = Parcels.readScopes(p, h);
        case 2 -> request.serverClientId = SafeParcel.readString(p, h);
        case 3 -> request.offline = SafeParcel.readBoolean(p, h);
        case 5 -> request.account = SafeParcel.readParcelable(p, h, Account.CREATOR);
        case 6 -> request.hostedDomain = SafeParcel.readString(p, h);
        case 8 -> request.forceCode = SafeParcel.readBoolean(p, h);
        case 10 -> request.onlyRequested = SafeParcel.readBoolean(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
  }

  /** ClearTokenRequest: 1 the token. */
  private static String token(Parcel p) {
    String token = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 1) token = SafeParcel.readString(p, h);
      else SafeParcel.skip(p, h);
    }
    return token;
  }
}
