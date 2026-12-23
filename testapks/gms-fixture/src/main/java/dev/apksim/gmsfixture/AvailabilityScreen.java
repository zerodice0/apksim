package dev.apksim.gmsfixture;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import com.google.android.gms.common.GoogleApiAvailability;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class AvailabilityScreen extends Screen {
  AvailabilityScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("check", this::check);
    activity.button("signers", this::signers);
    check();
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
            + " has-first=" + packages.hasSigningCertificate(name, first.toByteArray(), PackageManager.CERT_INPUT_RAW_X509));
      } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException | RuntimeException e) {
        Report.failure("availability.signers", e);
      }
    }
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
