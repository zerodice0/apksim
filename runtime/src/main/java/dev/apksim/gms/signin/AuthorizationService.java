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
import dev.apksim.net.Net;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Identity.getAuthorizationClient: IAuthorizationService. authorize answers with a fake access token and, for offline
 * access, a fake server auth code when the account has granted every scope, and else with a PendingIntent whose screen
 * asks for consent. With --google-account oauth both are Google's: a live token is given at once, what was allowed before
 * is asked of Google silently (a server auth code is new each time), and what this app was not allowed here shows
 * Google's consent screen in the browser. revokeAccess forgets what was granted, and clearToken throws an access token
 * away.
 */
public final class AuthorizationService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.auth.api.identity.internal.IAuthorizationService";
  private static final String CALLBACK = "com.google.android.gms.auth.api.identity.internal.IAuthorizationCallback";
  private static final int AUTHORIZE = 1;
  private static final int REVOKE_ACCESS = 3;
  private static final int CLEAR_TOKEN = 4;
  /** CommonStatusCodes. */
  private static final int INVALID_ACCOUNT = 5;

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
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      resolve(gms, callback, Screens.answer(() -> {
        accounts.answered(asked, "canceled");
        return Screens.Result.canceled();
      }));
      return;
    }
    if (accounts.oauth()) {
      real(gms, accounts, request, outcome, asked, callback);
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

  /** authorize with --google-account oauth. */
  private static void real(Gms gms, Accounts accounts, Request request, Accounts.Outcome taken, String asked,
      IBinder callback) {
    GoogleOAuth oauth = GoogleOAuth.of(gms);
    String clientId = oauth.clientId(request.serverClientId);
    if (clientId == null) {
      String why = "no web client ID: sign in with one first, or give the app a default_web_client_id string";
      accounts.answered(asked, "error " + GoogleOAuth.DEVELOPER_ERROR + " (" + why + ")");
      answer(gms, callback, new Wire.Status(GoogleOAuth.DEVELOPER_ERROR, "apksim: " + why, null), null, null);
      return;
    }
    String email = request.account != null ? request.account.name : accounts.remembered(Accounts.ACCOUNT);
    boolean granted = granted(accounts, request, email);
    if (granted && !request.offline) {
      GoogleOAuth.Held held = oauth.held(clientId, email, scopes(accounts, request, email), true);
      if (held != null && Accounts.domainRefusal(held.account(), request.hostedDomain) == null) {
        Authorized result = real(accounts, request, held.account(), held.accessToken(), held.scopes(), null);
        accounts.answered(asked, "ok " + email);
        answer(gms, callback, Wire.Status.SUCCESS, result, null);
        return;
      }
    }
    // Nothing is asked of Google without the person for what this app was not allowed here, nor after revokeAccess.
    boolean allowed = granted && accounts.remembered(Accounts.REVOKED) == null;
    // Asked when the screen is up: what was allowed may have been taken away since.
    Supplier<GoogleOAuth.Ask> onScreen = () -> {
      boolean consent = !granted(accounts, request, email) || accounts.remembered(Accounts.REVOKED) != null;
      return ask(accounts, clientId, email, request,
          consent ? email == null ? "consent select_account" : "consent" : null);
    };
    Screens.Content screen = Screens.browser(accounts, taken, onScreen, asked, answer -> {
      String refusal = refusal(request, answer.account());
      if (refusal != null) {
        accounts.answered(asked, "canceled (" + refusal + ")");
        return Screens.Result.canceled();
      }
      Authorized result = real(accounts, request, answer);
      accounts.answered(asked, "ok " + answer.account().email());
      return Screens.Result.ok("authorization_result", Parcels.bytes(p -> write(p, result, null)));
    });
    if (!allowed) {
      // As a device, which has to ask its server: no consent screen without the network.
      if (Net.offline()) offline(gms, accounts, asked, callback);
      else {
        accounts.answered(asked, "needs consent");
        resolve(gms, callback, screen);
      }
      return;
    }
    accounts.google(taken, ask(accounts, clientId, email, request, "none"), answer -> {
      if (answer.kind() == Accounts.Kind.OK && answer.account().email().equalsIgnoreCase(email)
          && refusal(request, answer.account()) == null) {
        Authorized result = real(accounts, request, answer);
        accounts.answered(asked, "ok " + answer.account().email());
        answer(gms, callback, Wire.Status.SUCCESS, result, null);
      } else if (answer.kind() == Accounts.Kind.ERROR && answer.code() == GoogleOAuth.NETWORK_ERROR) {
        offline(gms, accounts, asked, callback);
      } else {
        // Google wants the person: its consent screen, or a sign-in.
        accounts.answered(asked, "needs consent");
        resolve(gms, callback, screen);
      }
    });
  }

  /** Whether this app was allowed all the request asks for email, so that Google may answer without its screen. */
  private static boolean granted(Accounts accounts, Request request, String email) {
    return email != null && !request.forceCode && accounts.ungranted(email, true, request.scopes).isEmpty();
  }

  /** What the token is for: as on a device the scopes granted before too, unless the request opts out. */
  private static List<String> scopes(Accounts accounts, Request request, String email) {
    Set<String> scopes = new LinkedHashSet<>(request.scopes);
    if (!request.onlyRequested && email != null) scopes.addAll(accounts.granted(email, true));
    return List.copyOf(scopes);
  }

  private static GoogleOAuth.Ask ask(Accounts accounts, String clientId, String email, Request request, String prompt) {
    return new GoogleOAuth.Ask(clientId, null, request.hostedDomain, email, scopes(accounts, request, email), true,
        request.offline, prompt);
  }

  private static void offline(Gms gms, Accounts accounts, String asked, IBinder callback) {
    accounts.answered(asked, "error " + GoogleOAuth.NETWORK_ERROR + " (no network)");
    answer(gms, callback, new Wire.Status(GoogleOAuth.NETWORK_ERROR, null, null), null, null);
  }

  /** Why the browser's account is not the one the request is for, or null. */
  private static String refusal(Request request, Accounts.Account account) {
    if (request.account != null && !request.account.name.equalsIgnoreCase(account.email())) {
      return account.email() + " signed in, not " + request.account.name;
    }
    return Accounts.domainRefusal(account, request.hostedDomain);
  }

  private static Authorized real(Accounts accounts, Request request, Accounts.Outcome answer) {
    Accounts.Grant grant = answer.grant();
    return real(accounts, request, answer.account(), grant.accessToken(), grant.scopes(), grant.serverAuthCode());
  }

  /** The scopes the request has of Google's: those asked for and allowed, and what was allowed before, as authorized(). */
  private static Authorized real(Accounts accounts, Request request, Accounts.Account account, String token,
      Set<String> has, String code) {
    List<String> asked = request.scopes.stream().filter(scope -> GoogleOAuth.has(has, scope)).toList();
    accounts.grant(account, asked);
    Set<String> scopes = new LinkedHashSet<>(asked);
    if (!request.onlyRequested) {
      for (String scope : accounts.granted(account)) {
        if (GoogleOAuth.has(has, scope)) scopes.add(scope);
      }
    }
    return new Authorized(code, token, List.copyOf(scopes), account);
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
