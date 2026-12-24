package dev.apksim.gmsfixture;

import android.net.Uri;
import android.os.CancellationSignal;
import android.util.Base64;
import androidx.credentials.CreateCredentialResponse;
import androidx.credentials.CreatePublicKeyCredentialRequest;
import androidx.credentials.CreatePublicKeyCredentialResponse;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.GetPublicKeyCredentialOption;
import androidx.credentials.PublicKeyCredential;
import androidx.credentials.exceptions.CreateCredentialException;
import androidx.credentials.exceptions.GetCredentialException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * gmsfixture://signin/webauthn?create=JSON&get=JSON: the link's WebAuthn requests, sent as they are, so that a check
 * names every option. The browser buttons ask for the link's origin, "with hash" signing over the SHA-256 of the link's
 * clientData instead of the provider's clientDataJSON.
 * "Create and cancel" cancels the request as soon as it is made.
 * Results: "webauthn.create ok json=…" and "webauthn.get ok json=…".
 */
final class PasskeyScreen extends Screen {
  private final CancellationSignal cancel = new CancellationSignal();

  PasskeyScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("Create", () -> create(null, null, cancel));
    activity.button("Create and cancel", () -> {
      CancellationSignal once = new CancellationSignal();
      create(null, null, once);
      once.cancel();
    });
    activity.button("Get", () -> get(null, null));
    activity.button("Create as browser", () -> create(query("origin"), null, cancel));
    activity.button("Get as browser", () -> get(query("origin"), null));
    activity.button("Get as browser with hash", () -> get(query("origin"), hash()));
  }

  private String query(String name) {
    Uri link = activity.getIntent().getData();
    return link.getQueryParameter(name);
  }

  private byte[] hash() {
    try {
      return MessageDigest.getInstance("SHA-256").digest(query("clientData").getBytes("UTF-8"));
    } catch (NoSuchAlgorithmException | java.io.UnsupportedEncodingException e) {
      throw new IllegalStateException(e);
    }
  }

  private void create(String origin, byte[] clientDataHash, CancellationSignal signal) {
    try {
      String json = query("create");
      CreatePublicKeyCredentialRequest request = origin == null ? new CreatePublicKeyCredentialRequest(json)
          : new CreatePublicKeyCredentialRequest(json, clientDataHash, false, origin);
      CredentialManager.create(activity).createCredentialAsync(activity, request, signal, activity.getMainExecutor(),
          new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
            @Override
            public void onResult(CreateCredentialResponse response) {
              String answer = ((CreatePublicKeyCredentialResponse) response).getRegistrationResponseJson();
              Report.line("webauthn.create", "ok json=" + answer);
            }

            @Override
            public void onError(CreateCredentialException e) {
              Report.line("webauthn.create", "failure type=" + e.getType() + ": " + e.getErrorMessage());
            }
          });
    } catch (RuntimeException e) {
      Report.failure("webauthn.create", e);
    }
  }

  private void get(String origin, byte[] clientDataHash) {
    try {
      GetCredentialRequest.Builder request = new GetCredentialRequest.Builder()
          .addCredentialOption(new GetPublicKeyCredentialOption(query("get"), clientDataHash));
      if (origin != null) request.setOrigin(origin);
      CredentialManager.create(activity).getCredentialAsync(activity, request.build(), cancel,
          activity.getMainExecutor(), new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
            @Override
            public void onResult(GetCredentialResponse response) {
              PublicKeyCredential credential = (PublicKeyCredential) response.getCredential();
              Report.line("webauthn.get", "ok json=" + credential.getAuthenticationResponseJson());
            }

            @Override
            public void onError(GetCredentialException e) {
              Report.line("webauthn.get", "failure type=" + e.getType() + ": " + e.getErrorMessage());
            }
          });
    } catch (RuntimeException e) {
      Report.failure("webauthn.get", e);
    }
  }

  @Override
  void close() {
    cancel.cancel();
  }
}
