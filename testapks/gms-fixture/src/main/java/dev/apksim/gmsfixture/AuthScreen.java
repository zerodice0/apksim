package dev.apksim.gmsfixture;

import android.accounts.Account;
import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.UserRecoverableAuthException;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.BeginSignInRequest;
import com.google.android.gms.auth.api.identity.ClearTokenRequest;
import com.google.android.gms.auth.api.identity.GetPhoneNumberHintIntentRequest;
import com.google.android.gms.auth.api.identity.GetSignInIntentRequest;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.auth.api.identity.RevokeAccessRequest;
import com.google.android.gms.auth.api.identity.SaveAccountLinkingTokenRequest;
import com.google.android.gms.auth.api.identity.SavePasswordRequest;
import com.google.android.gms.auth.api.identity.SignInPassword;
import com.google.android.gms.auth.api.identity.SignInCredential;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * gmsfixture://signin/auth: One Tap, the sign-in and phone number hint intents, saving a password, the authorization
 * API, a server auth code from GoogleSignIn and GoogleAuthUtil. GoogleAuthUtil names the account tester@example.com.
 * The authorization API, the server auth code and GoogleAuthUtil take the link's serverClientId and account (for
 * --google-account oauth), and "Authorize" names no client ID, as an app that only calls Google's APIs itself.
 * "Watch lifecycle" logs what the Application's ActivityLifecycleCallbacks hear. The server client ID is SignInScreen's
 * unless the link names one (?serverClientId=...).
 */
final class AuthScreen extends Screen {
  private static final String CLIENT_ID = SignInScreen.CLIENT_ID;
  private static final String DRIVE = "https://www.googleapis.com/auth/drive.file";
  private static final String EMAIL = "tester@example.com";
  private static final int ONE_TAP = 1;
  private static final int AUTHORIZE = 2;
  private static final int SERVER_CODE = 3;
  private static final int RECOVER = 4;
  private static final int SIGN_IN_INTENT = 5;
  private static final int PHONE = 6;
  private static final int SAVE_PASSWORD = 7;
  private static final int LINK = 8;
  private static final int PLAIN = 9;

  /** What the screen's result is for; static, as a rotation while the screen is up makes a new AuthScreen. */
  private static String oneTap;
  private static String authorization;
  private String accessToken;
  private String utilToken;
  private String utilScope;
  private String clientId = CLIENT_ID;
  private String email = EMAIL;

  AuthScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    Uri link = activity.getIntent().getData();
    if (link != null && link.getQueryParameter("serverClientId") != null) {
      clientId = link.getQueryParameter("serverClientId");
    }
    if (link != null && link.getQueryParameter("account") != null) email = link.getQueryParameter("account");
    activity.columns = 2;
    activity.button("One Tap", () -> oneTap("onetap.all", google(false), password(), passkeys()));
    activity.button("One Tap Google", () -> oneTap("onetap.google", google(false), null, null));
    activity.button("One Tap authorized", () -> oneTap("onetap.authorized", google(true), null, null));
    activity.button("One Tap password", () -> oneTap("onetap.password", null, password(), null));
    activity.button("One Tap password itself", () -> begin("onetap.auto", BeginSignInRequest.builder()
        .setPasswordRequestOptions(password()).setAutoSelectEnabled(true).build()));
    activity.button("One Tap passkey", () -> oneTap("onetap.passkey", null, null, passkeys()));
    activity.button("One Tap old passkey", this::oldPasskey);
    activity.button("One Tap sign out", () -> Identity.getSignInClient(activity).signOut().addOnCompleteListener(task -> {
      if (task.isSuccessful()) Report.line("onetap.signout", "ok");
      else Report.failure("onetap.signout", task.getException());
    }));
    activity.button("Sign-in intent", () -> Identity.getSignInClient(activity)
        .getSignInIntent(GetSignInIntentRequest.builder().setServerClientId(clientId).setNonce("intent-nonce").build())
        .addOnCompleteListener(task -> {
          if (task.isSuccessful()) send("intent.signin", task.getResult().getIntentSender(), SIGN_IN_INTENT);
          else Report.failure("intent.signin", task.getException());
        }));
    activity.button("Phone hint", () -> Identity.getSignInClient(activity)
        .getPhoneNumberHintIntent(GetPhoneNumberHintIntentRequest.builder().build())
        .addOnCompleteListener(task -> {
          if (task.isSuccessful()) send("intent.phone", task.getResult().getIntentSender(), PHONE);
          else Report.failure("intent.phone", task.getException());
        }));
    activity.button("Identity save password", () -> Identity.getCredentialSavingClient(activity)
        .savePassword(SavePasswordRequest.builder()
            .setSignInPassword(new SignInPassword("identity-user", "identity-password")).build())
        .addOnCompleteListener(task -> {
          if (task.isSuccessful()) {
            send("save.password", task.getResult().getPendingIntent().getIntentSender(), SAVE_PASSWORD);
          } else {
            Report.failure("save.password", task.getException());
          }
        }));
    activity.button("Watch lifecycle", this::watchLifecycle);
    activity.button("Link account", this::link);
    activity.button("List activities", this::listActivities);
    activity.button("Authorize", () -> authorize("auth.drive", request(DRIVE).build()));
    activity.button("Authorize offline",
        () -> authorize("auth.offline", request(DRIVE).requestOfflineAccess(clientId).build()));
    activity.button("Authorize basic", () -> authorize("auth.basic", request("email", "profile").build()));
    activity.button("Authorize only basic", () -> authorize("auth.only",
        request("email", "profile").setOptOutIncludingGrantedScopes(true).build()));
    // A GoogleSignIn that names no client ID: the email alone.
    activity.button("Plain sign-in", () -> activity.startActivityForResult(GoogleSignIn.getClient(activity,
        new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestEmail().build()).getSignInIntent(),
        PLAIN));
    activity.button("Clear access token", () -> Identity.getAuthorizationClient(activity)
        .clearToken(ClearTokenRequest.builder().setToken(String.valueOf(accessToken)).build())
        .addOnCompleteListener(task -> {
          if (task.isSuccessful()) Report.line("auth.clear", "ok");
          else Report.failure("auth.clear", task.getException());
        }));
    activity.button("Revoke authorization", () -> Identity.getAuthorizationClient(activity)
        .revokeAccess(RevokeAccessRequest.builder().setScopes(Collections.singletonList(new Scope(DRIVE)))
            .setAccount(new Account(email, "com.google")).build())
        .addOnCompleteListener(task -> {
          if (task.isSuccessful()) Report.line("auth.revoke", "ok");
          else Report.failure("auth.revoke", task.getException());
        }));
    activity.button("Server auth code", () -> {
      GoogleSignInOptions options = new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
          .requestEmail().requestScopes(new Scope(DRIVE)).requestServerAuthCode(clientId).build();
      activity.startActivityForResult(GoogleSignIn.getClient(activity, options).getSignInIntent(), SERVER_CODE);
    });
    activity.button("AuthUtil token", () -> utilToken("util.token", "oauth2:" + DRIVE));
    activity.button("AuthUtil ID token", () -> utilToken("util.idtoken", "audience:server:client_id:" + clientId));
    activity.button("AuthUtil clear", () -> new Thread(() -> {
      try {
        GoogleAuthUtil.clearToken(activity, utilToken);
        Report.line("util.clear", "ok");
      } catch (Exception e) {
        Report.failure("util.clear", e);
      }
    }).start());
  }

  /** Account linking with the fixture's own consent screen: "link resultCode=CODE". */
  private void link() {
    PendingIntent consent = PendingIntent.getActivity(activity, 0, new Intent(activity, LinkConsentActivity.class),
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Identity.getCredentialSavingClient(activity)
        .saveAccountLinkingToken(SaveAccountLinkingTokenRequest.builder()
            .setTokenType(SaveAccountLinkingTokenRequest.TOKEN_TYPE_AUTH_CODE)
            .setConsentPendingIntent(consent)
            .setServiceId("fixture-service")
            .setScopes(Collections.singletonList("profile.read"))
            .build())
        .addOnCompleteListener(task -> {
          if (task.isSuccessful()) send("link", task.getResult().getPendingIntent().getIntentSender(), LINK);
          else Report.failure("link", task.getException());
        });
  }

  /** "activities NAME,NAME": the app's activities as PackageManager lists them. */
  private void listActivities() {
    try {
      StringBuilder names = new StringBuilder();
      for (ActivityInfo info : activity.getPackageManager()
          .getPackageInfo(activity.getPackageName(), PackageManager.GET_ACTIVITIES).activities) {
        names.append(names.length() == 0 ? "" : ",").append(info.name.substring(info.name.lastIndexOf('.') + 1));
      }
      Report.line("activities", names.toString());
    } catch (PackageManager.NameNotFoundException e) {
      Report.failure("activities", e);
    }
  }

  /** Logs "lifecycle EVENT ACTIVITY" for every activity the Application's callbacks hear of, until the app quits. */
  private void watchLifecycle() {
    activity.getApplication().registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
      private void heard(String event, Activity on) {
        Report.line("lifecycle", event + " " + on.getClass().getSimpleName());
      }

      @Override
      public void onActivityCreated(Activity on, Bundle state) {
        heard("created", on);
      }

      @Override
      public void onActivityStarted(Activity on) {}

      @Override
      public void onActivityResumed(Activity on) {
        heard("resumed", on);
      }

      @Override
      public void onActivityPaused(Activity on) {
        heard("paused", on);
      }

      @Override
      public void onActivityStopped(Activity on) {}

      @Override
      public void onActivitySaveInstanceState(Activity on, Bundle state) {}

      @Override
      public void onActivityDestroyed(Activity on) {
        heard("destroyed", on);
      }
    });
    Report.line("lifecycle", "watching");
  }

  private BeginSignInRequest.GoogleIdTokenRequestOptions google(boolean onlyAuthorized) {
    return BeginSignInRequest.GoogleIdTokenRequestOptions.builder().setSupported(true).setServerClientId(clientId)
        .setNonce("one-tap-nonce").setFilterByAuthorizedAccounts(onlyAuthorized).build();
  }

  private static BeginSignInRequest.PasswordRequestOptions password() {
    return BeginSignInRequest.PasswordRequestOptions.builder().setSupported(true).build();
  }

  private static BeginSignInRequest.PasskeyJsonRequestOptions passkeys() {
    return BeginSignInRequest.PasskeyJsonRequestOptions.builder().setSupported(true)
        .setRequestJson("{\"rpId\":\"" + SignInScreen.RP_ID + "\",\"challenge\":\""
            + SignInScreen.base64Url(SignInScreen.SIGN_IN_CHALLENGE) + "\",\"extensions\":{\"prf\":{\"eval\":{\"first\":\""
            + SignInScreen.base64Url("one-tap-salt") + "\"}}}}")
        .build();
  }

  @SuppressWarnings("deprecation")
  private void oldPasskey() {
    begin("onetap.old", BeginSignInRequest.builder()
        .setPasskeysSignInRequestOptions(BeginSignInRequest.PasskeysRequestOptions.builder().setSupported(true)
            .setRpId(SignInScreen.RP_ID)
            .setChallenge(SignInScreen.SIGN_IN_CHALLENGE.getBytes(StandardCharsets.UTF_8)).build())
        .build());
  }

  private void oneTap(String item, BeginSignInRequest.GoogleIdTokenRequestOptions google,
      BeginSignInRequest.PasswordRequestOptions password, BeginSignInRequest.PasskeyJsonRequestOptions passkeys) {
    BeginSignInRequest.Builder request = BeginSignInRequest.builder();
    if (google != null) request.setGoogleIdTokenRequestOptions(google);
    if (password != null) request.setPasswordRequestOptions(password);
    if (passkeys != null) request.setPasskeyJsonSignInRequestOptions(passkeys);
    begin(item, request.build());
  }

  private void begin(String item, BeginSignInRequest request) {
    oneTap = item;
    Identity.getSignInClient(activity).beginSignIn(request).addOnCompleteListener(task -> {
      if (task.isSuccessful()) send(item, task.getResult().getPendingIntent().getIntentSender(), ONE_TAP);
      else Report.failure(item, task.getException());
    });
  }

  private static AuthorizationRequest.Builder request(String... scopes) {
    Scope[] asked = new Scope[scopes.length];
    for (int i = 0; i < scopes.length; i++) asked[i] = new Scope(scopes[i]);
    return AuthorizationRequest.builder().setRequestedScopes(Arrays.asList(asked));
  }

  private void authorize(String item, AuthorizationRequest request) {
    authorization = item;
    Identity.getAuthorizationClient(activity).authorize(request).addOnCompleteListener(task -> {
      if (!task.isSuccessful()) {
        Report.failure(item, task.getException());
        return;
      }
      AuthorizationResult result = task.getResult();
      if (result.hasResolution()) send(item, result.getPendingIntent().getIntentSender(), AUTHORIZE);
      else authorized(item, result);
    });
  }

  private void authorized(String item, AuthorizationResult result) {
    accessToken = result.getAccessToken();
    GoogleSignInAccount account = result.toGoogleSignInAccount();
    Report.line(item, "ok token=" + Report.secret(activity, item + ".accesstoken", accessToken) + " code="
        + Report.secret(activity, item + ".code", result.getServerAuthCode()) + " scopes="
        + String.join(",", result.getGrantedScopes()) + " email="
        + (account == null ? null : Report.secret(activity, item + ".email", account.getEmail())));
  }

  private void send(String item, IntentSender sender, int requestCode) {
    try {
      activity.startIntentSenderForResult(sender, requestCode, null, 0, 0, 0);
    } catch (IntentSender.SendIntentException e) {
      Report.failure(item, e);
    }
  }

  /** Off the main thread, as GoogleAuthUtil has to be; a recoverable failure opens its Intent and asks again. */
  private void utilToken(String item, String scope) {
    utilScope = scope;
    new Thread(() -> {
      try {
        utilToken = GoogleAuthUtil.getToken(activity, new Account(email, "com.google"), scope);
        Report.line(item, "ok token=" + Report.secret(activity, item, utilToken));
      } catch (UserRecoverableAuthException e) {
        Report.line(item, "recoverable " + e.getMessage());
        activity.runOnUiThread(() -> activity.startActivityForResult(e.getIntent(), RECOVER));
      } catch (Exception e) {
        Report.failure(item, e);
      }
    }).start();
  }

  @Override
  void onResult(int requestCode, int resultCode, Intent data) {
    try {
      if (requestCode == ONE_TAP) {
        SignInCredential credential = Identity.getSignInClient(activity).getSignInCredentialFromIntent(data);
        Report.line(oneTap, "ok id=" + Report.secret(activity, oneTap + ".id", credential.getId())
            + (credential.getPassword() == null ? ""
                : " password=" + Report.secret(activity, oneTap + ".password", credential.getPassword()))
            + (credential.getGoogleIdToken() == null ? ""
                : " name=" + Report.secret(activity, oneTap + ".name", credential.getDisplayName())
                    + " photo=" + Report.secret(activity, oneTap + ".photo",
                        String.valueOf(credential.getProfilePictureUri()))
                    + claims(credential.getGoogleIdToken()))
            + (credential.getPublicKeyCredential() == null ? "" : passkey(credential)));
      } else if (requestCode == SIGN_IN_INTENT) {
        SignInCredential credential = Identity.getSignInClient(activity).getSignInCredentialFromIntent(data);
        Report.line("intent.signin", "ok id=" + Report.secret(activity, "intent.signin.id", credential.getId())
            + claims(credential.getGoogleIdToken()));
      } else if (requestCode == PHONE) {
        Report.line("intent.phone", "ok number="
            + Report.secret(activity, "intent.phone", Identity.getSignInClient(activity).getPhoneNumberFromIntent(data)));
      } else if (requestCode == LINK) {
        Report.line("link", "resultCode=" + resultCode);
      } else if (requestCode == SAVE_PASSWORD) {
        Report.line("save.password", "resultCode=" + resultCode);
      } else if (requestCode == AUTHORIZE) {
        authorized(authorization, Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data));
      } else if (requestCode == SERVER_CODE) {
        GoogleSignInAccount account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
        Report.line("legacy.code", "ok email=" + Report.secret(activity, "legacy.code.email", account.getEmail())
            + " code=" + Report.secret(activity, "legacy.code", account.getServerAuthCode())
            + " photo=" + Report.secret(activity, "legacy.code.photo", String.valueOf(account.getPhotoUrl())));
      } else if (requestCode == PLAIN) {
        Report.line("legacy.plain", "ok email=" + Report.secret(activity, "legacy.plain.email",
            GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class).getEmail()));
      } else if (requestCode == RECOVER) {
        if (resultCode == Activity.RESULT_OK) utilToken("util.token", utilScope);
        else Report.line("util.token", "denied resultCode=" + resultCode);
      }
    } catch (ApiException | JSONException | RuntimeException e) {
      String item = requestCode == ONE_TAP ? oneTap : requestCode == AUTHORIZE ? authorization
          : requestCode == SIGN_IN_INTENT ? "intent.signin" : requestCode == PHONE ? "intent.phone"
          : requestCode == PLAIN ? "legacy.plain" : "legacy.code";
      Report.line(item, "failure resultCode=" + resultCode + " " + Report.describe(e));
    }
  }

  /**
   * " json=" and the answer in WebAuthn's JSON, as the FIDO library writes it: what androidx.credentials returns for One
   * Tap's passkeys. Its toJson is not in the library's compile-time API.
   */
  private String passkey(SignInCredential credential) {
    try {
      return " json=" + Report.secret(activity, "onetap.passkey", String.valueOf(
          com.google.android.gms.fido.fido2.api.common.PublicKeyCredential.class.getMethod("toJson")
              .invoke(credential.getPublicKeyCredential())));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private String claims(String idToken) throws JSONException {
    byte[] payload = Base64.decode(idToken.split("\\.")[1], Base64.URL_SAFE);
    JSONObject claims = new JSONObject(new String(payload, StandardCharsets.UTF_8));
    return " nonce=" + claims.optString("nonce") + " hd="
        + (claims.has("hd") ? Report.secret(activity, "claims.hd", claims.optString("hd")) : "none");
  }
}
