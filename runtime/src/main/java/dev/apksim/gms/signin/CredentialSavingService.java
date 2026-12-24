package dev.apksim.gms.signin;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.util.List;
import java.util.function.Supplier;

/**
 * Identity.getCredentialSavingClient: savePassword answers with a PendingIntent whose screen asks whether to save the
 * password, which Credential Manager and One Tap then give back. saveAccountLinkingToken's screen asks to link the app's
 * account with the Google account (`gms signin consent` answers it), then starts the app's own consent screen; with its
 * token the linking is done. Nothing is sent to the app's server, which Google would ask for tokens with that code.
 */
public final class CredentialSavingService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.auth.api.identity.internal.ICredentialSavingService";
  private static final String CALLBACK = "com.google.android.gms.auth.api.identity.internal.ISavePasswordCallback";
  private static final String LINKING_CALLBACK =
      "com.google.android.gms.auth.api.identity.internal.ISaveAccountLinkingTokenCallback";
  private static final int SAVE_ACCOUNT_LINKING_TOKEN = 1;
  private static final int SAVE_PASSWORD = 2;

  @Override
  public Feature[] features() {
    return new Feature[] {new Feature("auth_api_credentials_save_password", 4),
        new Feature("auth_api_credentials_save_account_linking_token", 3)};
  }

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        if (code == SAVE_ACCOUNT_LINKING_TOKEN) {
          IBinder callback = data.readStrongBinder();
          Linking linking = data.readInt() != 0 ? linking(data) : new Linking();
          reply.writeNoException();
          link(gms, linking, callback);
          return true;
        }
        if (code != SAVE_PASSWORD) return false;
        IBinder callback = data.readStrongBinder();
        String[] password = data.readInt() != 0 ? read(data) : new String[2];
        reply.writeNoException();
        save(gms, password[0], password[1], callback);
        return true;
      }
    };
  }

  /** SaveAccountLinkingTokenRequest's: 1 the app's consent PendingIntent, 3 the service ID, 4 the scopes. */
  private static final class Linking {
    PendingIntent consent;
    String serviceId;
    List<String> scopes = List.of();
  }

  private static void link(Gms gms, Linking linking, IBinder callback) {
    Accounts accounts = Accounts.of(gms);
    String asked = "account-linking serviceId=" + linking.serviceId + " scopes=" + String.join(" ", linking.scopes);
    Accounts.Outcome outcome = accounts.take();
    if (linking.consent == null || outcome.kind() == Accounts.Kind.ERROR) {
      // 13: CommonStatusCodes.ERROR.
      int status = outcome.kind() == Accounts.Kind.ERROR ? outcome.code() : 13;
      accounts.answered(asked, "error " + status);
      linked(gms, callback, new Wire.Status(status, "error " + status, null), null);
      return;
    }
    Screens.Content screen = outcome.kind() == Accounts.Kind.CANCEL ? Screens.answer(() -> {
      accounts.answered(asked, "canceled");
      return Screens.Result.canceled();
    }) : (page, on, column) -> {
      if (page.account == null) page.account = accounts.account();
      // With --google-account oauth no account is known here, and adding one would end the sign-in in the browser.
      if (page.account == null && !accounts.oauth()) {
        Screens.choose(page, on, column, accounts, null, chosen -> {
          page.account = chosen;
          page.redraw();
        });
        return;
      }
      Runnable agreed = () -> consent(gms, linking.consent, page, asked);
      Runnable refused = () -> {
        accounts.answered(asked, "canceled");
        page.finish(Screens.Result.canceled());
      };
      if (page.agreed) return;  // the app's consent screen is over this one
      Boolean answered = accounts.takeConsent();
      if (answered != null) {
        new Handler(Looper.getMainLooper()).post(answered ? agreed : refused);
        return;
      }
      column.addView(Screens.title(on, "Link your account with Google"));
      String whose = page.account == null ? "your Google Account" : page.account.email();
      column.addView(Screens.text(on, Screens.label(on) + " shares data with " + whose
          + " (apksim: no Google account is used)"));
      for (String scope : linking.scopes) column.addView(Screens.text(on, "• " + scope));
      column.addView(Screens.button(on, "Agree and continue", agreed));
      column.addView(Screens.button(on, "Cancel", refused));
    };
    linked(gms, callback, Wire.Status.SUCCESS, Screens.pending(gms, screen));
  }

  /** The app's consent screen over Google's: its token (EXTRA_TOKEN) completes the linking. */
  private static void consent(Gms gms, PendingIntent consent, Screens.Page page, String asked) {
    Accounts accounts = Accounts.of(gms);
    page.agreed = true;
    try {
      page.start(consent, (code, data) -> {
        String token = code == Activity.RESULT_OK && data != null ? data.getStringExtra("extra_token") : null;
        if (token == null || token.isEmpty()) {
          accounts.answered(asked, "canceled by the app's consent screen");
          page.finish(Screens.Result.canceled());
          return;
        }
        accounts.answered(asked, "linked (the app's code was taken; apksim sends it nowhere)");
        page.finish(Screens.Result.ok(new Intent()));
      });
    } catch (IntentSender.SendIntentException e) {
      accounts.answered(asked, "failed: the consent PendingIntent cannot be sent: " + e.getMessage());
      page.finish(Screens.Result.canceled());
    }
  }

  private static void linked(Gms gms, IBinder callback, Wire.Status status, PendingIntent pending) {
    answer(gms, callback, LINKING_CALLBACK, status, pending);
  }

  private static void save(Gms gms, String id, String password, IBinder callback) {
    Accounts accounts = Accounts.of(gms);
    String asked = "save-password id=" + id;
    Accounts.Outcome outcome = accounts.take();
    if (id == null || password == null || outcome.kind() == Accounts.Kind.ERROR) {
      // 13: CommonStatusCodes.ERROR.
      int status = outcome.kind() == Accounts.Kind.ERROR ? outcome.code() : 13;
      accounts.answered(asked, "error " + status);
      answer(gms, callback, CALLBACK, new Wire.Status(status, "error " + status, null), null);
      return;
    }
    Supplier<Screens.Result> saved = () -> {
      Passwords.of(gms).add(id, password, null);
      accounts.answered(asked, "saved");
      return Screens.Result.ok(new Intent());
    };
    Screens.Content screen = outcome.kind() == Accounts.Kind.CANCEL ? Screens.answer(() -> {
      accounts.answered(asked, "canceled");
      return Screens.Result.canceled();
    }) : outcome.preset() ? Screens.answer(saved) : (page, on, column) -> {
      column.addView(Screens.title(on, "Save password?"));
      column.addView(Screens.text(on, id + " for " + Screens.label(on) + " (apksim: kept in the data slot)"));
      column.addView(Screens.button(on, "Save", () -> page.finish(saved.get())));
      column.addView(Screens.button(on, "Never", () -> {
        accounts.answered(asked, "not saved");
        page.finish(Screens.Result.canceled());
      }));
    };
    answer(gms, callback, CALLBACK, Wire.Status.SUCCESS, Screens.pending(gms, screen));
  }

  /** (Status, the result: 1 the PendingIntent), as SavePasswordResult and SaveAccountLinkingTokenResult are. */
  private static void answer(Gms gms, IBinder callback, String descriptor, Wire.Status status, PendingIntent pending) {
    gms.reply(() -> {
      Parcel data = Wire.call(descriptor);
      data.writeInt(1);
      Wire.writeStatus(data, status);
      if (pending == null) {
        data.writeInt(0);
      } else {
        data.writeInt(1);
        int start = SafeParcel.beginWrite(data);
        SafeParcel.writeParcelable(data, 1, pending);
        SafeParcel.endWrite(data, start);
      }
      Wire.send(callback, 1, data);
    });
  }

  private static Linking linking(Parcel p) {
    Linking linking = new Linking();
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      switch (SafeParcel.id(h)) {
        case 1 -> linking.consent = SafeParcel.readParcelable(p, h, PendingIntent.CREATOR);
        case 3 -> linking.serviceId = SafeParcel.readString(p, h);
        case 4 -> linking.scopes = SafeParcel.readStringList(p, h);
        default -> SafeParcel.skip(p, h);
      }
    }
    return linking;
  }

  /** SavePasswordRequest: 1 SignInPassword (1 id, 2 password). Returns the two. */
  private static String[] read(Parcel p) {
    String[] password = new String[2];
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) != 1) {
        SafeParcel.skip(p, h);
        continue;
      }
      SafeParcel.readObject(p, h, q -> {
        int to = SafeParcel.beginRead(q);
        while (q.dataPosition() < to) {
          int f = SafeParcel.header(q);
          switch (SafeParcel.id(f)) {
            case 1 -> password[0] = SafeParcel.readString(q, f);
            case 2 -> password[1] = SafeParcel.readString(q, f);
            default -> SafeParcel.skip(q, f);
          }
        }
        return password;
      });
    }
    return password;
  }
}
