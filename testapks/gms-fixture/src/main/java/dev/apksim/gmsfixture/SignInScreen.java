package dev.apksim.gmsfixture;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.CancellationSignal;
import android.util.Base64;
import androidx.credentials.CreateCredentialRequest;
import androidx.credentials.CreateCredentialResponse;
import androidx.credentials.CreatePasswordRequest;
import androidx.credentials.CreatePublicKeyCredentialRequest;
import androidx.credentials.CreatePublicKeyCredentialResponse;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CredentialOption;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.GetPasswordOption;
import androidx.credentials.GetPublicKeyCredentialOption;
import androidx.credentials.PasswordCredential;
import androidx.credentials.PublicKeyCredential;
import androidx.credentials.exceptions.CreateCredentialException;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google sign-in both ways: Credential Manager, and the old GoogleSignIn intent and its client's calls. The server
 * client ID is fake unless the link names one (gmsfixture://signin?serverClientId=..., for a real sign-in with
 * --google-account oauth). gmsfixture://signin/keys has Credential Manager's passwords and passkeys instead.
 */
final class SignInScreen extends Screen {
  static final String CLIENT_ID = "000000000000-gmsfixture-fake.apps.googleusercontent.com";
  private static final String NONCE = "gms-fixture-nonce";
  private static final String DOMAIN = "corp.example";
  private static final int LEGACY = 4;
  private static final String USER = "fixture-user";
  private static final String PASSWORD = "fixture-password";
  /** The passkeys' relying party, and the challenges its "server" sends. */
  static final String RP_ID = "gmsfixture.example";
  private static final String REGISTER_CHALLENGE = "gms-fixture-register";
  static final String SIGN_IN_CHALLENGE = "gms-fixture-sign-in";

  private final CancellationSignal cancel = new CancellationSignal();
  private String clientId = CLIENT_ID;
  /** The credential ID of the passkey last made on this screen. */
  private String passkey = "bm9uZQ";

  SignInScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    Uri link = activity.getIntent().getData();
    if (link != null && "/keys".equals(link.getPath())) {
      keys();
      return;
    }
    String given = link == null ? null : link.getQueryParameter("serverClientId");
    if (given != null) clientId = given;
    activity.button("Credential Manager", () -> credential("signin.credential", googleId(false, null)));
    activity.button("Authorized accounts", () -> credential("signin.authorized", googleId(true, null)));
    activity.button("Nonce", () -> credential("signin.nonce", googleId(false, NONCE)));
    activity.columns = 2;
    activity.button("Google button", () -> credential("signin.siwg",
        new GetSignInWithGoogleOption.Builder(CLIENT_ID).setNonce(NONCE).build()));
    activity.button("Sign in with Google", () -> credential("signin.button",
        new GetSignInWithGoogleOption.Builder(clientId).setNonce(NONCE).setHostedDomainFilter(DOMAIN).build()));
    activity.button("Hosted domain", () -> credential("signin.domain", new GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(false)
        .setServerClientId(clientId)
        .setHostedDomainFilter(DOMAIN)
        .build()));
    activity.button("GoogleSignIn", () -> legacy(options()));
    activity.button("Hosted GoogleSignIn", () -> legacy(options().setHostedDomain(DOMAIN)));
    activity.button("Domain GoogleSignIn",
        () -> legacy(options().setHostedDomain(DOMAIN).setAccountName("someone@" + DOMAIN)));
    activity.button("Silent sign-in", () -> client().silentSignIn().addOnCompleteListener(task -> {
      if (task.isSuccessful()) Report.line("signin.silent", "ok email=" + email(task.getResult()));
      else Report.failure("signin.silent", task.getException());
    }));
    activity.button("Sign out", () -> client().signOut().addOnCompleteListener(task -> {
      GoogleSignInAccount last = GoogleSignIn.getLastSignedInAccount(activity);
      if (task.isSuccessful()) Report.line("signin.signout", "ok last=" + (last == null ? "none" : email(last)));
      else Report.failure("signin.signout", task.getException());
    }));
    activity.button("Revoke access", () -> client().revokeAccess().addOnCompleteListener(task -> {
      if (task.isSuccessful()) Report.line("signin.revoke", "ok");
      else Report.failure("signin.revoke", task.getException());
    }));
    activity.button("Print ID token", () -> credential("signin.token", googleId(false, NONCE)));
  }

  private void keys() {
    activity.columns = 2;
    activity.button("Save password",
        () -> create("signin.save", new CreatePasswordRequest(USER, PASSWORD)));
    activity.button("Get password", () -> credential("signin.password", new GetPasswordOption()));
    activity.button("Get password itself",
        () -> credential("signin.auto", new GetPasswordOption(Collections.emptySet(), true)));
    activity.button("Get saved", () -> credential("signin.saved", new GetPasswordOption(),
        new GetPublicKeyCredentialOption("{\"rpId\":\"" + RP_ID + "\",\"challenge\":\""
            + base64Url(SIGN_IN_CHALLENGE) + "\"}"), googleId(false, null)));
    activity.button("Create passkey", () -> createPasskey("signin.register", null));
    activity.button("Create passkey again", () -> createPasskey("signin.again", passkey));
    activity.button("Get passkey", () -> getPasskey("signin.passkey", RP_ID, null));
    activity.button("Unknown passkey", () -> getPasskey("signin.unknown", RP_ID, "bm9uZQ"));
    activity.button("Other site passkey", () -> getPasskey("signin.other", "other.example", null));
  }

  /** excluded: a credential ID the server says it has already, or null. */
  private void createPasskey(String item, String excluded) {
    try {
      String request = "{\"rp\":{\"id\":\"" + RP_ID + "\",\"name\":\"GMS fixture\"},"
          + "\"user\":{\"id\":\"" + base64Url(USER) + "\",\"name\":\"" + USER + "\","
          + "\"displayName\":\"Fixture User\"},"
          + "\"challenge\":\"" + base64Url(REGISTER_CHALLENGE) + "\","
          + "\"pubKeyCredParams\":[{\"type\":\"public-key\",\"alg\":-7},{\"type\":\"public-key\",\"alg\":-257}]"
          + (excluded == null ? "" : ",\"excludeCredentials\":[{\"type\":\"public-key\",\"id\":\"" + excluded + "\"}]")
          + "}";
      create(item, new CreatePublicKeyCredentialRequest(request));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  /** allowed: the one credential ID the server takes, or null for any. */
  private void getPasskey(String item, String rpId, String allowed) {
    try {
      String request = "{\"rpId\":\"" + rpId + "\",\"challenge\":\"" + base64Url(SIGN_IN_CHALLENGE) + "\""
          + (allowed == null ? "" : ",\"allowCredentials\":[{\"type\":\"public-key\",\"id\":\"" + allowed + "\"}]")
          + "}";
      credential(item, new GetPublicKeyCredentialOption(request));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  /** Logs item "ok type=TYPE", or for a passkey "ok origin=ORIGIN json=RESPONSE". */
  private void create(String item, CreateCredentialRequest request) {
    try {
      CredentialManager.create(activity).createCredentialAsync(activity, request, cancel, activity.getMainExecutor(),
          new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
            @Override
            public void onResult(CreateCredentialResponse response) {
              if (!(response instanceof CreatePublicKeyCredentialResponse)) {
                Report.line(item, "ok type=" + response.getType());
                return;
              }
              try {
                String json = ((CreatePublicKeyCredentialResponse) response).getRegistrationResponseJson();
                passkey = new JSONObject(json).getString("id");
                Report.line(item, "ok origin=" + origin() + " json=" + Report.secret(activity, item + ".json", json));
              } catch (JSONException | PackageManager.NameNotFoundException | NoSuchAlgorithmException e) {
                Report.failure(item, e);
              }
            }

            @Override
            public void onError(CreateCredentialException e) {
              Report.line(item, "failure " + e.getClass().getName() + " type=" + e.getType() + ": "
                  + e.getErrorMessage());
            }
          });
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  /** The WebAuthn origin a relying party expects of this app: its signing certificate's SHA-256. */
  private String origin() throws PackageManager.NameNotFoundException, NoSuchAlgorithmException {
    Signature signer = activity.getPackageManager()
        .getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
        .signingInfo.getApkContentsSigners()[0];
    return "android:apk-key-hash:" + base64Url(MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()));
  }

  static String base64Url(String text) {
    return base64Url(text.getBytes(StandardCharsets.UTF_8));
  }

  static String base64Url(byte[] bytes) {
    return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
  }

  private GetGoogleIdOption googleId(boolean onlyAuthorized, String nonce) {
    GetGoogleIdOption.Builder builder = new GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(onlyAuthorized)
        .setServerClientId(clientId);
    if (nonce != null) builder.setNonce(nonce);
    return builder.build();
  }

  private GoogleSignInOptions.Builder options() {
    return new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
        .requestEmail()
        .requestIdToken(clientId);
  }

  private GoogleSignInClient client() {
    return GoogleSignIn.getClient(activity, options().build());
  }

  /**
   * Logs item "ok id=EMAIL", with " nonce=VALUE" when the ID token has one; a password "ok id=ID password=PASSWORD", a
   * passkey "ok json=RESPONSE".
   */
  private void credential(String item, CredentialOption... options) {
    try {
      GetCredentialRequest.Builder builder = new GetCredentialRequest.Builder();
      for (CredentialOption option : options) builder.addCredentialOption(option);
      GetCredentialRequest request = builder.build();
      CredentialManager.create(activity).getCredentialAsync(activity, request, cancel, activity.getMainExecutor(),
          new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
            @Override
            public void onResult(GetCredentialResponse response) {
              Credential credential = response.getCredential();
              if (credential instanceof PasswordCredential) {
                PasswordCredential password = (PasswordCredential) credential;
                Report.line(item, "ok id=" + Report.secret(activity, item + ".id", password.getId())
                    + " password=" + Report.secret(activity, item + ".password", password.getPassword()));
              } else if (credential instanceof PublicKeyCredential) {
                Report.line(item, "ok json="
                    + Report.secret(activity, item + ".json", ((PublicKeyCredential) credential).getAuthenticationResponseJson()));
              } else if (credential instanceof CustomCredential && credential.getType()
                  .equals(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)) {
                try {
                  GoogleIdTokenCredential id = GoogleIdTokenCredential.createFrom(credential.getData());
                  Report.line(item, "ok id=" + Report.secret(activity, item + ".id", id.getId()) + nonce(id.getIdToken())
                      + (id.getProfilePictureUri() == null ? ""
                          : " photo=" + Report.secret(activity, item + ".photo", id.getProfilePictureUri().toString()))
                      + (item.equals("signin.token") || Report.secretsToFiles
                          ? " token=" + Report.secret(activity, item + ".idtoken", id.getIdToken()) : ""));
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

  private String email(GoogleSignInAccount account) {
    return Report.secret(activity, "signin.email", account.getEmail());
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
      GoogleSignInAccount account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
      Report.line("signin.legacy", "ok resultCode=" + resultCode + " email=" + email(account)
          + (Report.secretsToFiles
              ? " token=" + Report.secret(activity, "signin.legacy.idtoken", account.getIdToken()) : ""));
    } catch (ApiException | RuntimeException e) {
      Report.line("signin.legacy", "failure resultCode=" + resultCode + " " + Report.describe(e));
    }
  }

  @Override
  void close() {
    cancel.cancel();
  }
}
