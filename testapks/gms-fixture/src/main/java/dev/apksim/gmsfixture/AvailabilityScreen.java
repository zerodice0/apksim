package dev.apksim.gmsfixture;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class AvailabilityScreen extends Screen {
  private static final int DIALOG = 71, PENDING = 72, RESOLVER = 73;

  AvailabilityScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("check", this::check);
    activity.button("signers", this::signers);
    activity.button("versions", this::versions);
    // What an app does about an error the library calls resolvable: its dialog, its PendingIntent, and the activity the
    // library puts between a ConnectionResult's resolution and the app.
    activity.button("update dialog", () -> GoogleApiAvailability.getInstance()
        .showErrorDialogFragment(activity, ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED, DIALOG));
    activity.button("disabled intent", () -> resolve(ConnectionResult.SERVICE_DISABLED, PENDING));
    activity.button("resolver", this::resolver);
    // The dialog for the code Play services is in now, and the call that does all of it: show it and wait.
    activity.button("fix dialog", () -> GoogleApiAvailability.getInstance().showErrorDialogFragment(
        activity, GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(activity), DIALOG));
    activity.button("make available", () -> GoogleApiAvailability.getInstance()
        .makeGooglePlayServicesAvailable(activity)
        .addOnSuccessListener(done -> Report.line("availability.made", "ok"))
        .addOnFailureListener(e -> Report.failure("availability.made", e)));
    check();
  }

  private void resolve(int code, int request) {
    PendingIntent page = GoogleApiAvailability.getInstance().getErrorResolutionPendingIntent(activity, code, request);
    try {
      activity.startIntentSenderForResult(page.getIntentSender(), request, null, 0, 0, 0);
    } catch (IntentSender.SendIntentException e) {
      Report.failure("availability.resolved", e);
    }
  }

  /** GoogleApiActivity, started as the library starts it (its own factory is obfuscated): with a resolution. */
  private void resolver() {
    PendingIntent resolution = GoogleApiAvailability.getInstance()
        .getErrorResolutionPendingIntent(activity, ConnectionResult.SERVICE_MISSING, RESOLVER);
    activity.startActivityForResult(
        new Intent().setClassName(activity, "com.google.android.gms.common.api.GoogleApiActivity")
            .putExtra("pending_intent", resolution)
            .putExtra("notify_manager", false),
        RESOLVER);
  }

  @Override
  void onResult(int requestCode, int resultCode, Intent data) {
    if (requestCode >= DIALOG && requestCode <= RESOLVER) {
      String how = requestCode == DIALOG ? "dialog" : requestCode == PENDING ? "intent" : "resolver";
      Report.line("availability.resolved", how + " resultCode=" + resultCode);
    }
  }

  /**
   * For Play services and the Play Store: the certificate of the old signatures field, the signer now and the history,
   * each as the first 8 hex digits of its SHA-1, and whether hasSigningCertificate takes the first one.
   */
  private void signers() {
    PackageManager packages = activity.getPackageManager();
    for (String name : new String[] {"com.google.android.gms", "com.android.vending"}) {
      try {
        Signature first = packages.getPackageInfo(name, PackageManager.GET_SIGNATURES).signatures[0];
        PackageInfo info = packages.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES);
        SigningInfo signing = info.signingInfo;
        Report.line("availability.signers", name + " signatures=" + prints(first)
            + " now=" + prints(signing.getApkContentsSigners())
            + " history=" + prints(signing.getSigningCertificateHistory())
            + " past=" + signing.hasPastSigningCertificates()
            + " has-first=" + packages.hasSigningCertificate(name, first.toByteArray(), PackageManager.CERT_INPUT_RAW_X509)
            + " unasked=" + unasked(packages, name, info));
      } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException | RuntimeException e) {
        Report.failure("availability.signers", e);
      }
    }
  }

  /** Whether what was not asked for is left out, as on a device: by getPackageInfo and by getInstalledPackages. */
  private static String unasked(PackageManager packages, String name, PackageInfo signing)
      throws PackageManager.NameNotFoundException {
    PackageInfo plain = packages.getPackageInfo(name, 0);
    PackageInfo old = packages.getPackageInfo(name, PackageManager.GET_SIGNATURES);
    StringBuilder listed = new StringBuilder("missing");
    for (PackageInfo each : packages.getInstalledPackages(0)) {
      if (name.equals(each.packageName)) {
        listed = new StringBuilder().append(each.signatures == null && each.signingInfo == null);
      }
    }
    return (plain.signatures == null && plain.signingInfo == null) + "," + (old.signingInfo == null)
        + "," + (signing.signatures == null) + "," + listed;
  }

  private static String prints(Signature... signatures) throws NoSuchAlgorithmException {
    StringBuilder s = new StringBuilder();
    for (Signature each : signatures) {
      if (s.length() > 0) s.append(',');
      byte[] sha1 = MessageDigest.getInstance("SHA-1").digest(each.toByteArray());
      for (int i = 0; i < 4; i++) s.append(String.format("%02x", sha1[i]));
    }
    return s.toString();
  }

  private void versions() {
    try {
      PackageManager packages = activity.getPackageManager();
      Report.line("availability.versions",
          packages.getPackageInfo("com.google.android.gms", 0).getLongVersionCode() + " "
              + packages.getPackageInfo("com.android.vending", 0).getLongVersionCode());
    } catch (PackageManager.NameNotFoundException e) {
      Report.failure("availability.versions", e);
    }
  }

  private void check() {
    try {
      GoogleApiAvailability api = GoogleApiAvailability.getInstance();
      int code = api.isGooglePlayServicesAvailable(activity);
      Report.line("availability", "code=" + code + " " + api.getErrorString(code)
          + " resolvable=" + api.isUserResolvableError(code));
    } catch (RuntimeException e) {
      Report.failure("availability", e);
    }
  }
}
