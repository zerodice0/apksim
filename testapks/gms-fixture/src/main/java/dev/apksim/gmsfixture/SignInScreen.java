package dev.apksim.gmsfixture;

import android.content.Intent;
import android.os.CancellationSignal;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.GetCredentialException;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.ApiException;
import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;

/** Google sign-in both ways: Credential Manager, and the old GoogleSignIn intent. The server client ID is fake. */
final class SignInScreen extends Screen {
  private static final String CLIENT_ID = "000000000000-gmsfixture-fake.apps.googleusercontent.com";
  private static final int LEGACY = 4;

  private final CancellationSignal cancel = new CancellationSignal();

  SignInScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("Credential Manager", this::credential);
    activity.button("GoogleSignIn", this::legacy);
  }

  private void credential() {
    try {
      GetCredentialRequest request = new GetCredentialRequest.Builder()
          .addCredentialOption(new GetGoogleIdOption.Builder()
              .setFilterByAuthorizedAccounts(false)
              .setServerClientId(CLIENT_ID)
              .build())
          .build();
      CredentialManager.create(activity).getCredentialAsync(activity, request, cancel, activity.getMainExecutor(),
          new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
            @Override
            public void onResult(GetCredentialResponse response) {
              Credential credential = response.getCredential();
              if (credential instanceof CustomCredential && credential.getType()
                  .equals(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)) {
                try {
                  GoogleIdTokenCredential id = GoogleIdTokenCredential.createFrom(credential.getData());
                  Report.line("signin.credential", "ok id=" + id.getId());
                } catch (RuntimeException e) {
                  Report.failure("signin.credential", e);
                }
              } else {
                Report.line("signin.credential", "unexpected type=" + credential.getType());
              }
            }

            @Override
            public void onError(GetCredentialException e) {
              Report.line("signin.credential", "failure " + e.getClass().getName() + " type=" + e.getType() + ": "
                  + e.getErrorMessage());
            }
          });
    } catch (RuntimeException e) {
      Report.failure("signin.credential", e);
    }
  }

  private void legacy() {
    try {
      GoogleSignInOptions options = new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
          .requestEmail()
          .requestIdToken(CLIENT_ID)
          .build();
      activity.startActivityForResult(GoogleSignIn.getClient(activity, options).getSignInIntent(), LEGACY);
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
