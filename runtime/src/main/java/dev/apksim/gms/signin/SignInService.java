package dev.apksim.gms.signin;

import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.Wire;

/**
 * ISignInService, the old GoogleSignIn API's service: signOut succeeds (the library forgets its saved account itself),
 * silentSignIn answers SIGN_IN_REQUIRED (the app is to start the sign-in screen) and revokeAccess forgets that any
 * account has signed in to this app and succeeds, or answers SIGN_IN_REQUIRED when none had.
 */
public final class SignInService implements GmsService {
  private static final String CALLBACKS = "com.google.android.gms.auth.api.signin.internal.ISignInCallbacks";
  /** ISignInService's codes, each answered on the ISignInCallbacks code of the same number. */
  private static final int SILENT_SIGN_IN = 101;
  private static final int SIGN_OUT = 102;
  private static final int REVOKE_ACCESS = 103;
  /** CommonStatusCodes. */
  private static final int SIGN_IN_REQUIRED = 4;

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder("com.google.android.gms.auth.api.signin.internal.ISignInService") {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        if (code < SILENT_SIGN_IN || code > REVOKE_ACCESS) return false;
        IBinder callbacks = data.readStrongBinder();
        reply.writeNoException();
        boolean done = code == SIGN_OUT;
        if (code == REVOKE_ACCESS) {
          Accounts accounts = Accounts.of(gms);
          done = accounts.revoke();
          accounts.answered("google-sign-in revokeAccess", done ? "ok" : "sign-in required (no account has signed in)");
        }
        Wire.Status status = done ? Wire.Status.SUCCESS : new Wire.Status(SIGN_IN_REQUIRED, null, null);
        gms.reply(() -> {
          Parcel result = Wire.call(CALLBACKS);
          if (code == SILENT_SIGN_IN) result.writeInt(0);  // no account
          result.writeInt(1);
          Wire.writeStatus(result, status);
          Wire.send(callbacks, code, result);
        });
        return true;
      }
    };
  }
}
