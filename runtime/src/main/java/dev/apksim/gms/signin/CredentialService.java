package dev.apksim.gms.signin;

import android.content.pm.PackageManager;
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
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.ICancellationSignal;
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
 * nothing else can be created. As on a device, a request for a password or passkey asks: a sheet to confirm the one there
 * is (none when its option allows choosing it itself) or to choose among several, unless `gms signin next ok` answered it
 * beforehand; a request for the account alone is answered at once, and "Sign in with Google"
 * (GetSignInWithGoogleOption) opens the account screen. Saving a password or passkey asks too. A browser may ask a passkey
 * for a web origin, with the permission it needs for that.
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
  private static final String SET_ORIGIN = "android.permission.CREDENTIAL_MANAGER_SET_ORIGIN";
  /** A device's message when the user closes its screen. */
  private static final String CANCELED = "[16] Cancelled by user.";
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
  public IBinder binder(Gms first) {
    Binder binder = new Binder();
    InvocationHandler handler = (proxy, method, args) -> {
      // The app may keep its CredentialManager from one instrumented test to the next, which has a new Application and a
      // new stand-in: as a device's system service, which lives on, this answers with the current one's state.
      Gms gms = Gms.current();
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
          GetCredentialRequest wanted = (GetCredentialRequest) args[0];
          checkOrigin(gms, wanted.getOrigin());
          return get(gms, wanted, (IGetCredentialCallback) args[1]);
        case "executePrepareGetCredential":
          IPrepareGetCredentialCallback prepare = (IPrepareGetCredentialCallback) args[1];
          answer(gms, () -> prepare.onError(GetCredentialException.TYPE_UNKNOWN,
              "prepareGetCredential is not simulated"));
          return null;
        case "executeCreateCredential":
          CreateCredentialRequest made = (CreateCredentialRequest) args[0];
          checkOrigin(gms, made.getOrigin());
          return create(gms, made, (ICreateCredentialCallback) args[1]);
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

  /** As the system server: only a caller with the permission may name a web origin. */
  private static void checkOrigin(Gms gms, String origin) {
    if (origin == null) return;
    if (gms.app().checkSelfPermission(SET_ORIGIN) == PackageManager.PERMISSION_GRANTED) {
      gms.log("signin", "a request for the origin " + origin + ": a device's Google Password Manager takes it only from "
          + "the browsers on its privileged list");
      return;
    }
    throw new SecurityException(gms.app().getPackageName() + " does not have " + SET_ORIGIN);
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

  /** Returns what the app's CancellationSignal reaches, or null when the answer is already on its way. */
  private ICancellationSignal get(Gms gms, GetCredentialRequest request, IGetCredentialCallback callback) {
    Accounts accounts = Accounts.of(gms);
    StringJoiner wanted = new StringJoiner(" + ", "credential-manager ", "");
    boolean supported = false;
    boolean passkey = false;
    for (CredentialOption option : request.getCredentialOptions()) {
      Bundle data = option.getCredentialRetrievalData();
      switch (option.getType()) {
        case TYPE_ID_TOKEN, TYPE_SIWG -> wanted.add(GoogleRequest.of(data).described());
        case TYPE_PASSWORD -> wanted.add("password");
        case TYPE_PASSKEY -> {
          wanted.add("passkey rpId=" + Passkeys.rpId(data.getString(ANDROIDX_KEY + "REQUEST_JSON", "")));
          passkey = true;
        }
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
      return null;
    }

    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      accounts.answered(asked, "canceled");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, CANCELED));
      return null;
    }
    if (outcome.kind() == Accounts.Kind.ERROR) {
      String message = "error " + outcome.code() + " (gms signin next error)";
      accounts.answered(asked, message);
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, message));
      return null;
    }

    ICancellationSignal transport = CancellationSignal.createTransport();
    CancellationSignal cancelled = CancellationSignal.fromTransport(transport);
    Runnable choose = () -> choose(gms, request, callback, asked, outcome, cancelled);
    // A passkey's site, and a website's of a saved password, is asked off the app's thread.
    if (passkey || Passwords.of(gms).fromWebsites()) {
      AssetLinks.of(gms).run(choose, e -> answer(gms,
          () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, e.toString())));
    } else {
      choose.run();
    }
    return transport;
  }

  /** Collects what the request can be answered with, and asks the user which where a device would. */
  private static void choose(Gms gms, GetCredentialRequest request, IGetCredentialCallback callback, String asked,
      Accounts.Outcome outcome, CancellationSignal cancelled) {
    Accounts accounts = Accounts.of(gms);
    Accounts.Account account = outcome.account();
    List<Screens.Choice<Runnable>> choices = new ArrayList<>();
    boolean saved = false;  // a password or passkey was asked for: a device's sheet comes up
    boolean auto = false;  // the first choice's option lets it be picked without asking
    Passkeys.Refused unverified = null;
    String why = "";
    boolean browser = false;  // a choice of signing in in the browser is there: one account is chosen in it
    List<CredentialOption> options = request.getCredentialOptions();
    for (int i = 0; i < options.size(); i++) {
      CredentialOption option = options.get(i);
      Bundle data = option.getCredentialRetrievalData();
      int before = choices.size();
      switch (option.getType()) {
        case TYPE_ID_TOKEN, TYPE_SIWG -> {
          GoogleRequest google = GoogleRequest.of(data);
          // GetSignInWithGoogleOption has the type of GetGoogleIdOption's answer, and keys of its own.
          boolean button = data.containsKey(SIWG_KEY + "SERVER_CLIENT_ID");
          // --google-account oauth: the account is chosen in the browser, which the button opens at once.
          if (accounts.oauth()) {
            if (button) {
              browse(gms, options, i, outcome, asked, why, callback, cancelled);
              return;
            }
            // Not worth a browser: whoever signs in there is not an authorized account.
            if (google.onlyAuthorized() && !accounts.anyAuthorized()) {
              why = " (no account has signed in to this app)";
              continue;
            }
            if (browser) continue;
            browser = true;
            int from = i;
            String lacked = why;
            choices.add(new Screens.Choice<>("Sign in with Google in your browser",
                () -> browse(gms, options, from, outcome, asked, lacked, callback, cancelled)));
          } else if (button) {
            // `next ok`: the account, without the screen, when it is one the request takes.
            if (outcome.preset() && account != null
                && Accounts.domainRefusal(account, google.hostedDomain()) == null) {
              if (cancelled.isCanceled()) return;
              accounts.authorize(account);
              accounts.answered(asked, "ok " + account.email() + IdToken.mark(account));
              respond(gms, callback, TYPE_ID_TOKEN, googleData(account, google));
              return;
            }
            gms.onMain(() -> chooser(gms, google, callback, asked, cancelled));
            return;
          } else if (account != null) {
            String refusal = Accounts.domainRefusal(account, google.hostedDomain());
            if (refusal == null && google.onlyAuthorized() && !accounts.isAuthorized(account)) {
              refusal = account.email() + " has not signed in to this app";
            }
            if (refusal != null) {
              why = " (" + refusal + ")";
              continue;
            }
            choices.add(new Screens.Choice<>(account.email() + " (Google)", () -> {
              accounts.authorize(account);
              accounts.answered(asked, "ok " + account.email() + IdToken.mark(account));
              respond(gms, callback, TYPE_ID_TOKEN, googleData(account, google));
            }));
          }
        }
        case TYPE_PASSWORD -> {
          saved = true;
          ArrayList<String> allowed = data.getStringArrayList(ANDROIDX_KEY + "ALLOWED_USER_IDS");
          for (Passwords.Password password : Passwords.of(gms).all(allowed == null ? List.of() : allowed)) {
            if (password.site() != null && !AssetLinks.of(gms).shares(password.site())) continue;
            choices.add(new Screens.Choice<>(password.id() + " (password)", () -> {
              Bundle answer = new Bundle();
              answer.putString(ANDROIDX_KEY + "ID", password.id());
              answer.putString(ANDROIDX_KEY + "PASSWORD", password.password());
              accounts.answered(asked, "ok password id=" + password.id());
              respond(gms, callback, TYPE_PASSWORD, answer);
            }));
          }
        }
        case TYPE_PASSKEY -> {
          saved = true;
          try {
            for (Passkeys.Offer offer : Passkeys.of(gms).offers(data.getString(ANDROIDX_KEY + "REQUEST_JSON", ""),
                caller(request.getOrigin(), data))) {
              choices.add(new Screens.Choice<>(offer.label(), () -> sign(gms, offer, callback, asked)));
            }
          } catch (Passkeys.Refused e) {
            if (e.unverified) {
              unverified = e;
              continue;
            }
            refused(gms, e, callback, asked);
            return;
          } catch (GeneralSecurityException e) {
            failed(gms, e, callback, asked);
            return;
          }
        }
        default -> {
          // Not simulated.
        }
      }
      // Only a password is picked by itself: a passkey's option always allows it (androidx.credentials), and a device
      // asks for it all the same.
      if (before == 0 && !choices.isEmpty() && option.getType().equals(TYPE_PASSWORD)) {
        auto = data.getBoolean(ANDROIDX_KEY + "IS_AUTO_SELECT_ALLOWED", false);
      }
    }
    if (cancelled.isCanceled()) return;  // while a site was asked: nothing is answered, or signed
    if (choices.isEmpty()) {
      if (unverified != null) {
        refused(gms, unverified, callback, asked);
      } else {
        accounts.answered(asked, "no credential" + why);
        answer(gms, () -> callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available"));
      }
    } else if (!saved || outcome.preset() || auto && choices.size() == 1) {
      choices.get(0).then().run();
    } else {
      gms.onMain(() -> sheet(gms, choices, callback, asked, cancelled));
    }
  }

  private static void sign(Gms gms, Passkeys.Offer offer, IGetCredentialCallback callback, String asked) {
    try {
      Bundle signed = new Bundle();
      signed.putString(ANDROIDX_KEY + "AUTHENTICATION_RESPONSE_JSON", offer.sign());
      Accounts.of(gms).answered(asked, "ok passkey");
      respond(gms, callback, TYPE_PASSKEY, signed);
    } catch (Passkeys.Refused e) {
      refused(gms, e, callback, asked);
    } catch (GeneralSecurityException e) {
      failed(gms, e, callback, asked);
    }
  }

  private static void refused(Gms gms, Passkeys.Refused e, IGetCredentialCallback callback, String asked) {
    Accounts.of(gms).answered(asked, e.getMessage());
    if (e.canceled) answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, CANCELED));
    else answer(gms, () -> callback.onError(GET_DOM_ERROR + e.domError, e.getMessage()));
  }

  private static void failed(Gms gms, GeneralSecurityException e, IGetCredentialCallback callback, String asked) {
    Accounts.of(gms).answered(asked, "failed: " + e);
    answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, e.toString()));
  }

  /** The sheet of saved sign-ins over the app. */
  private static void sheet(Gms gms, List<Screens.Choice<Runnable>> choices, IGetCredentialCallback callback,
      String asked, CancellationSignal cancelled) {
    if (cancelled.isCanceled()) return;
    Accounts accounts = Accounts.of(gms);
    accounts.answered(asked, "sign-in sheet");
    Runnable close = Screens.show(gms, Screens.use(choices, (page, then) -> {
      page.close();
      then.run();
    }), () -> {
      accounts.answered(asked, "canceled");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, CANCELED));
    });
    // A cancelled request is not answered.
    cancelled.setOnCancelListener(() -> gms.onMain(close));
  }

  /** "Sign in with Google": the account screen over the app, with the answer of what the user does there. */
  private static void chooser(Gms gms, GoogleRequest google, IGetCredentialCallback callback, String asked,
      CancellationSignal cancelled) {
    if (cancelled.isCanceled()) return;
    Accounts accounts = Accounts.of(gms);
    accounts.answered(asked, "account screen");
    Runnable close = Screens.show(gms, (page, screen, column) ->
        Screens.choose(page, screen, column, accounts, google.hostedDomain(), account -> {
          page.close();
          accounts.authorize(account);
          accounts.answered(asked, "ok " + account.email() + IdToken.mark(account));
          respond(gms, callback, TYPE_ID_TOKEN, googleData(account, google));
        }), () -> {
          accounts.answered(asked, "canceled");
          answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, CANCELED));
        });
    // A cancelled request is not answered.
    cancelled.setOnCancelListener(() -> gms.onMain(close));
  }

  private static Passkeys.Caller caller(String origin, Bundle data) {
    return new Passkeys.Caller(origin,
        origin == null ? null : data.getByteArray(ANDROIDX_KEY + "CLIENT_DATA_HASH"));
  }

  /**
   * --google-account oauth: signs in in the browser for the first Google option from {@code from} on that may have a
   * credential. why: what an earlier one lacked.
   */
  private static void browse(Gms gms, List<CredentialOption> options, int from, Accounts.Outcome outcome, String asked,
      String why, IGetCredentialCallback callback, CancellationSignal cancelled) {
    Accounts accounts = Accounts.of(gms);
    for (int i = from; i < options.size(); i++) {
      String type = options.get(i).getType();
      if (!type.equals(TYPE_ID_TOKEN) && !type.equals(TYPE_SIWG)) continue;
      GoogleRequest google = GoogleRequest.of(options.get(i).getCredentialRetrievalData());
      if (google.onlyAuthorized() && !accounts.anyAuthorized()) {
        why = " (no account has signed in to this app)";
        continue;
      }
      int rest = i + 1;
      accounts.google(outcome, new GoogleOAuth.Ask(google.audience(), google.nonce(), google.hostedDomain(), null),
          signedIn -> give(gms, options, rest, outcome, signedIn, google, asked, callback, cancelled));
      return;
    }
    accounts.answered(asked, "no credential" + why);
    answer(gms, () -> callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available"));
  }

  /** What the Google sign-in of a request's option came to. outcome: the request's own, for the options after it. */
  private static void give(Gms gms, List<CredentialOption> options, int rest, Accounts.Outcome outcome,
      Accounts.Outcome signedIn, GoogleRequest google, String asked, IGetCredentialCallback callback,
      CancellationSignal cancelled) {
    if (cancelled.isCanceled()) return;
    Accounts accounts = Accounts.of(gms);
    if (signedIn.kind() == Accounts.Kind.CANCEL) {
      accounts.answered(asked, "canceled (" + signedIn.why() + ")");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, CANCELED));
      return;
    }
    if (signedIn.kind() == Accounts.Kind.ERROR) {
      String message = "error " + signedIn.code() + ": " + signedIn.why();
      accounts.answered(asked, message);
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, message));
      return;
    }
    Accounts.Account account = signedIn.account();
    String refusal = Accounts.domainRefusal(account, google.hostedDomain());
    if (refusal == null && google.onlyAuthorized() && !accounts.isAuthorized(account)) {
      refusal = account.email() + " has not signed in to this app";
    }
    if (refusal != null) {
      browse(gms, options, rest, outcome, asked, " (" + refusal + ")", callback, cancelled);
      return;
    }
    accounts.authorize(account);
    accounts.answered(asked, "ok " + account.email() + IdToken.mark(account));
    respond(gms, callback, TYPE_ID_TOKEN, googleData(account, google));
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
    if (account.photo() != null) data.putParcelable(KEY + "PROFILE_PICTURE_URI", Uri.parse(account.photo()));
    return data;
  }

  /** Returns what the app's CancellationSignal reaches, or null when the answer is already on its way. */
  private ICancellationSignal create(Gms gms, CreateCredentialRequest request, ICreateCredentialCallback callback) {
    Bundle data = request.getCredentialData();
    String type = request.getType();
    String id = data.getString(ANDROIDX_KEY + "ID");
    String password = data.getString(ANDROIDX_KEY + "PASSWORD");
    String json = data.getString(ANDROIDX_KEY + "REQUEST_JSON", "");
    String asked;
    switch (type) {
      case TYPE_PASSWORD -> {
        asked = "credential-manager create password id=" + id;
        if (id == null || password == null) {
          answer(gms, () -> callback.onError(CreateCredentialException.TYPE_UNKNOWN, "no ID or password to save"));
          return null;
        }
      }
      case TYPE_PASSKEY -> asked = "credential-manager create passkey rpId=" + Passkeys.rpId(json);
      default -> {
        answer(gms, () -> callback.onError(CreateCredentialException.TYPE_NO_CREATE_OPTIONS,
            "apksim saves only passwords and passkeys"));
        return null;
      }
    }
    Accounts accounts = Accounts.of(gms);
    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      canceled(gms, callback, asked);
      return null;
    }
    if (outcome.kind() == Accounts.Kind.ERROR) {
      String message = "error " + outcome.code() + " (gms signin next error)";
      accounts.answered(asked, message);
      answer(gms, () -> callback.onError(CreateCredentialException.TYPE_UNKNOWN, message));
      return null;
    }
    ICancellationSignal transport = CancellationSignal.createTransport();
    CancellationSignal cancelled = CancellationSignal.fromTransport(transport);
    if (type.equals(TYPE_PASSWORD)) {
      save(gms, outcome, "Save password?", id + " (password)", () -> {
        Passwords.of(gms).add(id, password, null);
        accounts.answered(asked, "saved");
        answer(gms, () -> callback.onResponse(new CreateCredentialResponse(new Bundle())));
      }, callback, asked, cancelled);
      return transport;
    }
    Passkeys.Caller caller = caller(request.getOrigin(), data);
    AssetLinks.of(gms).run(() -> {
      try {
        Passkeys.Registration registration = Passkeys.of(gms).registration(json, caller);
        save(gms, outcome, "Save your passkey?", registration.label(), () -> {
          try {
            Bundle made = new Bundle();
            made.putString(ANDROIDX_KEY + "REGISTRATION_RESPONSE_JSON", registration.create());
            accounts.answered(asked, "created");
            answer(gms, () -> callback.onResponse(new CreateCredentialResponse(made)));
          } catch (Passkeys.Refused e) {
            refused(gms, e, callback, asked);
          } catch (GeneralSecurityException e) {
            failed(gms, e, callback, asked);
          }
        }, callback, asked, cancelled);
      } catch (Passkeys.Refused e) {
        refused(gms, e, callback, asked);
      } catch (GeneralSecurityException e) {
        failed(gms, e, callback, asked);
      }
    }, e -> answer(gms, () -> callback.onError(CreateCredentialException.TYPE_UNKNOWN, e.toString())));
    return transport;
  }

  /** Saves at once after `gms signin next ok`, else once the user agrees on the sheet over the app. */
  private static void save(Gms gms, Accounts.Outcome outcome, String title, String label, Runnable save,
      ICreateCredentialCallback callback, String asked, CancellationSignal cancelled) {
    if (cancelled.isCanceled()) return;  // while the site was asked: nothing is saved
    if (outcome.preset()) {
      save.run();
      return;
    }
    gms.onMain(() -> {
      if (cancelled.isCanceled()) return;
      Accounts.of(gms).answered(asked, "save sheet");
      Runnable close = Screens.show(gms, Screens.save(title, label, page -> {
        page.close();
        save.run();
      }), () -> canceled(gms, callback, asked));
      // A cancelled request is not answered.
      cancelled.setOnCancelListener(() -> gms.onMain(close));
    });
  }

  private static void canceled(Gms gms, ICreateCredentialCallback callback, String asked) {
    Accounts.of(gms).answered(asked, "canceled");
    answer(gms, () -> callback.onError(CreateCredentialException.TYPE_USER_CANCELED, CANCELED));
  }

  private static void refused(Gms gms, Passkeys.Refused e, ICreateCredentialCallback callback, String asked) {
    Accounts.of(gms).answered(asked, e.getMessage());
    if (e.canceled) answer(gms, () -> callback.onError(CreateCredentialException.TYPE_USER_CANCELED, CANCELED));
    else answer(gms, () -> callback.onError(CREATE_DOM_ERROR + e.domError, e.getMessage()));
  }

  private static void failed(Gms gms, GeneralSecurityException e, ICreateCredentialCallback callback, String asked) {
    Accounts.of(gms).answered(asked, "failed: " + e);
    answer(gms, () -> callback.onError(CreateCredentialException.TYPE_UNKNOWN, e.toString()));
  }
}
