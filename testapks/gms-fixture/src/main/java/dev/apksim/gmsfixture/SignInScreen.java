package dev.apksim.gmsfixture;

import android.content.Intent;
import android.os.CancellationSignal;
import android.util.Base64;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CredentialOption;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.GetCredentialException;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInClient;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.ApiException;
import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google sign-in both ways: Credential Manager, and the old GoogleSignIn intent and its client's calls. The server
 * client ID is fake.
 */
final class SignInScreen extends Screen {
  private static final String CLIENT_ID = "000000000000-gmsfixture-fake.apps.googleusercontent.com";
  private static final String NONCE = "gms-fixture-nonce";
  private static final String DOMAIN = "corp.example";
  private static final int LEGACY = 4;

  private final CancellationSignal cancel = new CancellationSignal();

  SignInScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("Credential Manager", () -> credential("signin.credential", googleId(false, null)));
    activity.button("Authorized accounts", () -> credential("signin.authorized", googleId(true, null)));
    activity.button("Nonce", () -> credential("signin.nonce", googleId(false, NONCE)));
    activity.button("Sign in with Google", () -> credential("signin.button",
        new GetSignInWithGoogleOption.Builder(CLIENT_ID).setNonce(NONCE).setHostedDomainFilter(DOMAIN).build()));
    activity.button("GoogleSignIn", () -> legacy(options()));
    activity.button("Domain GoogleSignIn",
        () -> legacy(options().setHostedDomain(DOMAIN).setAccountName("someone@" + DOMAIN)));
    activity.button("Silent sign-in", () -> client().silentSignIn().addOnCompleteListener(task -> {
      if (task.isSuccessful()) Report.line("signin.silent", "ok email=" + task.getResult().getEmail());
      else Report.failure("signin.silent", task.getException());
    }));
    activity.button("Sign out", () -> client().signOut().addOnCompleteListener(task -> {
      GoogleSignInAccount last = GoogleSignIn.getLastSignedInAccount(activity);
      if (task.isSuccessful()) Report.line("signin.signout", "ok last=" + (last == null ? "none" : last.getEmail()));
      else Report.failure("signin.signout", task.getException());
    }));
    activity.button("Revoke access", () -> client().revokeAccess().addOnCompleteListener(task -> {
      if (task.isSuccessful()) Report.line("signin.revoke", "ok");
      else Report.failure("signin.revoke", task.getException());
    }));
  }

  private static GetGoogleIdOption googleId(boolean onlyAuthorized, String nonce) {
    GetGoogleIdOption.Builder builder = new GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(onlyAuthorized)
        .setServerClientId(CLIENT_ID);
    if (nonce != null) builder.setNonce(nonce);
    return builder.build();
  }

  private static GoogleSignInOptions.Builder options() {
    return new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
        .requestEmail()
        .requestIdToken(CLIENT_ID);
  }

  private GoogleSignInClient client() {
    return GoogleSignIn.getClient(activity, options().build());
  }

  /** Logs item "ok id=EMAIL", with " nonce=VALUE" when the ID token has one. */
  private void credential(String item, CredentialOption option) {
    try {
      GetCredentialRequest request = new GetCredentialRequest.Builder().addCredentialOption(option).build();
      CredentialManager.create(activity).getCredentialAsync(activity, request, cancel, activity.getMainExecutor(),
          new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
            @Override
            public void onResult(GetCredentialResponse response) {
              Credential credential = response.getCredential();
              if (credential instanceof CustomCredential && credential.getType()
                  .equals(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)) {
                try {
                  GoogleIdTokenCredential id = GoogleIdTokenCredential.createFrom(credential.getData());
                  Report.line(item, "ok id=" + id.getId() + nonce(id.getIdToken()));
                } catch (RuntimeException | JSONException e) {
                  Report.failure(item, e);
                }
              } else {
                Report.line(item, "unexpected type=" + credential.getType());
              }
            }

            @Override
            public void onError(GetCredentialException e) {
              Report.line(item, "failure " + e.getClass().getName() + " type=" + e.getType() + ": "
                  + e.getErrorMessage());
            }
          });
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private static String nonce(String idToken) throws JSONException {
    byte[] payload = Base64.decode(idToken.split("\\.")[1], Base64.URL_SAFE);
    String nonce = new JSONObject(new String(payload, StandardCharsets.UTF_8)).optString("nonce");
    return nonce.isEmpty() ? "" : " nonce=" + nonce;
  }

  private void legacy(GoogleSignInOptions.Builder options) {
    try {
      activity.startActivityForResult(GoogleSignIn.getClient(activity, options.build()).getSignInIntent(), LEGACY);
    } catch (RuntimeException e) {
      Report.failure("signin.legacy", e);
    }
  }

  @Override
  void onResult(int requestCode, int resultCode, Intent data) {
    if (requestCode != LEGACY) return;
    try {
      Report.line("signin.legacy", "ok resultCode=" + resultCode + " email="
          + GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class).getEmail());
    } catch (ApiException | RuntimeException e) {
      Report.line("signin.legacy", "failure resultCode=" + resultCode + " " + Report.describe(e));
    }
  }

  @Override
  void close() {
    cancel.cancel();
  }
}
