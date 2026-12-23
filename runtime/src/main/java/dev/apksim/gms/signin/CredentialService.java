package dev.apksim.gms.signin;

import android.credentials.CreateCredentialException;
import android.credentials.CreateCredentialRequest;
import android.credentials.CreateCredentialResponse;
import android.credentials.Credential;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.credentials.IClearCredentialStateCallback;
import android.credentials.ICreateCredentialCallback;
import android.credentials.ICredentialManager;
import android.credentials.IGetCredentialCallback;
import android.credentials.IPrepareGetCredentialCallback;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsSystemService;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/**
 * The framework's "credential" service (android.credentials.ICredentialManager), which androidx.credentials asks first
 * on API 34+ and whose provider is Play services on a device. It answers Sign in with Google requests
 * (GetGoogleIdOption, GetSignInWithGoogleOption) from the simulated account or a sign-in in the browser
 * (--google-account oauth), and saves and gives back passwords and passkeys; every other option finds no credential, and
 * nothing else can be created. There is no chooser: the first of the request's options that has a credential answers.
 */
public final class CredentialService implements GmsSystemService {
  private static final String DESCRIPTOR = "android.credentials.ICredentialManager";
  /** androidx.credentials' names, as the app's library puts them in Bundles and exception types. */
  private static final String TYPE_PASSWORD = "android.credentials.TYPE_PASSWORD_CREDENTIAL";
  private static final String TYPE_PASSKEY = "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL";
  private static final String ANDROIDX_KEY = "androidx.credentials.BUNDLE_KEY_";
  private static final String CREATE_DOM_ERROR = "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/";
  private static final String GET_DOM_ERROR = "androidx.credentials.TYPE_GET_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/";
  /** googleid's names (com.google.android.libraries.identity.googleid). */
  private static final String GOOGLEID = "com.google.android.libraries.identity.googleid.";
  private static final String TYPE_ID_TOKEN = GOOGLEID + "TYPE_GOOGLE_ID_TOKEN_CREDENTIAL";
  private static final String TYPE_SIWG = GOOGLEID + "TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL";
  private static final String KEY = GOOGLEID + "BUNDLE_KEY_";
  /** GetSignInWithGoogleOption's own keys. */
  private static final String SIWG_KEY = GOOGLEID + "siwg.BUNDLE_KEY_";

  /** What a Sign in with Google option asks for. */
  private record GoogleRequest(String audience, String nonce, boolean onlyAuthorized, String hostedDomain) {
    static GoogleRequest of(Bundle data) {
      return new GoogleRequest(data.getString(KEY + "SERVER_CLIENT_ID", data.getString(SIWG_KEY + "SERVER_CLIENT_ID")),
          data.getString(KEY + "NONCE", data.getString(SIWG_KEY + "NONCE")),
          data.getBoolean(KEY + "FILTER_BY_AUTHORIZED_ACCOUNTS", false),
          data.getString(KEY + "HOSTED_DOMAIN_FILTER", data.getString(SIWG_KEY + "HOSTED_DOMAIN_FILTER")));
    }

    String described() {
      return "serverClientId=" + audience + " nonce=" + nonce + " filterByAuthorizedAccounts=" + onlyAuthorized
          + (hostedDomain == null ? "" : " hostedDomain=" + hostedDomain);
    }
  }

  @Override
  public IBinder binder(Gms gms) {
    Binder binder = new Binder();
    InvocationHandler handler = (proxy, method, args) -> {
      switch (method.getName()) {
        case "asBinder":
          return binder;
        case "hashCode":
          return System.identityHashCode(proxy);
        case "equals":
          return proxy == args[0];
        case "toString":
          return "apksim CredentialManager";
        case "isServiceEnabled":
          return true;
        case "isEnabledCredentialProviderService":
          return false;
        case "getCredentialProviderServices", "getCredentialProviderServicesForTesting":
          return List.of();
        case "executeGetCredential":
          get(gms, (GetCredentialRequest) args[0], (IGetCredentialCallback) args[1]);
          // No cancellation signal: a simulated answer is already on its way, and a sign-in in the browser
          // (--google-account oauth) waits on whatever the app cancels.
          return null;
        case "executePrepareGetCredential":
          IPrepareGetCredentialCallback prepare = (IPrepareGetCredentialCallback) args[1];
          answer(gms, () -> prepare.onError(GetCredentialException.TYPE_UNKNOWN,
              "prepareGetCredential is not simulated"));
          return null;
        case "executeCreateCredential":
          create(gms, (CreateCredentialRequest) args[0], (ICreateCredentialCallback) args[1]);
          return null;
        case "clearCredentialState":
          IClearCredentialStateCallback clear = (IClearCredentialStateCallback) args[1];
          answer(gms, clear::onSuccess);
          return null;
        default:
          throw new UnsupportedOperationException(method.getName() + " is not supported by apksim's Credential Manager");
      }
    };
    binder.attachInterface((ICredentialManager) Proxy.newProxyInstance(ICredentialManager.class.getClassLoader(),
        new Class<?>[] {ICredentialManager.class}, handler), DESCRIPTOR);
    return binder;
  }

