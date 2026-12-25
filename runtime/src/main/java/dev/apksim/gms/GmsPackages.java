package dev.apksim.gms;

import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.content.pm.SigningInfo;
import android.os.PatternMatcher;
import android.os.Process;
import android.provider.Settings;
import dev.apksim.GmsGate;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * com.google.android.gms and com.android.vending in the app's PackageManager, as far as the client libraries' checks
 * look: both signed with Google's certificates as on a device, enabled, new enough. `gms availability` puts Play
 * services in another state (Availability).
 */
final class GmsPackages {
  private GmsPackages() {}

  /**
   * `--setting global:apksim_play_versions=old`: the versions apksim answered before, below Play services 26.12.00, from
   * which firebase-messaging can register by installation ID (CloudMessagingService).
   */
  private static final String VERSIONS_SETTING = "apksim_play_versions";

  /**
   * Play services 26.49.34 and Play Store 55.1.15, as on a phone (2026-12-24). The Play Store's is above what Play
   * Integrity's library asks (82380000; 83830000 for a WebView standard request).
   */
  private static final Version GMS = new Version("26.49.34 (260400-000000000)", 264934035L);
  private static final Version VENDING = new Version("55.1.15-34 [0] [PR] 000000000", 85511540L);
  private static final Version OLDER_GMS = new Version("25.47.30 (190400-000000000)", 254730035L);
  private static final Version OLDER_VENDING = new Version("47.3.10-31 [0] [PR] 000000000", 84731030L);
  /** Play services 11.0: older than the 12.4.51 the client libraries require. */
  private static final Version OUTDATED_GMS = new Version("11.0.00 (000300-000000000)", 11_000_000L);

  private record Version(String name, long code) {}

  private record Chosen(boolean older) {}

  /**
   * Whether this launch reports the older versions: asked for, or with real FCM, which answers the library's Messenger
   * protocol and not the registration by installation ID. Chosen as the packages are installed, so that Play services
   * coming back (`gms availability`) has the version the Play Store beside it has.
   */
  private static boolean older(Gms gms) {
    return gms.state(Chosen.class, () -> new Chosen(
        "old".equals(Settings.Global.getString(gms.app().getContentResolver(), VERSIONS_SETTING))
            || "real".equals(GmsGate.fcm()))).older();
  }

  static void add(Gms gms) {
    ShadowPackageManager pm = shadowOf(gms.app().getPackageManager());
    pm.addPackage(playServices(gms, Availability.OK));
    pm.addPackage(info(GmsGate.VENDING, "Google Play Store", older(gms) ? OLDER_VENDING : VENDING, uid() + 1,
        GmsCertificates.FIRST, GmsCertificates.SECOND));
    components(gms);
  }

  // Robolectric draws the app's uid from 10000-19999 in each process: the two packages must never share it.
  private static int uid() {
    return Process.myUid() == 10010 || Process.myUid() == 10011 ? 10012 : 10010;
  }

  /** Play services as {@code code}, one of Availability's, finds it (but for SERVICE_MISSING). */
  private static PackageInfo playServices(Gms gms, int code) {
    Version version = code == Availability.SERVICE_VERSION_UPDATE_REQUIRED ? OUTDATED_GMS : older(gms) ? OLDER_GMS : GMS;
    String[] lineage = {GmsCertificates.FIRST, GmsCertificates.SECOND, GmsCertificates.THIRD};
    if (code == Availability.SERVICE_INVALID) {
      // A certificate that is not Google's: the first, its own signature's last byte changed (it still parses).
      byte[] other = Base64.getDecoder().decode(GmsCertificates.FIRST);
      other[other.length - 1] ^= 1;
      lineage = new String[] {Base64.getEncoder().encodeToString(other)};
    }
    PackageInfo services = info(GmsGate.GMS, "Google Play services", version, uid(), lineage);
    services.applicationInfo.enabled = code != Availability.SERVICE_DISABLED;
    // FCM's client asks whether Play services holds the permission its messages come with.
    services.requestedPermissions = new String[] {"com.google.android.c2dm.permission.SEND"};
    services.requestedPermissionsFlags = new int[] {PackageInfo.REQUESTED_PERMISSION_GRANTED};
    return services;
  }

  /** Replaces Play services with the package of {@code code}; its services go and come back with it. */
  static void services(Gms gms, int code) {
    ShadowPackageManager pm = shadowOf(gms.app().getPackageManager());
    Listed listed = gms.state(Listed.class, Listed::new);
    for (GmsTable.Service row : GmsTable.SERVICES) {
      if (row.pkg().equals(GmsGate.GMS) && listed.remove(row.key())) {
        pm.clearIntentFilterForService(new ComponentName(row.pkg(), row.component()));
      }
    }
    pm.removePackage(GmsGate.GMS);
    if (code != Availability.SERVICE_MISSING) pm.addPackage(playServices(gms, code));
    components(gms);
  }

  /**
   * {@code lineage}: the package's signing certificates, oldest first, the last one the signer now. As on a device,
   * the old {@code signatures} field gives the first, {@code getApkContentsSigners} the last and
   * {@code getSigningCertificateHistory} all of them; a check for any of them passes. A caller gets each only with its
   * flag (ShadowSimPackageManager).
   */
  private static PackageInfo info(String name, String label, Version version, int uid, String... lineage) {
    PackageInfo pi = new PackageInfo();
    pi.packageName = name;
    pi.versionName = version.name();
    pi.setLongVersionCode(version.code());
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

  /**
   * The services that are served now (FCM's and Billing's clients decide by queryIntentServices), and the Play Store's
   * activity for its links, which an app may look for (resolveActivity) before it opens one.
   */
  static void components(Gms gms) {
    PackageManager manager = gms.app().getPackageManager();
    ShadowPackageManager pm = shadowOf(manager);
    Listed listed = gms.state(Listed.class, Listed::new);
    boolean runs = Availability.runs(gms);
    if (listed.add("store-links")) {
      ComponentName name = new ComponentName(GmsGate.VENDING, "com.google.android.finsky.activities.MainActivity");
      pm.addActivityIfNotPresent(name).exported = true;
      IntentFilter links = new IntentFilter(Intent.ACTION_VIEW);
      links.addCategory(Intent.CATEGORY_DEFAULT);
      links.addCategory(Intent.CATEGORY_BROWSABLE);
      links.addDataScheme("https");
      links.addDataAuthority("play.google.com", null);
      links.addDataPath("/store/account/subscriptions", PatternMatcher.PATTERN_LITERAL);
      pm.addIntentFilterForActivity(name, links);
    }
    for (GmsTable.Service row : GmsTable.SERVICES) {
      if (!row.served() || !runs && row.pkg().equals(GmsGate.GMS)) continue;
      if (!GmsTable.enabled(gms, row)) {
        if (listed.remove(row.key())) pm.removeService(new ComponentName(row.pkg(), row.component()));
        continue;
      }
      if (!listed.add(row.key())) continue;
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

    synchronized boolean remove(String key) {
      return keys.remove(key);
    }
  }
}
