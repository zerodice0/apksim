package dev.apksim.gms;

import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.content.pm.SigningInfo;
import android.os.Process;
import dev.apksim.GmsGate;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * com.google.android.gms and com.android.vending in the app's PackageManager, as far as the client libraries' checks
 * look: both signed with Google's certificates as on a device, enabled, new enough.
 */
final class GmsPackages {
  private GmsPackages() {}

  /** Play services 25.47.30: above what the client libraries require, and new enough that FCM's later requests come. */
  static final long GMS_VERSION = 254730035L;
  /** Above what Play Integrity's library asks of the Play Store (82380000; 83830000 for a WebView standard request). */
  static final long VENDING_VERSION = 84731030L;

  static void add(Gms gms) {
    // Robolectric draws the app's uid from 10000-19999 in each process: the two packages must never share it.
    int uid = Process.myUid() == 10010 || Process.myUid() == 10011 ? 10012 : 10010;
    PackageInfo services = info(GmsGate.GMS, "Google Play services", "25.47.30 (190400-000000000)", GMS_VERSION, uid,
        GmsCertificates.FIRST, GmsCertificates.SECOND, GmsCertificates.THIRD);
    // FCM's client asks whether Play services holds the permission its messages come with.
    services.requestedPermissions = new String[] {"com.google.android.c2dm.permission.SEND"};
    services.requestedPermissionsFlags = new int[] {PackageInfo.REQUESTED_PERMISSION_GRANTED};
    ShadowPackageManager pm = shadowOf(gms.app().getPackageManager());
    pm.addPackage(services);
    pm.addPackage(info(GmsGate.VENDING, "Google Play Store", "47.3.10-31 [0] [PR] 000000000", VENDING_VERSION, uid + 1,
        GmsCertificates.FIRST, GmsCertificates.SECOND));
    components(gms);
  }

  /**
   * {@code lineage}: the package's signing certificates, oldest first, the last one the signer now. As on a device,
   * the old {@code signatures} field gives the first, {@code getApkContentsSigners} the last and
   * {@code getSigningCertificateHistory} all of them; a check for any of them passes. A caller gets each only with its
   * flag (ShadowSimPackageManager).
   */
  private static PackageInfo info(String name, String label, String versionName, long version, int uid,
      String... lineage) {
    PackageInfo pi = new PackageInfo();
    pi.packageName = name;
    pi.versionName = versionName;
    pi.setLongVersionCode(version);
    pi.applicationInfo = new ApplicationInfo();
    pi.applicationInfo.packageName = name;
    pi.applicationInfo.name = label;
    pi.applicationInfo.enabled = true;
    pi.applicationInfo.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
    pi.applicationInfo.targetSdkVersion = 36;
    pi.applicationInfo.uid = uid;
    Signature[] history = new Signature[lineage.length];
    for (int i = 0; i < lineage.length; i++) history[i] = new Signature(Base64.getDecoder().decode(lineage[i]));
    Signature[] current = {history[history.length - 1]};
    pi.signatures = new Signature[] {history[0]};
    try {
      pi.signingInfo = new SigningInfo(new SigningDetails(current, SigningInfo.VERSION_SIGNING_BLOCK_V3, history));
    } catch (java.security.cert.CertificateException e) {
      throw new IllegalStateException(e);  // constants
    }
    shadowOf(pi.signingInfo).setSignatures(current.clone());
    shadowOf(pi.signingInfo).setPastSigningCertificates(history.clone());
    return pi;
  }

  /** The services that are served now: FCM's and Billing's clients decide by queryIntentServices. */
  static void components(Gms gms) {
    PackageManager manager = gms.app().getPackageManager();
    ShadowPackageManager pm = shadowOf(manager);
    Listed listed = gms.state(Listed.class, Listed::new);
    for (GmsTable.Service row : GmsTable.SERVICES) {
      if (!row.served() || !listed.add(row.key())) continue;
      ComponentName name = new ComponentName(row.pkg(), row.component());
      pm.addServiceIfNotPresent(name).exported = true;
      pm.addIntentFilterForService(name, new IntentFilter(row.action()));
    }
  }

  private static final class Listed {
    private final Set<String> keys = new HashSet<>();

    synchronized boolean add(String key) {
      return keys.add(key);
    }
  }
}