  private interface Callback {
    void run() throws RemoteException;
  }

  /** Off the caller's stack, as the system server's oneway callbacks are. */
  private static void answer(Gms gms, Callback callback) {
    gms.reply(() -> {
      try {
        callback.run();
      } catch (RemoteException e) {
        gms.log("signin", "the client is gone: " + e);
      }
    });
  }

  private void get(Gms gms, GetCredentialRequest request, IGetCredentialCallback callback) {
    Accounts accounts = Accounts.of(gms);
    StringJoiner wanted = new StringJoiner(" + ", "credential-manager ", "");
    boolean supported = false;
    for (CredentialOption option : request.getCredentialOptions()) {
      Bundle data = option.getCredentialRetrievalData();
      switch (option.getType()) {
        case TYPE_ID_TOKEN, TYPE_SIWG -> wanted.add(GoogleRequest.of(data).described());
        case TYPE_PASSWORD -> wanted.add("password");
        case TYPE_PASSKEY -> wanted.add("passkey rpId=" + Passkeys.rpId(data.getString(ANDROIDX_KEY + "REQUEST_JSON", "")));
        default -> {
          wanted.add(option.getType());
          continue;
        }
      }
      supported = true;
    }
    String asked = wanted.toString();
    if (!supported) {
      accounts.answered(asked, "no credential (not simulated)");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available"));
      return;
    }

    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      accounts.answered(asked, "canceled");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, "The user canceled the sign-in"));
      return;
    }
    if (outcome.kind() == Accounts.Kind.ERROR) {
      String message = "error " + outcome.code() + " (gms signin next error)";
      accounts.answered(asked, message);
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, message));
      return;
    }

    offer(gms, request.getCredentialOptions(), 0, outcome, asked, "", callback);
  }

  /** The first of options from {@code from} on that has a credential. why: what an earlier Google option lacked. */
  private void offer(Gms gms, List<CredentialOption> options, int from, Accounts.Outcome outcome, String asked,
      String why, IGetCredentialCallback callback) {
    Accounts accounts = Accounts.of(gms);
    for (int i = from; i < options.size(); i++) {
      CredentialOption option = options.get(i);
      Bundle data = option.getCredentialRetrievalData();
      switch (option.getType()) {
        case TYPE_ID_TOKEN, TYPE_SIWG -> {
          GoogleRequest google = GoogleRequest.of(data);
          // Not worth a browser: whoever signs in there is not an authorized account.
          if (accounts.oauth() && google.onlyAuthorized() && !accounts.anyAuthorized()) {
            why = " (no account has signed in to this app)";
            continue;
          }
          int rest = i + 1;
          String before = why;
          accounts.google(outcome,
              new GoogleOAuth.Ask(google.audience(), google.nonce(), google.hostedDomain(), null),
              signedIn -> give(gms, options, rest, outcome, signedIn, google, asked, before, callback));
          return;
        }
        case TYPE_PASSWORD -> {
          ArrayList<String> allowed = data.getStringArrayList(ANDROIDX_KEY + "ALLOWED_USER_IDS");
          Passwords.Password password = Passwords.of(gms).find(allowed == null ? List.of() : allowed);
          if (password == null) continue;
          Bundle saved = new Bundle();
          saved.putString(ANDROIDX_KEY + "ID", password.id());
          saved.putString(ANDROIDX_KEY + "PASSWORD", password.password());
          accounts.answered(asked, "ok password id=" + password.id());
          respond(gms, callback, TYPE_PASSWORD, saved);
          return;
        }
        case TYPE_PASSKEY -> {
          try {
            String json = Passkeys.of(gms).signIn(data.getString(ANDROIDX_KEY + "REQUEST_JSON", ""));
            if (json == null) continue;
            Bundle signed = new Bundle();
            signed.putString(ANDROIDX_KEY + "AUTHENTICATION_RESPONSE_JSON", json);
            accounts.answered(asked, "ok passkey");
            respond(gms, callback, TYPE_PASSKEY, signed);
          } catch (Passkeys.Refused e) {
            accounts.answered(asked, e.getMessage());
            answer(gms, () -> callback.onError(GET_DOM_ERROR + e.domError, e.getMessage()));
          } catch (GeneralSecurityException e) {
            accounts.answered(asked, "failed: " + e);
            answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, e.toString()));
          }
          return;
        }
        default -> {
          // Not simulated.
        }
      }
    }
    accounts.answered(asked, "no credential" + why);
    answer(gms, () -> callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available"));
  }

  /** What the Google sign-in of a request's option came to. outcome: the request's own, for the options after it. */
  private void give(Gms gms, List<CredentialOption> options, int rest, Accounts.Outcome outcome,
      Accounts.Outcome signedIn, GoogleRequest google, String asked, String why, IGetCredentialCallback callback) {
    Accounts accounts = Accounts.of(gms);
    if (signedIn.kind() == Accounts.Kind.CANCEL) {
      accounts.answered(asked, "canceled (" + signedIn.why() + ")");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, "The user canceled the sign-in"));
      return;
    }
    if (signedIn.kind() == Accounts.Kind.ERROR) {
      String message = "error " + signedIn.code() + ": " + signedIn.why();
      accounts.answered(asked, message);
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, message));
      return;
    }
    Accounts.Account account = signedIn.account();
    if (account != null) {
      String refusal = Accounts.domainRefusal(account, google.hostedDomain());
      if (refusal == null && google.onlyAuthorized() && !accounts.isAuthorized(account)) {
        refusal = account.email() + " has not signed in to this app";
      }
      if (refusal == null) {
        accounts.authorize(account);
        accounts.answered(asked, "ok " + account.email() + IdToken.mark(account));
        respond(gms, callback, TYPE_ID_TOKEN, googleData(account, google));
        return;
      }
      why = " (" + refusal + ")";
    }
    offer(gms, options, rest, outcome, asked, why, callback);
  }

  private static void respond(Gms gms, IGetCredentialCallback callback, String type, Bundle data) {
    answer(gms, () -> callback.onResponse(new GetCredentialResponse(new Credential(type, data))));
  }

  private static Bundle googleData(Accounts.Account account, GoogleRequest request) {
    Bundle data = new Bundle();
    data.putString(KEY + "ID", account.email());
    data.putString(KEY + "ID_TOKEN", IdToken.make(account, request.audience(), request.nonce(), IdToken.now()));
    data.putString(KEY + "DISPLAY_NAME", account.name());
    data.putString(KEY + "GIVEN_NAME", account.givenName());
    data.putString(KEY + "FAMILY_NAME", account.familyName());
    return data;
  }

  private void create(Gms gms, CreateCredentialRequest request, ICreateCredentialCallback callback) {
    Accounts accounts = Accounts.of(gms);
    Bundle data = request.getCredentialData();
    switch (request.getType()) {
      case TYPE_PASSWORD -> {
        String id = data.getString(ANDROIDX_KEY + "ID");
        String password = data.getString(ANDROIDX_KEY + "PASSWORD");
        if (id == null || password == null) {
          answer(gms, () -> callback.onError(CreateCredentialException.TYPE_UNKNOWN, "no ID or password to save"));
          return;
        }
        Passwords.of(gms).add(id, password);
        accounts.answered("credential-manager create password", "saved id=" + id);
        answer(gms, () -> callback.onResponse(new CreateCredentialResponse(new Bundle())));
      }
      case TYPE_PASSKEY -> {
        String json = data.getString(ANDROIDX_KEY + "REQUEST_JSON", "");
        String asked = "credential-manager create passkey rpId=" + Passkeys.rpId(json);
        try {
          Bundle made = new Bundle();
          made.putString(ANDROIDX_KEY + "REGISTRATION_RESPONSE_JSON", Passkeys.of(gms).register(json));
          accounts.answered(asked, "created");
          answer(gms, () -> callback.onResponse(new CreateCredentialResponse(made)));
        } catch (Passkeys.Refused e) {
          accounts.answered(asked, e.getMessage());
          answer(gms, () -> callback.onError(CREATE_DOM_ERROR + e.domError, e.getMessage()));
        } catch (GeneralSecurityException e) {
          accounts.answered(asked, "failed: " + e);
          answer(gms, () -> callback.onError(CreateCredentialException.TYPE_UNKNOWN, e.toString()));
        }
      }
      default -> answer(gms, () -> callback.onError(CreateCredentialException.TYPE_NO_CREATE_OPTIONS,
          "apksim saves only passwords and passkeys"));
    }
  }
}
