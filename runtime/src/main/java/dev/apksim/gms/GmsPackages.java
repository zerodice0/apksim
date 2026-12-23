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
 * look: both signed with Google's release certificate, enabled, new enough.
 */
final class GmsPackages {
  private GmsPackages() {}

  /**
   * Google's public release certificate (SHA-1 38918a453d07199354f8b19af05ec6562ced5788). The client libraries compare
   * PackageInfo.signatures with these bytes (they carry them: taken from play-services-basement 18.9.0, and the same
   * value microG's fake signature uses); nothing verifies an APK signature against it. A public value, not a secret.
   */
  private static final String CERTIFICATE =
      "MIIEQzCCAyugAwIBAgIJAMLgh0ZkSjCNMA0GCSqGSIb3DQEBBAUAMHQxCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQH"
      + "Ew1Nb3VudGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDAeFw0wODA4MjEy"
      + "MzEzMzRaFw0zNjAxMDcyMzEzMzRaMHQxCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3VudGFpbiBWaWV3MRQw"
      + "EgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDCCASAwDQYJKoZIhvcNAQEBBQADggENADCCAQgC"
      + "ggEBAKtWLgDYO6IIrgqWbxJOKdoR8qtW0I9Y4sypEwPpt1TTcvZApxsdyxMJZ2JORland2qSGT2y5b+3JKkedxiLDmpHpDsz2WCbdxgxRczfey5Y"
      + "ZnTJ4VZbH0xqWVW/8lGmPav5xVwnIiJS6HXk+BVKZF+JcWjAsb/GEuq/eFdpuzSqeYTcfi6idkyugwfYwXFU1+5fZKUaRKYCwkkFQVfcAs1fXA5V"
      + "+++FGfvjJ/CxURaSxaBvGdGDhfXE28LWuT9ozCl5xw4Yq5OGazvV24mZVSoOO0yZ31j7kYvtwYK6NeADwbSxDdJEqO4k//0zOHKrUiGYXtqw/A0L"
      + "FFtqoZKFjnkCAQOjgdkwgdYwHQYDVR0OBBYEFMd9jMIhF1Ylmn/Tgt9r45jk14alMIGmBgNVHSMEgZ4wgZuAFMd9jMIhF1Ylmn/Tgt9r45jk14al"
      + "oXikdjB0MQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEUMBIGA1UEChMLR29vZ2xlIElu"
      + "Yy4xEDAOBgNVBAsTB0FuZHJvaWQxEDAOBgNVBAMTB0FuZHJvaWSCCQDC4IdGZEowjTAMBgNVHRMEBTADAQH/MA0GCSqGSIb3DQEBBAUAA4IBAQBt"
      + "0lLO74UwLDYKqs6Tm8/yzKkEu116FmH4rkaymUIE0P9KaMftGlMexFlaYjzmB2OxZyl6euNXEsQH8gjwyxCUKRJNexBiGcCEyj6z+a1fuHHvkiaa"
      + "i+KL8W1EyNmgjmyy8AW7P+LLlkR+ho5zEHatRbM/YAnqGcFh5iZBqpknHf1SKMXFh4dd239FJ1jWYfbMDMy3NS5CTMQ2XFI1MvcyUTdZPErjQfTb"
      + "Qe3aDQsQcafEQPD+nqActifKZ0Np0IS9L9kR/wbNvyz6ENwPiTrjV2KRkEjH78ZMcUQXg0L3BYHJ3lc69Vs5Ddf9uUGGMYldX3WfMBEmh/9iFBDA"
      + "aTCK";

  /** Play services 25.47.30: above what the client libraries require, and new enough that FCM's later requests come. */
  static final long GMS_VERSION = 254730035L;
  static final long VENDING_VERSION = 84731030L;

  static void add(Gms gms) {
    // Robolectric draws the app's uid from 10000-19999 in each process: the two packages must never share it.
    int uid = Process.myUid() == 10010 || Process.myUid() == 10011 ? 10012 : 10010;
    PackageInfo services = info(GmsGate.GMS, "Google Play services", "25.47.30 (190400-000000000)", GMS_VERSION, uid);
    // FCM's client asks whether Play services holds the permission its messages come with.
    services.requestedPermissions = new String[] {"com.google.android.c2dm.permission.SEND"};
    services.requestedPermissionsFlags = new int[] {PackageInfo.REQUESTED_PERMISSION_GRANTED};
    ShadowPackageManager pm = shadowOf(gms.app().getPackageManager());
    pm.addPackage(services);
    pm.addPackage(info(GmsGate.VENDING, "Google Play Store", "47.3.10-31 [0] [PR] 000000000", VENDING_VERSION, uid + 1));
    components(gms);
  }

  private static PackageInfo info(String name, String label, String versionName, long version, int uid) {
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
    Signature[] signatures = {new Signature(Base64.getDecoder().decode(CERTIFICATE))};
    pi.signatures = signatures;
    try {
      pi.signingInfo = new SigningInfo(new SigningDetails(signatures, SigningInfo.VERSION_SIGNING_BLOCK_V3));
    } catch (java.security.cert.CertificateException e) {
      throw new IllegalStateException(e);  // the constant above
    }
    shadowOf(pi.signingInfo).setSignatures(signatures.clone());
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
