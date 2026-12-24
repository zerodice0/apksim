package dev.apksim.gms.signin;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.Uri;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Base64;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Identity.getSignInClient: the identity package's ISignInService. beginSignIn (One Tap) finds what Credential Manager's
 * stand-in would give: a saved passkey, a saved password or the account's ID token, under filterByAuthorizedAccounts
 * and `gms signin next` as there, and its PendingIntent's screen gives the SignInCredential without asking anything.
 * getSignInIntent's screen chooses the account, and the phone number hint's offers `gms signin phone`'s number.
 */
public final class IdentityService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.auth.api.identity.internal.ISignInService";
  private static final String CALLBACK = "com.google.android.gms.auth.api.identity.internal.IBeginSignInCallback";
  private static final String SIGN_IN_INTENT_CALLBACK =
      "com.google.android.gms.auth.api.identity.internal.IGetSignInIntentCallback";
  private static final String PHONE_CALLBACK =
      "com.google.android.gms.auth.api.identity.internal.IGetPhoneNumberHintIntentCallback";
  /** CommonStatusCodes. */
  private static final int INTERNAL_ERROR = 8;
  private static final int BEGIN_SIGN_IN = 1;
  private static final int SIGN_OUT = 2;
  private static final int GET_SIGN_IN_INTENT = 3;
  private static final int GET_PHONE_NUMBER_HINT_INTENT = 4;
  private static final String NO_CREDENTIAL = "Cannot find a matching credential.";

  @Override
  public Feature[] features() {
    return new Feature[] {new Feature("auth_api_credentials_begin_sign_in", 9),
        new Feature("auth_api_credentials_sign_out", 2), new Feature("auth_api_credentials_get_sign_in_intent", 6),
        new Feature("auth_api_credentials_get_phone_number_hint_intent", 3)};
  }

  /** BeginSignInRequest's parts. */
  private static final class Request {
    boolean passwords;
    boolean autoSelect;  // setAutoSelectEnabled
    boolean google;
    String serverClientId;
    String nonce;
    boolean onlyAuthorized;
    String hostedDomain;  // getSignInIntent's
    String passkey;  // the WebAuthn request, or null
  }

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        if (code == BEGIN_SIGN_IN) {
          IBinder callback = data.readStrongBinder();
          Request request = new Request();
          if (data.readInt() != 0) read(data, request);
          reply.writeNoException();
          AssetLinks.of(gms).run(() -> begin(gms, request, callback), e -> fail(gms, callback, CALLBACK,
              new Wire.Status(INTERNAL_ERROR, e.toString(), null)));
          return true;
        }
        if (code == GET_SIGN_IN_INTENT) {
          IBinder callback = data.readStrongBinder();
          Request request = new Request();
          if (data.readInt() != 0) readSignInIntent(data, request);
          reply.writeNoException();
          signInIntent(gms, request, callback);
          return true;
        }
        if (code == GET_PHONE_NUMBER_HINT_INTENT) {
          IBinder callback = data.readStrongBinder();
          reply.writeNoException();
          phoneHint(gms, callback);
          return true;
        }
        if (code == SIGN_OUT) {
          IBinder callback = data.readStrongBinder();
          reply.writeNoException();
          Accounts.of(gms).answered("one-tap signOut", "ok");
          Wire.statusCallback(gms, callback, Wire.Status.SUCCESS);
          return true;
        }
        return false;
      }
    };
  }

  private static void begin(Gms gms, Request request, IBinder callback) {
    Accounts accounts = Accounts.of(gms);
    String asked = "one-tap"
        + (request.google ? " serverClientId=" + request.serverClientId + " nonce=" + request.nonce
            + " filterByAuthorizedAccounts=" + request.onlyAuthorized : "")
        + (request.passwords ? " + password" : "")
        + (request.passkey != null ? " + passkey rpId=" + Passkeys.rpId(request.passkey) : "");
    Accounts.Outcome outcome = accounts.take();
    if (failed(gms, callback, accounts, asked, outcome)) return;

    String why = "";
    List<Screens.Choice<Consumer<Screens.Page>>> choices = new ArrayList<>();
    if (request.passkey != null) {
      try {
        for (Passkeys.Offer offer : Passkeys.of(gms).offers(request.passkey, new Passkeys.Caller(null, null))) {
          choices.add(new Screens.Choice<>(offer.label(), page -> {
            try {
              byte[] credential = passkeyCredential(offer.sign());
              accounts.answered(asked, "ok passkey");
              page.finish(Screens.Result.ok("sign_in_credential", credential));
            } catch (Passkeys.Refused | GeneralSecurityException e) {
              accounts.answered(asked, e.getMessage());
              page.finish(Screens.Result.canceled());
            }
          }));
        }
      } catch (Passkeys.Refused | GeneralSecurityException e) {
        why = " (" + e.getMessage() + ")";
      }
    }
    int passkeys = choices.size();
    if (request.passwords) {
      for (Passwords.Password password : Passwords.of(gms).all(List.of())) {
        if (password.site() != null && !AssetLinks.of(gms).shares(password.site())) continue;
        choices.add(new Screens.Choice<>(password.id() + " (password)", page -> {
          accounts.answered(asked, "ok password id=" + password.id());
          page.finish(Screens.Result.ok("sign_in_credential",
              credential(password.id(), null, password.password(), null, null)));
        }));
      }
    }
    Accounts.Account account = outcome.account();
    if (request.google && accounts.oauth()) {
      if (request.onlyAuthorized && !accounts.anyAuthorized()) {
        why = " (no account has signed in to this app)";
      } else {
        choices.add(new Screens.Choice<>("Sign in with Google in your browser",
            page -> page.await(waiting -> browse(gms, waiting, outcome, request, request.onlyAuthorized, asked))));
      }
    } else if (request.google && account != null) {
      if (!request.onlyAuthorized || accounts.isAuthorized(account)) {
        choices.add(new Screens.Choice<>(account.email() + " (Google)",
            page -> page.finish(signedIn(accounts, account, request, asked))));
      } else {
        why = " (" + account.email() + " has not signed in to this app)";
      }
    }
    if (choices.isEmpty()) {
      accounts.answered(asked, "no credential" + why);
      fail(gms, callback, CALLBACK, new Wire.Status(Parcels.CANCELED.code(), NO_CREDENTIAL, null));
      return;
    }
    // A sheet to confirm or choose a saved sign-in; a request for the account alone is answered once it is started.
    boolean saved = request.passwords || request.passkey != null;
    // Auto select picks the only password; a passkey is asked for all the same.
    Screens.Content screen = !saved || outcome.preset() || request.autoSelect && choices.size() == 1 && passkeys == 0
        ? Screens.act(choices.get(0).then())
        : Screens.use(choices, (page, then) -> then.accept(page));
    answer(gms, callback, Wire.Status.SUCCESS, Screens.pending(gms, screen));
  }

  /** Whether `gms signin next` chose an error or a cancel, which is then what the request gets. */
  private static boolean failed(Gms gms, IBinder callback, Accounts accounts, String asked, Accounts.Outcome outcome) {
    if (outcome.kind() == Accounts.Kind.ERROR) {
      accounts.answered(asked, "error " + outcome.code());
      fail(gms, callback, CALLBACK, new Wire.Status(outcome.code(),
          "error " + outcome.code() + " (gms signin next error)", null));
      return true;
    }
    if (outcome.kind() != Accounts.Kind.CANCEL) return false;
    answer(gms, callback, Wire.Status.SUCCESS, Screens.pending(gms, Screens.answer(() -> {
      accounts.answered(asked, "canceled");
      return Screens.Result.canceled();
    })));
    return true;
  }

  /** getSignInIntent: the account screen, whose choice gives the SignInCredential. */
  private static void signInIntent(Gms gms, Request request, IBinder callback) {
    Accounts accounts = Accounts.of(gms);
    String asked = "sign-in-intent serverClientId=" + request.serverClientId + " nonce=" + request.nonce
        + (request.hostedDomain == null ? "" : " hostedDomain=" + request.hostedDomain);
    Accounts.Outcome outcome = accounts.take();
    if (outcome.kind() == Accounts.Kind.ERROR) {
      accounts.answered(asked, "error " + outcome.code());
      fail(gms, callback, SIGN_IN_INTENT_CALLBACK, new Wire.Status(outcome.code(),
          "error " + outcome.code() + " (gms signin next error)", null));
      return;
    }
    Accounts.Account known = outcome.account();
    Screens.Content screen;
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      screen = Screens.answer(() -> {
        accounts.answered(asked, "canceled");
        return Screens.Result.canceled();
      });
    } else if (accounts.oauth()) {
      screen = Screens.act(page -> page.await(waiting -> browse(gms, waiting, outcome, request, false, asked)));
    } else if (outcome.preset() && known != null && Accounts.domainRefusal(known, request.hostedDomain) == null) {
      screen = Screens.answer(() -> signedIn(accounts, known, request, asked));  // `next ok`
    } else {
      screen = (page, on, column) -> Screens.choose(page, on, column, accounts, request.hostedDomain,
          account -> page.finish(signedIn(accounts, account, request, asked)));
    }
    PendingIntent pending = Screens.pending(gms, screen);
    intentAnswer(gms, callback, SIGN_IN_INTENT_CALLBACK, pending);
  }

  /** The account's SignInCredential, with its ID token. */
  private static Screens.Result signedIn(Accounts accounts, Accounts.Account account, Request request, String asked) {
    accounts.authorize(account);
    accounts.answered(asked, "ok " + account.email() + IdToken.mark(account));
    String token = IdToken.make(account, request.serverClientId, request.nonce, IdToken.now());
    return Screens.Result.ok("sign_in_credential", credential(account.email(), account, null, token, null));
  }

  /** --google-account oauth: the person signs in in the browser, and page then gives the app what came of it. */
  private static void browse(Gms gms, Screens.Page page, Accounts.Outcome outcome, Request request,
      boolean onlyAuthorized, String asked) {
    Accounts accounts = Accounts.of(gms);
    GoogleOAuth.Ask ask = new GoogleOAuth.Ask(request.serverClientId, request.nonce, request.hostedDomain, null);
    accounts.google(outcome, ask, answer -> {
      if (page.over()) return;  // backed out of meanwhile
      page.finish(switch (answer.kind()) {
        case CANCEL -> {
          accounts.answered(asked, "canceled (" + answer.why() + ")");
          yield Screens.Result.canceled();
        }
        case ERROR -> {
          accounts.answered(asked, "error " + answer.code() + ": " + answer.why());
          yield Screens.Result.failed(new Wire.Status(answer.code(), answer.why(), null));
        }
        case OK, NO_ACCOUNT -> {
          Accounts.Account account = answer.account();
          String refusal = Accounts.domainRefusal(account, request.hostedDomain);
          if (refusal == null && onlyAuthorized && !accounts.isAuthorized(account)) {
            refusal = account.email() + " has not signed in to this app";
          }
          if (refusal == null) yield signedIn(accounts, account, request, asked);
          accounts.answered(asked, "no credential (" + refusal + ")");
          yield Screens.Result.canceled();
        }
      });
    });
  }

  /** The phone number hint: a screen with the number, or with none configured the device's failure. */
  private static void phoneHint(Gms gms, IBinder callback) {
    Accounts accounts = Accounts.of(gms);
    String asked = "phone-number-hint";
    Accounts.Outcome outcome = accounts.take();
    String number = PhoneNumber.of(gms).get();
    Wire.Status failure = null;
    if (outcome.kind() == Accounts.Kind.ERROR) {
      failure = new Wire.Status(outcome.code(), "error " + outcome.code() + " (gms signin next error)", null);
    } else if (number == null) {
      failure = new Wire.Status(Parcels.CANCELED.code(), "No phone number is found on this device.", null);
    }
    if (failure != null) {
      accounts.answered(asked, failure.message());
      fail(gms, callback, PHONE_CALLBACK, failure);
      return;
    }
    Supplier<Screens.Result> shared = () -> {
      accounts.answered(asked, "ok " + number);
      return Screens.Result.ok(new Intent().putExtra("phone_number_hint_result", number));
    };
    Screens.Content screen;
    if (outcome.kind() == Accounts.Kind.CANCEL) {
      screen = Screens.answer(() -> {
        accounts.answered(asked, "canceled");
        return Screens.Result.canceled();
      });
    } else if (outcome.preset()) {
      screen = Screens.answer(shared);  // `next ok`
    } else {
      screen = (page, on, column) -> {
        column.addView(Screens.title(on, "Phone number"));
        column.addView(Screens.text(on, "Share a number with " + Screens.label(on) + " (apksim: a made-up one)"));
        column.addView(Screens.button(on, number, () -> page.finish(shared.get())));
      };
    }
    intentAnswer(gms, callback, PHONE_CALLBACK, Screens.pending(gms, screen));
  }

  /** A callback's (Status, PendingIntent), as two of the three intents answer. */
  private static void intentAnswer(Gms gms, IBinder callback, String descriptor, PendingIntent pending) {
    gms.reply(() -> {
      Parcel data = Wire.call(descriptor);
      data.writeInt(1);
      Wire.writeStatus(data, Wire.Status.SUCCESS);
      data.writeInt(1);
      pending.writeToParcel(data, 0);
      Wire.send(callback, 1, data);
    });
  }

  private static void fail(Gms gms, IBinder callback, String descriptor, Wire.Status status) {
    gms.reply(() -> {
      Parcel data = Wire.call(descriptor);
      data.writeInt(1);
      Wire.writeStatus(data, status);
      data.writeInt(0);
      Wire.send(callback, 1, data);
    });
  }

  private static void answer(Gms gms, IBinder callback, Wire.Status status, PendingIntent pending) {
    gms.reply(() -> {
      Parcel data = Wire.call(CALLBACK);
      data.writeInt(1);
      Wire.writeStatus(data, status);
      data.writeInt(1);
      int start = SafeParcel.beginWrite(data);  // BeginSignInResult: 1 the PendingIntent
      SafeParcel.writeParcelable(data, 1, pending);
      SafeParcel.endWrite(data, start);
      Wire.send(callback, 1, data);
    });
  }

  /**
   * SignInCredential: 1 id, 2 displayName, 3 givenName, 4 familyName, 5 profile picture, 6 password, 7 Google ID token,
   * 9 the FIDO PublicKeyCredential.
   */
  private static byte[] credential(String id, Accounts.Account account, String password, String idToken,
      Consumer<Parcel> passkey) {
    return Parcels.bytes(p -> {
      int start = SafeParcel.beginWrite(p);
      SafeParcel.writeString(p, 1, id);
      if (account != null) {
        SafeParcel.writeString(p, 2, account.name());
        SafeParcel.writeString(p, 3, account.givenName());
        SafeParcel.writeString(p, 4, account.familyName());
        if (account.photo() != null) SafeParcel.writeParcelable(p, 5, Uri.parse(account.photo()));
      }
      SafeParcel.writeString(p, 6, password);
      SafeParcel.writeString(p, 7, idToken);
      if (passkey != null) SafeParcel.writeObject(p, 9, passkey, (q, writer) -> writer.accept(q));
      SafeParcel.endWrite(p, start);
    });
  }

  /**
   * The passkey's answer as the FIDO library's PublicKeyCredential, which writes the WebAuthn JSON again from it: 1 id,
   * 2 type, 3 rawId, 5 the AuthenticatorAssertionResponse (2 key handle, 3 clientDataJSON, 4 authenticatorData,
   * 5 signature, 6 userHandle), 7 the extensions' outputs (4 prf: 2 the results), 8 the attachment. Its outputs have no
   * largeBlob.
   */
  private static byte[] passkeyCredential(String json) {
    try {
      JSONObject credential = new JSONObject(json);
      JSONObject response = credential.getJSONObject("response");
      String id = credential.getString("id");
      byte[] rawId = bytes(id);
      byte[] client = bytes(response.getString("clientDataJSON"));
      byte[] authenticator = bytes(response.getString("authenticatorData"));
      byte[] signature = bytes(response.getString("signature"));
      byte[] user = response.has("userHandle") ? bytes(response.getString("userHandle")) : null;
      JSONObject prf = credential.getJSONObject("clientExtensionResults").optJSONObject("prf");
      byte[] results = null;
      if (prf != null) {
        JSONObject both = prf.getJSONObject("results");
        results = bytes(both.getString("first"));
        if (both.has("second")) {
          byte[] second = bytes(both.getString("second"));
          byte[] first = results;
          results = Arrays.copyOf(first, first.length + second.length);
          System.arraycopy(second, 0, results, first.length, second.length);
        }
      }
      byte[] evaluated = results;
      String attachment = credential.getString("authenticatorAttachment");
      return credential(id, null, null, null, p -> {
        int start = SafeParcel.beginWrite(p);
        SafeParcel.writeString(p, 1, id);
        SafeParcel.writeString(p, 2, "public-key");
        SafeParcel.writeBytes(p, 3, rawId);
        SafeParcel.writeObject(p, 5, response, (q, r) -> {
          int from = SafeParcel.beginWrite(q);
          SafeParcel.writeBytes(q, 2, rawId);
          SafeParcel.writeBytes(q, 3, client);
          SafeParcel.writeBytes(q, 4, authenticator);
          SafeParcel.writeBytes(q, 5, signature);
          SafeParcel.writeBytes(q, 6, user);
          SafeParcel.endWrite(q, from);
        });
        SafeParcel.writeObject(p, 7, evaluated, (q, bytes) -> {
          int outputs = SafeParcel.beginWrite(q);
          SafeParcel.writeObject(q, 4, bytes, (r, value) -> {
            int from = SafeParcel.beginWrite(r);
            SafeParcel.writeBoolean(r, 1, false);
            SafeParcel.writeBytes(r, 2, value);
            SafeParcel.endWrite(r, from);
          });
          SafeParcel.endWrite(q, outputs);
        });
        SafeParcel.writeString(p, 8, attachment);
        SafeParcel.endWrite(p, start);
      });
    } catch (JSONException e) {
      throw new IllegalStateException(e);  // Passkeys made it
    }
  }

  private static byte[] bytes(String base64Url) {
    return Base64.decode(base64Url, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
  }

  /** GetSignInIntentRequest: 1 server client ID, 2 hosted domain, 4 nonce. */
  private static void readSignInIntent(Parcel p, Request request) {
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> request.serverClientId = SafeParcel.readString(p, h);
        case 2 -> request.hostedDomain = SafeParcel.readString(p, h);
        case 4 -> request.nonce = SafeParcel.readString(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
  }

  /**
   * BeginSignInRequest: 1 passwords (1 supported), 2 Google ID token (1 supported, 2 server client ID, 3 nonce,
   * 4 filterByAuthorizedAccounts), 4 auto select, 6 the old passkey options (1 supported, 2 challenge, 3 rpId), 7 passkeys as JSON
   * (1 supported, 2 request JSON).
   */
  private static void read(Parcel p, Request request) {
    String[] old = new String[1];
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> SafeParcel.readObject(p, h, q -> {
          int to = SafeParcel.beginRead(q);
          while (q.dataPosition() < to) {
            int f = SafeParcel.header(q);
            if (SafeParcel.id(f) == 1) request.passwords = SafeParcel.readBoolean(q, f);
            else SafeParcel.skip(q, f);
          }
          return request;
        });
        case 2 -> SafeParcel.readObject(p, h, q -> {
          int to = SafeParcel.beginRead(q);
          while (q.dataPosition() < to) {
            int f = SafeParcel.header(q);
            switch (SafeParcel.id(f)) {
              case 1 -> request.google = SafeParcel.readBoolean(q, f);
              case 2 -> request.serverClientId = SafeParcel.readString(q, f);
              case 3 -> request.nonce = SafeParcel.readString(q, f);
              case 4 -> request.onlyAuthorized = SafeParcel.readBoolean(q, f);
              default -> SafeParcel.skip(q, f);
            }
          }
          return request;
        });
        case 4 -> request.autoSelect = SafeParcel.readBoolean(p, h);
        case 6 -> SafeParcel.readObject(p, h, q -> {
          boolean supported = false;
          byte[] challenge = null;
          String rpId = null;
          int to = SafeParcel.beginRead(q);
          while (q.dataPosition() < to) {
            int f = SafeParcel.header(q);
            switch (SafeParcel.id(f)) {
              case 1 -> supported = SafeParcel.readBoolean(q, f);
              case 2 -> challenge = SafeParcel.readBytes(q, f);
              case 3 -> rpId = SafeParcel.readString(q, f);
              default -> SafeParcel.skip(q, f);
            }
          }
          if (supported && challenge != null && rpId != null) {
            old[0] = "{\"rpId\":" + JSONObject.quote(rpId) + ",\"challenge\":\""
                + Base64.encodeToString(challenge, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING) + "\"}";
          }
          return request;
        });
        case 7 -> SafeParcel.readObject(p, h, q -> {
          boolean supported = false;
          String json = null;
          int to = SafeParcel.beginRead(q);
          while (q.dataPosition() < to) {
            int f = SafeParcel.header(q);
            switch (SafeParcel.id(f)) {
              case 1 -> supported = SafeParcel.readBoolean(q, f);
              case 2 -> json = SafeParcel.readString(q, f);
              default -> SafeParcel.skip(q, f);
            }
          }
          if (supported) request.passkey = json;
          return request;
        });
        default -> SafeParcel.skip(p, h);
      }
    }
    if (request.passkey == null) request.passkey = old[0];
  }
}
