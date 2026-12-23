package dev.apksim.gms.integrity;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.Wire;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play Store's two integrity services as com.google.android.play:integrity 1.7.0's proxies call them: this class
 * answers IntegrityManager (classic requests), {@link Standard} StandardIntegrityManager. Each call is one-way, takes a
 * Bundle and a callback binder, and is answered with a Bundle. A token is a test string in the clear: nothing is signed
 * or encrypted, and Google's decodeIntegrityToken rejects it.
 */
public final class IntegrityService implements GmsService {
  /** What every test token starts with; base64url JSON follows. */
  private static final String TOKEN_PREFIX = "apksim-test.";
  private static final String PROTOCOL = "com.google.android.play.core.integrity.protocol.";
  // IntegrityErrorCode's and StandardIntegrityErrorCode's values for the checks the Play Store makes of a request.
  private static final int NONCE_TOO_SHORT = -10;
  private static final int NONCE_TOO_LONG = -11;
  private static final int REQUEST_HASH_TOO_LONG = -17;

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(PROTOCOL + "IIntegrityService") {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) throws RemoteException {
        switch (code) {
          case 2 -> classic(gms, bundle(data), data.readStrongBinder());  // requestIntegrityToken
          case 3 -> noDialog(gms, bundle(data), data.readStrongBinder());  // requestAndShowDialog
          default -> {
            return false;
          }
        }
        return true;
      }
    };
  }

  /** ExpressIntegrityService, the standard API's: prepare (a session), then requests with it. */
  public static final class Standard implements GmsService {
    @Override
    public IBinder connect(GmsCall call) {
      Gms gms = call.gms();
      return new GmsBinder(PROTOCOL + "IExpressIntegrityService") {
        @Override
        protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) throws RemoteException {
          switch (code) {
            case 2 -> prepare(gms, bundle(data), data.readStrongBinder());  // warmUpIntegrityToken
            case 3 -> standard(gms, bundle(data), data.readStrongBinder());  // requestExpressIntegrityToken
            case 6 -> noDialog(gms, bundle(data), data.readStrongBinder());  // requestAndShowDialog
            default -> {
              return false;
            }
          }
          return true;
        }
      };
    }
  }

  private static void classic(Gms gms, Bundle request, IBinder callback) {
    State state = State.of(gms);
    byte[] nonce = request.getByteArray("nonce");
    int error = state.takeError();
    // The library only checks that the nonce is base64; its length is the Play Store's to check, in decoded bytes.
    if (error == 0) error = nonce.length < 16 ? NONCE_TOO_SHORT : nonce.length >= 500 ? NONCE_TOO_LONG : 0;
    // The request's bytes as base64url with padding, as Android's URL_SAFE | NO_WRAP encodes them.
    String encoded = Base64.getUrlEncoder().encodeToString(nonce);
    String described = "classic nonce=" + encoded
        + (request.containsKey("cloud.prj") ? " cloudProjectNumber=" + request.getLong("cloud.prj") : "");
    Bundle out = error != 0 ? error(error) : token(state, request, "nonce", encoded);
    state.asked(described, error);
    answer(gms, callback, "IIntegrityServiceCallback", 2, out);
  }

  private static void prepare(Gms gms, Bundle request, IBinder callback) {
    State state = State.of(gms);
    int error = state.takeError();
    Bundle out;
    if (error != 0) {
      out = error(error);
    } else {
      out = new Bundle();
      out.putLong("warm.up.sid", state.session());
    }
    state.asked("prepare cloudProjectNumber=" + request.getLong("cloud.prj"), error);
    answer(gms, callback, "IExpressIntegrityServiceCallback", 2, out);
  }

  private static void standard(Gms gms, Bundle request, IBinder callback) {
    State state = State.of(gms);
    String hash = request.getString("nonce");  // the request hash, or null
    int error = state.takeError();
    if (error == 0 && hash != null && hash.getBytes(StandardCharsets.UTF_8).length >= 500) error = REQUEST_HASH_TOO_LONG;
    Bundle out = error != 0 ? error(error) : token(state, request, "requestHash", hash);
    state.asked("standard requestHash=" + (hash == null ? "none" : hash.replaceAll("\\p{Cntrl}", "?")), error);
    answer(gms, callback, "IExpressIntegrityServiceCallback", 3, out);
  }

  /** There is no Play Store dialog: onRequestDialog without a dialog intent, which the app gets as DIALOG_UNAVAILABLE. */
  private static void noDialog(Gms gms, Bundle request, IBinder callback) {
    gms.log("integrity", "dialog " + request.getInt("dialog.intent.type") + " is not shown: answered DIALOG_UNAVAILABLE");
    answer(gms, callback, "IRequestDialogCallback", 2, new Bundle());
  }

  private static Bundle error(int code) {
    Bundle bundle = new Bundle();
    bundle.putInt("error", code);
    bundle.putBoolean("is.error.remediable", false);
    return bundle;
  }

  /**
   * A token answer. The token's JSON has the shape of the payload Google's decodeIntegrityToken returns, so a test
   * server can read it the same way after the prefix: requestDetails, appIntegrity, deviceIntegrity, accountDetails.
   * {@code key} names what binds it to the request: "nonce" (classic) or "requestHash", left out when null.
   */
  private static Bundle token(State state, Bundle request, String key, String value) {
    String packageName = request.getString("package.name");
    String json;
    try {
      json = state.payload(new JSONObject().put("requestPackageName", packageName).putOpt(key, value)
          .put("timestampMillis", Long.toString(SimClock.currentTimeMillis())), packageName).toString();
    } catch (JSONException e) {
      throw new IllegalStateException(e);  // only strings and arrays of them
    }
    Bundle out = new Bundle();
    out.putString("token",
        TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8)));
    out.putLong("request.token.sid", state.session());
    return out;
  }

  private static Bundle bundle(Parcel data) {
    return data.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(data);
  }

  private static void answer(Gms gms, IBinder callback, String descriptor, int code, Bundle bundle) {
    gms.reply(() -> {
      Parcel data = Wire.call(PROTOCOL + descriptor);
      data.writeInt(1);
      bundle.writeToParcel(data, 0);
      Wire.send(callback, code, data);
    });
  }

  /** The verdict `gms integrity` sets, the next answer and the last request, for this Application. */
  static final class State {
    String device = "MEETS_DEVICE_INTEGRITY";
    String app = "PLAY_RECOGNIZED";
    String licensing = "LICENSED";
    /** The error the next request gets, or 0. */
    private int next;
    private String last = "none";
    private long sessions;

    static State of(Gms gms) {
      return gms.state(State.class, State::new);
    }

    synchronized void verdict(String device, String app, String licensing) {
      if (device != null) this.device = device;
      if (app != null) this.app = app;
      if (licensing != null) this.licensing = licensing;
    }

    synchronized String verdict() {
      return "device=" + device + " app=" + app + " licensing=" + licensing;
    }

    synchronized void next(int error) {
      next = error;
    }

    private synchronized int takeError() {
      int error = next;
      next = 0;
      return error;
    }

    private synchronized long session() {
      return ++sessions;
    }

    private synchronized void asked(String request, int error) {
      last = request + " -> " + (error == 0 ? "ok" : "error " + error);
    }

    private synchronized JSONObject payload(JSONObject requestDetails, String packageName) throws JSONException {
      JSONObject appIntegrity = new JSONObject().put("appRecognitionVerdict", app);
      // Google's payload says nothing about an app it did not evaluate.
      if (!app.equals("UNEVALUATED")) appIntegrity.put("packageName", packageName);
      JSONObject deviceIntegrity = new JSONObject();
      // For a device that meets no label Google leaves the field out, rather than giving an empty array.
      if (!device.equals("none")) deviceIntegrity.put("deviceRecognitionVerdict", new JSONArray().put(device));
      return new JSONObject().put("requestDetails", requestDetails).put("appIntegrity", appIntegrity)
          .put("deviceIntegrity", deviceIntegrity)
          .put("accountDetails", new JSONObject().put("appLicensingVerdict", licensing));
    }

    synchronized String status() {
      return "simulated Play Integrity (test tokens; Google rejects them); verdict " + verdict() + "; next: "
          + (next == 0 ? "ok" : "error " + next) + "; last request: " + last;
    }
  }
}
