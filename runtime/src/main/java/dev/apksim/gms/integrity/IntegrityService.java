package dev.apksim.gms.integrity;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.GmsGate;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.RestartState;
import dev.apksim.gms.Wire;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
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
  private static final int INTEGRITY_TOKEN_PROVIDER_INVALID = -19;
  /**
   * How long a standard token provider works, on the app's clock. Google publishes no lifetime, only that a provider
   * used "for too long" expires, so this is apksim's own: long enough that no session meets it unasked.
   */
  private static final long PROVIDER_LIFETIME_MS = 24 * 60 * 60 * 1000L;
  /** The errors Google's docs say the GET_INTEGRITY dialogs can fix: network, and Play services missing or old. */
  private static final List<Integer> REMEDIABLE = List.of(-3, -6, -15);

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(PROTOCOL + "IIntegrityService") {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) throws RemoteException {
        switch (code) {
          case 2 -> classic(gms, bundle(data), data.readStrongBinder());  // requestIntegrityToken
          case 3 -> dialog(gms, bundle(data), data.readStrongBinder());  // requestAndShowDialog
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
            case 6 -> dialog(gms, bundle(data), data.readStrongBinder());  // requestAndShowDialog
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
    // The library only checks that the nonce is base64; its length is the Play Store's to check: 16 to 500 decoded
    // bytes, as devices answer, although the library's message says less than 500.
    if (error == 0) error = nonce.length < 16 ? NONCE_TOO_SHORT : nonce.length > 500 ? NONCE_TOO_LONG : 0;
    // The request's bytes as base64url with padding, as Android's URL_SAFE | NO_WRAP encodes them.
    String encoded = Base64.getUrlEncoder().encodeToString(nonce);
    String described = "classic nonce=" + encoded
        + (request.containsKey("cloud.prj") ? " cloudProjectNumber=" + request.getLong("cloud.prj") : "");
    Bundle out = error != 0 ? error(error) : token(gms, state, request, "nonce", encoded, null);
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
      out.putLong("warm.up.sid", state.prepared());
    }
    state.asked("prepare cloudProjectNumber=" + request.getLong("cloud.prj"), error);
    answer(gms, callback, "IExpressIntegrityServiceCallback", 2, out);
  }

  private static void standard(Gms gms, Bundle request, IBinder callback) {
    State state = State.of(gms);
    String hash = request.getString("nonce");  // the request hash, or null
    int error = state.takeError();
    if (error == 0 && state.expired(request.getLong("warm.up.sid"))) error = INTEGRITY_TOKEN_PROVIDER_INVALID;
    if (error == 0 && hash != null && hash.getBytes(StandardCharsets.UTF_8).length > 500) error = REQUEST_HASH_TOO_LONG;
    Bundle out = error != 0 ? error(error)
        : token(gms, state, request, "requestHash", hash, state.kept(request.getLong("warm.up.sid")));
    state.asked("standard requestHash=" + (hash == null ? "none" : hash.replaceAll("\\p{Cntrl}", "?")), error);
    answer(gms, callback, "IExpressIntegrityServiceCallback", 3, out);
  }

  /**
   * The remediation dialog of IntegrityDialogTypeCode {@code dialog.intent.type}: a PendingIntent of the stand-in's
   * screen (DialogActivity) under {@code dialog.intent}. Without one the library answers DIALOG_UNAVAILABLE, for a
   * type it does not know or as `gms integrity next dialog unavailable` asks.
   */
  private static void dialog(Gms gms, Bundle request, IBinder callback) {
    State state = State.of(gms);
    int type = request.getInt("dialog.intent.type");
    String outcome = state.takeDialog();
    Bundle out = new Bundle();
    boolean known = type >= 1 && type <= DialogActivity.NAMES.length;
    String name = known ? DialogActivity.NAMES[type - 1] : "type " + type;
    boolean unavailable = !known || "unavailable".equals(outcome);
    if (unavailable) {
      gms.log("integrity", "dialog " + name + " is not shown: answered DIALOG_UNAVAILABLE");
    } else {
      Intent intent = new Intent(DialogActivity.ACTION).setPackage(GmsGate.VENDING).putExtra("type", type)
          .putExtra("outcome", outcome).putExtra("error", request.getInt("error.to.remediate"));
      out.putParcelable("dialog.intent", PendingIntent.getActivity(gms.app(), (int) state.session(), intent,
          PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }
    state.asked("dialog " + name + (request.containsKey("error.to.remediate")
        ? " for error " + request.getInt("error.to.remediate") : "") + (unavailable ? " unavailable" : ""), 0);
    answer(gms, callback, "IRequestDialogCallback", 2, out);
  }

  private static Bundle error(int code) {
    Bundle bundle = new Bundle();
    bundle.putInt("error", code);
    bundle.putBoolean("is.error.remediable", REMEDIABLE.contains(code));
    return bundle;
  }

  /**
   * A token answer. The token's JSON has the shape of the payload Google's decodeIntegrityToken returns, so a test
   * server can read it the same way after the prefix (Verdict.payload). {@code key} names what binds it to the request:
   * "nonce" (classic) or "requestHash", left out when null. {@code kept}: the standard provider's verdicts, or null.
   */
  private static Bundle token(Gms gms, State state, Bundle request, String key, String value, Map<String, String> kept) {
    // StandardIntegrityVerdictOptOut.APP_ACCESS_RISK = 1, of a standard request.
    List<Integer> optOut = request.getIntegerArrayList("request.verdict.opt.out");
    String json;
    try {
      JSONObject details = new JSONObject().put("requestPackageName", request.getString("package.name"))
          .putOpt(key, value).put("timestampMillis", Long.toString(SimClock.currentTimeMillis()));
      synchronized (state) {
        json = state.verdict.payload(details, gms.app(), kept, optOut != null && optOut.contains(1)).toString();
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);  // only strings, numbers, booleans and arrays of them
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

  /** The verdict `gms integrity` sets, the next answers, the providers and the last request, for this Application. */
  static final class State implements RestartState.Holder {
    /**
     * Numbers the process's providers, tokens and dialogs. Unlike the rest of the state it is not one test's: the app's
     * statics keep a provider across tests, and its number must be one `expire` has passed and no later provider gets.
     */
    private static final AtomicLong SESSIONS = new AtomicLong();

    private final Verdict verdict = new Verdict();

    /** The error the next request gets, or 0. */
    private int next;
    /** How the next dialog ends (`next dialog`), or null to show it. */
    private String nextDialog;
    private String last = "none";
    /** The standard token providers this Application prepared, by warm.up.sid. */
    private final Map<Long, Provider> providers = new HashMap<>();
    /** Providers up to this session are expired (`expire`). */
    private long expiredThrough;

    static State of(Gms gms) {
      return gms.state(State.class, State::new);
    }

    /** The verdict after the assignments, or null when one is not known. Every provider has what a command set. */
    synchronized String verdict(String[] assignments) {
      if (!verdict.set(assignments)) return null;
      providers.values().forEach(p -> p.kept = null);
      List<String> hidden = verdict.hidden(assignments);
      return verdict.describe()
          + (hidden.isEmpty() ? "" : " (not opted in, so not in tokens: " + String.join(",", hidden) + ")");
    }

    synchronized String optIn(String[] assignments) {
      return verdict.optIn(assignments) ? verdict.optedIn() : null;
    }

    /** `next ok` (0) takes both presets back. */
    synchronized void next(int error) {
      next = error;
      if (error == 0) nextDialog = null;
    }

    synchronized void nextDialog(String outcome) {
      nextDialog = outcome;
    }

    private synchronized String takeDialog() {
      String outcome = nextDialog;
      nextDialog = null;
      return outcome;
    }

    /**
     * A successful dialog changes the verdicts for the next classic request and for providers prepared from now on. One
     * prepared before it keeps the verdicts it had: Google says to prepare again for a fresh verdict.
     */
    synchronized void dialogClosed(int type, String outcome) {
      if (outcome.equals("successful")) {
        Map<String, String> before = verdict.snapshot();
        for (Provider p : providers.values()) {
          if (p.kept == null) p.kept = before;
        }
        verdict.remediate(type);
      }
      last = "dialog " + DialogActivity.NAMES[type - 1] + " -> " + outcome;
    }

    private synchronized long prepared() {
      long session = session();
      providers.put(session, new Provider(SimClock.currentTimeMillis()));
      return session;
    }

    /** The verdicts the provider kept from before a dialog, or null. */
    private synchronized Map<String, String> kept(long session) {
      Provider p = providers.get(session);
      return p == null ? null : p.kept;
    }

    /**
     * A provider this Application did not prepare (an earlier test's: the app's statics keep it, as its process does)
     * has no time to count from, so only `expire` ends it.
     */
    private synchronized boolean expired(long session) {
      Provider p = providers.get(session);
      return session <= expiredThrough
          || p != null && SimClock.currentTimeMillis() - p.preparedAt >= PROVIDER_LIFETIME_MS;
    }

    synchronized void expire() {
      expiredThrough = SESSIONS.get();
    }

    @Override
    public synchronized List<String> restartCommands() {
      // `expire` needs nothing: the providers it ends are the process's own and end with it.
      List<String> commands = new ArrayList<>();
      commands.add("gms integrity verdict " + verdict.describe());
      String optedIn = verdict.optedIn();
      if (!optedIn.equals("none")) commands.add("gms integrity optin " + optedIn.replace(",", "=on ") + "=on");
      if (next != 0) commands.add("gms integrity next error " + next);
      if (nextDialog != null) commands.add("gms integrity next dialog " + nextDialog);
      return commands;
    }

    private synchronized int takeError() {
      int error = next;
      next = 0;
      return error;
    }

    private long session() {
      return SESSIONS.incrementAndGet();
    }

    private synchronized void asked(String request, int error) {
      last = request + " -> " + (error == 0 ? "ok" : "error " + error);
    }

    synchronized String status() {
      return "simulated Play Integrity (test tokens; Google rejects them); verdict " + verdict.describe()
          + "; optin: " + verdict.optedIn() + "; next: " + (next == 0 ? "ok" : "error " + next)
          + (nextDialog == null ? "" : ", dialog " + nextDialog) + "; last request: " + last;
    }

    private static final class Provider {
      /** On the app's clock. */
      final long preparedAt;
      /** The verdicts from before a dialog, or null for the current ones. */
      Map<String, String> kept;

      Provider(long preparedAt) {
        this.preparedAt = preparedAt;
      }
    }
  }
}
