package dev.apksim.gms.signin;

import android.credentials.CreateCredentialException;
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
import java.util.List;

/**
 * The framework's "credential" service (android.credentials.ICredentialManager), which androidx.credentials asks first
 * on API 34+ and whose provider is Play services on a device. It answers Sign in with Google requests
 * (GetGoogleIdOption, GetSignInWithGoogleOption) from the simulated account; passwords, passkeys and every other
 * option find no credential, and nothing can be created.
 */
public final class CredentialService implements GmsSystemService {
  private static final String DESCRIPTOR = "android.credentials.ICredentialManager";
  /** googleid's names (com.google.android.libraries.identity.googleid), as the app's library puts them in Bundles. */
  private static final String GOOGLEID = "com.google.android.libraries.identity.googleid.";
  private static final String TYPE_ID_TOKEN = GOOGLEID + "TYPE_GOOGLE_ID_TOKEN_CREDENTIAL";
  private static final String TYPE_SIWG = GOOGLEID + "TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL";
  private static final String KEY = GOOGLEID + "BUNDLE_KEY_";
  /** GetSignInWithGoogleOption's own keys. */
  private static final String SIWG_KEY = GOOGLEID + "siwg.BUNDLE_KEY_";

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
          return null;  // no cancellation signal: the answer is already on its way
        case "executePrepareGetCredential":
          IPrepareGetCredentialCallback prepare = (IPrepareGetCredentialCallback) args[1];
          answer(gms, () -> prepare.onError(GetCredentialException.TYPE_UNKNOWN,
              "prepareGetCredential is not simulated"));
          return null;
        case "executeCreateCredential":
          ICreateCredentialCallback create = (ICreateCredentialCallback) args[1];
          answer(gms, () -> create.onError(CreateCredentialException.TYPE_NO_CREATE_OPTIONS,
              "apksim saves no passwords or passkeys"));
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
    Bundle google = null;
    for (CredentialOption option : request.getCredentialOptions()) {
      if (option.getType().equals(TYPE_ID_TOKEN) || option.getType().equals(TYPE_SIWG)) {
        google = option.getCredentialRetrievalData();
        break;
      }
    }
    if (google == null) {
      String types = request.getCredentialOptions().stream().map(CredentialOption::getType).toList().toString();
      accounts.answered("credential-manager " + types, "no credential (only Sign in with Google is simulated)");
      answer(gms, () -> callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available"));
      return;
    }

    String audience = google.getString(KEY + "SERVER_CLIENT_ID", google.getString(SIWG_KEY + "SERVER_CLIENT_ID"));
    String nonce = google.getString(KEY + "NONCE", google.getString(SIWG_KEY + "NONCE"));
    boolean onlyAuthorized = google.getBoolean(KEY + "FILTER_BY_AUTHORIZED_ACCOUNTS", false);
    String domain = google.getString(KEY + "HOSTED_DOMAIN_FILTER", google.getString(SIWG_KEY + "HOSTED_DOMAIN_FILTER"));
    String asked = "credential-manager serverClientId=" + audience + " nonce=" + nonce
        + " filterByAuthorizedAccounts=" + onlyAuthorized
        + (domain == null ? "" : " hostedDomain=" + domain + " (ignored)");

    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.OK && onlyAuthorized && !accounts.isAuthorized(outcome.account())) {
      outcome = new Accounts.Outcome(Accounts.Kind.NO_ACCOUNT, null, 0);
    }
    switch (outcome.kind()) {
      case OK -> {
        Accounts.Account account = outcome.account();
        accounts.authorize(account);
        Bundle data = new Bundle();
        data.putString(KEY + "ID", account.email());
        data.putString(KEY + "ID_TOKEN", IdToken.make(account, audience, nonce, IdToken.now()));
        data.putString(KEY + "DISPLAY_NAME", account.name());
        data.putString(KEY + "GIVEN_NAME", account.givenName());
        data.putString(KEY + "FAMILY_NAME", account.familyName());
        accounts.answered(asked, "ok " + account.email() + IdToken.MARK);
        answer(gms, () -> callback.onResponse(new GetCredentialResponse(new Credential(TYPE_ID_TOKEN, data))));
      }
      case NO_ACCOUNT -> {
        accounts.answered(asked, "no credential");
        answer(gms, () -> callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available"));
      }
      case CANCEL -> {
        accounts.answered(asked, "canceled");
        answer(gms, () -> callback.onError(GetCredentialException.TYPE_USER_CANCELED, "The user canceled the sign-in"));
      }
      case ERROR -> {
        String message = "error " + outcome.code() + " (gms signin next error)";
        accounts.answered(asked, message);
        answer(gms, () -> callback.onError(GetCredentialException.TYPE_UNKNOWN, message));
      }
    }
  }
}
