package dev.apksim.gms.safetynet;

import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.function.Consumer;

/**
 * ISafetyNetService as com.google.android.gms:play-services-safetynet 18.1.0's proxy calls it. Google turned
 * attestation and reCAPTCHA down, so they fail as on a device now; Verify Apps still runs, and answers as a device with
 * it on. Sources and dates: docs/internals/play-services.md "SafetyNet".
 */
public final class SafetyNetService implements GmsService {
  private static final String PACKAGE = "com.google.android.gms.safetynet.internal.";
  private static final int NETWORK_ERROR = 7;
  private static final int SAFE_BROWSING_MISSING_API_KEY = 12001;
  private static final int SAFE_BROWSING_API_NOT_AVAILABLE = 12002;
  private static final int SAFE_BROWSING_API_NOT_INITIALIZED = 12009;
  private static final int VERIFY_APPS_NOT_ENABLED = 12005;
  // ISafetyNetCallbacks' transactions.
  private static final int ON_ATTEST = 1;
  private static final int ON_LOOKUP = 3;
  private static final int ON_VERIFY_APPS = 4;
  private static final int ON_RECAPTCHA = 6;
  private static final int ON_HARMFUL_APPS = 8;
  private static final int ON_STATUS = 11;

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(PACKAGE + "ISafetyNetService") {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        SafetyNetState state = SafetyNetState.of(gms);
        switch (code) {
          case 3 -> lookupUri(gms, state, data.readStrongBinder(), data.readString());
          case 4 -> verifyApps(gms, state, "enableVerifyApps", data.readStrongBinder());
          case 5 -> harmfulApps(gms, state, data.readStrongBinder());
          case 6 -> fail(gms, state, "verifyWithRecaptcha", data.readStrongBinder(), ON_RECAPTCHA, NETWORK_ERROR);
          case 7 -> fail(gms, state, "attest", data.readStrongBinder(), ON_ATTEST, NETWORK_ERROR);
          case 12 -> {  // initSafeBrowsing
            IBinder callback = data.readStrongBinder();
            state.browsing(true);
            state.asked("initSafeBrowsing", 0);
            answer(gms, callback, ON_STATUS, 0, out -> {});
          }
          case 13 -> {  // shutdownSafeBrowsing: no callback
            state.browsing(false);
            state.asked("shutdownSafeBrowsing", 0);
          }
          case 14 -> verifyApps(gms, state, "isVerifyAppsEnabled", data.readStrongBinder());
          default -> {
            return false;
          }
        }
        if (!oneway) reply.writeNoException();
        return true;
      }
    };
  }

  /** A status alone, the result left null. */
  private static void fail(Gms gms, SafetyNetState state, String name, IBinder callback, int code, int status) {
    state.asked(name, status);
    answer(gms, callback, code, status, out -> out.writeInt(0));
  }

  /**
   * {@code apiKey}: the call's, else the manifest's com.google.android.safetynet.API_KEY, else empty (the library fills
   * it in). A lookup that lacks nothing is unavailable: nothing reaches Google's threat lists.
   */
  private static void lookupUri(Gms gms, SafetyNetState state, IBinder callback, String apiKey) {
    int status = apiKey == null || apiKey.isEmpty() ? SAFE_BROWSING_MISSING_API_KEY
        : state.browsing() ? SAFE_BROWSING_API_NOT_AVAILABLE : SAFE_BROWSING_API_NOT_INITIALIZED;
    fail(gms, state, "lookupUri", callback, ON_LOOKUP, status);
  }

  /** enableVerifyApps has no dialog to show, so it answers like isVerifyAppsEnabled: as if the user declined it. */
  private static void verifyApps(Gms gms, SafetyNetState state, String name, IBinder callback) {
    boolean enabled = state.verifyApps();
    state.asked(name, 0);
    answer(gms, callback, ON_VERIFY_APPS, 0, out -> out.writeInt(enabled ? 1 : 0));
  }

  private static void harmfulApps(Gms gms, SafetyNetState state, IBinder callback) {
    if (!state.verifyApps()) {
      fail(gms, state, "listHarmfulApps", callback, ON_HARMFUL_APPS, VERIFY_APPS_NOT_ENABLED);
      return;
    }
    List<SafetyNetState.Harmful> apps = state.harmful();
    long scanned = SimClock.currentTimeMillis();
    state.asked("listHarmfulApps", 0);
    // HarmfulAppsData: 2 package, 3 the APK's SHA-256, 4 category. The result: 2 last scan, 3 apps, 4 hours since a
    // scan found one, 5 whether 4 says so.
    answer(gms, callback, ON_HARMFUL_APPS, 0, out -> {
      out.writeInt(1);
      int start = SafeParcel.beginWrite(out);
      SafeParcel.writeLong(out, 2, scanned);
      SafeParcel.writeList(out, 3, apps, (p, app) -> {
        int from = SafeParcel.beginWrite(p);
        SafeParcel.writeString(p, 2, app.packageName());
        SafeParcel.writeBytes(p, 3, sha256(app.packageName()));
        SafeParcel.writeInt(p, 4, app.category());
        SafeParcel.endWrite(p, from);
      });
      SafeParcel.writeInt(out, 4, apps.isEmpty() ? -1 : 0);
      SafeParcel.writeBoolean(out, 5, !apps.isEmpty());
      SafeParcel.endWrite(out, start);
    });
  }

  /** There is no APK to hash: the package name's digest stands in. */
  private static byte[] sha256(String packageName) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(packageName.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void answer(Gms gms, IBinder callback, int code, int status, Consumer<Parcel> result) {
    gms.reply(() -> {
      Parcel data = Wire.call(PACKAGE + "ISafetyNetCallbacks");
      data.writeInt(1);
      Wire.writeStatus(data, new Wire.Status(status, null, null));
      result.accept(data);
      Wire.send(callback, code, data);
    });
  }
}
