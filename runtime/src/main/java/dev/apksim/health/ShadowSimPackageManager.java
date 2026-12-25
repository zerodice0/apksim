package dev.apksim.health;

import android.app.ApplicationPackageManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.content.pm.SigningInfo;
import android.content.res.Resources;
import android.os.Process;
import dev.apksim.serve.ApkSigners;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowApplicationPackageManager;

/**
 * The app's own PackageInfo says which of its permissions are granted (REQUESTED_PERMISSION_GRANTED), as the
 * granted set the app's checkSelfPermission reads. Robolectric keeps the two apart: grants (ShadowApplication's, which
 * the permission prompt, {@code permission grant}, {@code pm grant} and {@code --permissions grant} change) never
 * reached the PackageInfo flags, and AndroidX's HealthConnectClient reads exactly those for
 * {@code getGrantedPermissions()} on API 34+, so an app that had been granted everything still saw nothing granted.
 * {@code PackageManager.checkPermission} of the app's own package answers from that set too (Robolectric: granted,
 * whatever the manifest asks for). It also stamps the app's install
 * times ({@link #stampInstallTime}) and populates the app's own (and a peer's) signing certificates lazily from its APK for
 * {@code GET_SIGNATURES}, {@code GET_SIGNING_CERTIFICATES} and {@code hasSigningCertificate} (issue 800). A
 * getPackageInfo that fails for Play services or the Play Store (or finds --play-services sim's stand-in) is reported
 * to KnownGaps (the Maps SDK's check).
 */
@Implements(value = ApplicationPackageManager.class, isInAndroidSdk = false)
public class ShadowSimPackageManager extends ShadowApplicationPackageManager {
  private record CachedSigners(String apkPath, SigningDetails details) {}
  private static volatile CachedSigners cachedSigners;
  /** The APKs of the apps that run beside this one (SystemLink) by package, and the certificates read from them. */
  private static final Map<String, String> peerApks = new ConcurrentHashMap<>();
  private static final Map<String, SigningDetails> peerSigners = new ConcurrentHashMap<>();

  /** Another app's package is installed: its certificates answer as the app's own do. */
  public static void peerInstalled(String packageName, String apk) {
    peerApks.put(packageName, apk);
  }

  /**
   * The framework's permissions ("android.permission.…"), which a device's "android" package defines and Robolectric's
   * PackageManager lacks: Play services reads ACTIVITY_RECOGNITION's level and refuses every caller when it has none.
   */
  @Implementation
  @Override
  protected PermissionInfo getPermissionInfo(String name, int flags) throws PackageManager.NameNotFoundException {
    try {
      return super.getPermissionInfo(name, flags);
    } catch (PackageManager.NameNotFoundException e) {
      PermissionInfo info = dev.apksim.InstallState.frameworkPermission(name);
      if (info == null) throw e;
      return info;
    }
  }

  /** A framework permission's label and description (PermissionInfo.loadLabel asks "android", with no ApplicationInfo). */
  @Implementation
  @Override
  protected CharSequence getText(String packageName, int resid, ApplicationInfo appInfo) {
    if (appInfo == null && "android".equals(packageName) && resid >>> 24 == 0x01) return Resources.getSystem().getText(resid);
    return super.getText(packageName, resid, appInfo);
  }

  @Implementation
  @Override
  protected PackageInfo getPackageInfo(String packageName, int flags) throws PackageManager.NameNotFoundException {
    syncPackageInfo(packageName);
    PackageInfo pi;
    try {
      pi = super.getPackageInfo(packageName, flags);
    } catch (PackageManager.NameNotFoundException e) {
      trace("getPackageInfo", packageName, Integer.toUnsignedLong(flags), "NameNotFoundException");
      dev.apksim.KnownGaps.playServicesLookup(packageName);
      throw e;
    }
    if (dev.apksim.GmsGate.on()) dev.apksim.KnownGaps.playServicesLookup(packageName);
    hideScreen(pi);
    applySignatures(packageName, Integer.toUnsignedLong(flags), pi);
    onlyAskedSignatures(Integer.toUnsignedLong(flags), pi);
    trace("getPackageInfo", packageName, Integer.toUnsignedLong(flags), "found");
    return pi;
  }

  @Implementation
  @Override
  public java.util.List<PackageInfo> getInstalledPackages(int flags) {
    java.util.List<PackageInfo> all = super.getInstalledPackages(flags);
    for (PackageInfo pi : all) {
      hideScreen(pi);
      onlyAskedSignatures(Integer.toUnsignedLong(flags), pi);
    }
    traceList(Integer.toUnsignedLong(flags), all);
    return all;
  }

  @Implementation(minSdk = 33)
  @Override
  protected java.util.List<PackageInfo> getInstalledPackages(
      @org.robolectric.annotation.ClassName("android.content.pm.PackageManager$PackageInfoFlags") Object flags) {
    java.util.List<PackageInfo> all = super.getInstalledPackages(flags);
    long bits = flags instanceof PackageManager.PackageInfoFlags pif ? pif.getValue() : 0L;
    for (PackageInfo pi : all) {
      hideScreen(pi);
      onlyAskedSignatures(bits, pi);
    }
    traceList(bits, all);
    return all;
  }

  /**
   * --play-services sim's two packages as a device fills them (AOSP PackageInfoUtils): {@code signatures} only with
   * GET_SIGNATURES, {@code signingInfo} only with GET_SIGNING_CERTIFICATES. Robolectric hands back what a package was
   * added with, whatever the flags. {@code pi} is the caller's own copy.
   */
  private static void onlyAskedSignatures(long flags, PackageInfo pi) {
    if (!dev.apksim.GmsGate.on() || pi == null
        || !(dev.apksim.GmsGate.GMS.equals(pi.packageName) || dev.apksim.GmsGate.VENDING.equals(pi.packageName))) return;
    if ((flags & PackageManager.GET_SIGNATURES) == 0) pi.signatures = null;
    if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) == 0) pi.signingInfo = null;
  }

  /**
   * --play-services sim: the stand-in's screen is not one of the app's activities, as a device's screens are Play
   * services'. Robolectric has it in the app's package, which its launch needs.
   */
  private static void hideScreen(PackageInfo pi) {
    if (!dev.apksim.GmsGate.on() || pi.activities == null) return;
    for (int i = 0; i < pi.activities.length; i++) {
      if (!pi.activities[i].name.equals(dev.apksim.gms.GmsActivities.SCREEN_ACTIVITY)) continue;
      android.content.pm.ActivityInfo[] others = new android.content.pm.ActivityInfo[pi.activities.length - 1];
      System.arraycopy(pi.activities, 0, others, 0, i);
      System.arraycopy(pi.activities, i + 1, others, i, others.length - i);
      pi.activities = others;
      return;
    }
  }

  /**
   * The running app once it has its base context, else null. Not RuntimeEnvironment.getApplication(), which builds the
   * Application when there is none yet: asked from the attach of Robolectric's temporary one, which comes before it
   * exists, that built it again inside itself until the stack overflowed. That temporary one, and the app's own before
   * its attach, have no context to answer a package name with.
   */
  private static android.app.Application app() {
    android.app.Application app = android.app.ActivityThread.currentApplication();
    return app == null || app.getBaseContext() == null ? null : app;
  }

  @Implementation
  @Override
  protected int checkPermission(String permission, String packageName) {
    android.app.Application app = app();
    if (app != null && app.getPackageName().equals(packageName)) return app.checkPermission(permission, Process.myPid(), Process.myUid());
    return super.checkPermission(permission, packageName);
  }

  @Implementation(minSdk = 33)
  @Override
  protected PackageInfo getPackageInfo(
      String packageName,
      @org.robolectric.annotation.ClassName("android.content.pm.PackageManager$PackageInfoFlags") Object flags)
      throws PackageManager.NameNotFoundException {
    syncPackageInfo(packageName);
    PackageInfo pi;
    try {
      pi = super.getPackageInfo(packageName, flags);
    } catch (PackageManager.NameNotFoundException e) {
      trace("getPackageInfo", packageName, flags instanceof PackageManager.PackageInfoFlags pif ? pif.getValue() : 0L,
          "NameNotFoundException");
      dev.apksim.KnownGaps.playServicesLookup(packageName);
      throw e;
    }
    if (dev.apksim.GmsGate.on()) dev.apksim.KnownGaps.playServicesLookup(packageName);
    hideScreen(pi);
    long flagBits = flags instanceof PackageManager.PackageInfoFlags pif ? pif.getValue() : 0L;
    applySignatures(packageName, flagBits, pi);
    onlyAskedSignatures(flagBits, pi);
    trace("getPackageInfo", packageName, flagBits, "found");
    return pi;
  }

  /**
   * The package that runs ads SDKs apart from their app, as Google's images name it: ActivityThread asks for it when it
   * launches an activity itself (a tab's, inside a TabActivity), and Robolectric's IPackageManager answers no such call.
   */
  @Implementation(minSdk = 33)
  protected String getSdkSandboxPackageName() {
    return "com.google.android.sdksandbox";
  }

  /**
   * Who installed a package nothing was said about: adb did, so the shell started it and no installer is named, as
   * `adb install` leaves it (Robolectric: NameNotFoundException, "not installed", the app's own package too). One given
   * by setInstallerPackageName is named. What a test set (ShadowPackageManager.setInstallSourceInfo) wins, and a
   * package that is not installed still throws.
   */
  @Implementation(minSdk = 30)
  @Override
  protected @org.robolectric.annotation.ClassName("android.content.pm.InstallSourceInfo") Object getInstallSourceInfo(
      String packageName) throws PackageManager.NameNotFoundException {
    java.util.Map<String, Object> set = org.robolectric.util.ReflectionHelpers.getStaticField(
        org.robolectric.shadows.ShadowPackageManager.class, "packageInstallSourceInfoMap");
    if (set.containsKey(packageName) || getInternalMutablePackageInfo(packageName) == null) {
      try {
        Object info = super.getInstallSourceInfo(packageName);
        if (dev.apksim.QueryTrace.ON) {
          dev.apksim.QueryTrace.log("getInstallSourceInfo(" + packageName + ") = installing "
              + ((android.content.pm.InstallSourceInfo) info).getInstallingPackageName() + " (set by the app or a test)");
        }
        return info;
      } catch (PackageManager.NameNotFoundException e) {
        if (dev.apksim.QueryTrace.ON) dev.apksim.QueryTrace.log("getInstallSourceInfo(" + packageName + ") = NameNotFoundException");
        throw e;
      }
    }
    if (dev.apksim.QueryTrace.ON) {
      dev.apksim.QueryTrace.log("getInstallSourceInfo(" + packageName + ") = initiating com.android.shell, installing "
          + installer(packageName));
    }
    return new android.content.pm.InstallSourceInfo("com.android.shell", null, null, installer(packageName), null,
        android.content.pm.PackageInstaller.PACKAGE_SOURCE_OTHER);
  }

  /** The same for the deprecated getter: null for an installed package nobody named an installer of. */
  @Implementation
  @Override
  protected String getInstallerPackageName(String packageName) {
    String installer;
    try {
      installer = installer(packageName) == null && getInternalMutablePackageInfo(packageName) != null ? null
          : super.getInstallerPackageName(packageName);
    } catch (IllegalArgumentException e) {
      if (dev.apksim.QueryTrace.ON) dev.apksim.QueryTrace.log("getInstallerPackageName(" + packageName + ") = IllegalArgumentException");
      throw e;
    }
    if (dev.apksim.QueryTrace.ON) dev.apksim.QueryTrace.log("getInstallerPackageName(" + packageName + ") = " + installer);
    return installer;
  }

  private static void trace(String call, String packageName, long flags, String answer) {
    if (dev.apksim.QueryTrace.ON) dev.apksim.QueryTrace.log(call + "(" + packageName + ", 0x" + Long.toHexString(flags) + ") = " + answer);
  }

  private static void traceList(long flags, java.util.List<PackageInfo> all) {
    if (!dev.apksim.QueryTrace.ON) return;
    StringBuilder names = new StringBuilder();
    for (PackageInfo pi : all) names.append(names.length() == 0 ? "" : " ").append(pi.packageName);
    dev.apksim.QueryTrace.log("getInstalledPackages(0x" + Long.toHexString(flags) + ") = " + names);
  }

  private static String installer(String packageName) {
    java.util.Map<String, String> set = org.robolectric.util.ReflectionHelpers.getStaticField(
        org.robolectric.shadows.ShadowPackageManager.class, "packageInstallerMap");
    return set.get(packageName);
  }

  /** No instant app: no cookie (Robolectric's IPackageManager throws for the question). */
  @Implementation
  protected byte[] getInstantAppCookie() {
    return new byte[0];
  }

  /** Null unless a test suspended the app with extras (setPackagesSuspended); Robolectric's IPackageManager throws here too. */
  @Implementation(minSdk = 28)
  protected android.os.Bundle getSuspendedPackageAppExtras() {
    android.app.Application app = app();
    PackageSetting self = app == null ? null : getPackageSetting(app.getPackageName());
    android.os.PersistableBundle extras = self == null ? null : self.getSuspendedAppExtras();
    return extras == null ? null : new android.os.Bundle(extras);
  }

  @Implementation(minSdk = 28)
  protected boolean hasSigningCertificate(String packageName, byte[] certificate, int type) {
    boolean has = signedWith(packageName, certificate, type);
    if (dev.apksim.QueryTrace.ON) dev.apksim.QueryTrace.log("hasSigningCertificate(" + packageName + ", type " + type + ") = " + has);
    return has;
  }

  private boolean signedWith(String packageName, byte[] certificate, int type) {
    if (type != PackageManager.CERT_INPUT_RAW_X509 && type != PackageManager.CERT_INPUT_SHA256) {
      throw new IllegalArgumentException("Unknown certificate type " + type);
    }
    if (packageName == null || certificate == null) return false;
    android.app.Application app = app();
    if (app != null) {
      SigningDetails details = signingDetails(app, packageName);
      if (details != null) return matchesCertificate(details, certificate, type);
    }
    PackageInfo info = getInternalMutablePackageInfo(packageName);
    if (info == null) return false;
    if (info.signingInfo != null && info.signingInfo.getSigningDetails() != null) {
      return matchesCertificate(info.signingInfo.getSigningDetails(), certificate, type);
    }
    return false;
  }

  @Implementation(minSdk = 28)
  protected boolean hasSigningCertificate(int uid, byte[] certificate, int type) {
    if (type != PackageManager.CERT_INPUT_RAW_X509 && type != PackageManager.CERT_INPUT_SHA256) {
      throw new IllegalArgumentException("Unknown certificate type " + type);
    }
    android.app.Application app = app();
    if (app == null || certificate == null) return false;
    int ownUid = app.getApplicationInfo() != null ? app.getApplicationInfo().uid : Process.myUid();
    if (uid == ownUid || uid == Process.myUid()) {
      return hasSigningCertificate(app.getPackageName(), certificate, type);
    }
    return false;
  }

  private static boolean matchesCertificate(SigningDetails details, byte[] certificate, int type) {
    return type == PackageManager.CERT_INPUT_RAW_X509
        ? details.hasCertificate(certificate)
        : details.hasSha256Certificate(certificate);
  }

  private static void applySignatures(String packageName, long flags, PackageInfo pi) {
    if (pi == null || packageName == null) return;
    boolean wantLegacy = (flags & PackageManager.GET_SIGNATURES) != 0;
    boolean wantInfo = (flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0;
    if (!wantLegacy && !wantInfo) return;
    android.app.Application app = app();
    if (app == null) return;
    SigningDetails details = signingDetails(app, packageName);
    if (details == null) return;
    Signature[] sigs = details.getSignatures();
    Signature[] past = details.getPastSigningCertificates();
    if (wantLegacy && pi.signatures == null && sigs != null) {
      // As PackageInfoUtils: an app whose key was rotated answers GET_SIGNATURES with the first one. Google's servers
      // know Play services by it.
      pi.signatures = past != null && past.length > 0 ? new Signature[] {past[0]} : sigs.clone();
    }
    if (wantInfo && pi.signingInfo == null) {
      SigningInfo info = new SigningInfo(details);
      if (sigs != null) org.robolectric.Shadows.shadowOf(info).setSignatures(sigs.clone());
      if (past != null) org.robolectric.Shadows.shadowOf(info).setPastSigningCertificates(past.clone());
      pi.signingInfo = info;
    }
  }

  /** The signing details of the app itself, or of an app that runs beside it; null for any other. */
  private static SigningDetails signingDetails(android.app.Application app, String packageName) {
    if (packageName.equals(app.getPackageName())) return ownSigningDetails(app);
    String apk = peerApks.get(packageName);
    return apk == null ? null : peerSigners.computeIfAbsent(apk, ShadowSimPackageManager::loadSigningDetails);
  }

  private static SigningDetails ownSigningDetails(android.app.Application app) {
    String apk = System.getProperty("apksim.apk");
    if ((apk == null || apk.isEmpty()) && app.getApplicationInfo() != null) {
      apk = app.getApplicationInfo().sourceDir;
    }
    if (apk == null || apk.isEmpty()) return null;
    CachedSigners c = cachedSigners;
    if (c != null && apk.equals(c.apkPath())) return c.details();
    SigningDetails loaded = loadSigningDetails(apk);
    cachedSigners = new CachedSigners(apk, loaded);
    return loaded;
  }

  private static SigningDetails loadSigningDetails(String apkPath) {
    try {
      ApkSigners.Certificates parsed = ApkSigners.certificatesOf(Path.of(apkPath));
      if (parsed == null || parsed.certs().isEmpty()) return null;
      Signature[] sigs = parsed.certs().stream().map(Signature::new).toArray(Signature[]::new);
      Signature[] past = parsed.lineage().isEmpty() ? null : parsed.lineage().stream().map(Signature::new).toArray(Signature[]::new);
      int version = switch (parsed.scheme()) {
        case "v3" -> SigningInfo.VERSION_SIGNING_BLOCK_V3;
        case "v2" -> SigningInfo.VERSION_SIGNING_BLOCK_V2;
        default -> SigningInfo.VERSION_JAR;
      };
      return new SigningDetails(sigs, version, past);
    } catch (Exception e) {
      System.err.println("[apksim] APK signing certificates: " + e);
      return null;
    }
  }

  /**
   * As after `adb install`: the app's own PackageInfo gets [millis] as firstInstallTime and lastUpdateTime where they are
   * 0 (Robolectric builds it from the manifest with both 0, so an About screen showed 12/31/69; issue 505). Set once, in
   * InstallState, so getInstalledPackages and the other copies of the internal PackageInfo see it too.
   */
  public static void stampInstallTime(android.app.Application app, long millis) {
    PackageInfo info = ((ShadowSimPackageManager) org.robolectric.shadow.api.Shadow.extract(app.getPackageManager()))
        .getInternalMutablePackageInfo(app.getPackageName());
    if (info == null) return;
    if (info.firstInstallTime == 0) info.firstInstallTime = millis;
    if (info.lastUpdateTime == 0) info.lastUpdateTime = millis;
  }

  /**
   * The storage folders the package manager answers are the ones the app has. A copy of the ApplicationInfo (an
   * application with {@code <meta-data>}) gets a device's own paths from ApplicationInfo.initForUser, and Robolectric
   * puts only dataDir right: its deviceProtectedDataDir was /data/user_de/0/PACKAGE, which is nowhere on the host.
   */
  public static void shareStorage(android.app.Application app) {
    PackageInfo info = ((ShadowSimPackageManager) org.robolectric.shadow.api.Shadow.extract(app.getPackageManager()))
        .getInternalMutablePackageInfo(app.getPackageName());
    android.content.pm.ApplicationInfo own = app.getApplicationInfo();
    if (info == null || info.applicationInfo == null || info.applicationInfo == own) return;
    info.applicationInfo.dataDir = own.dataDir;
    info.applicationInfo.deviceProtectedDataDir = own.deviceProtectedDataDir;
    info.applicationInfo.credentialProtectedDataDir = own.credentialProtectedDataDir;
  }

  private void syncPackageInfo(String packageName) {
    android.app.Application app = app();
    if (app == null || packageName == null || !packageName.equals(app.getPackageName())) return;
    PackageInfo info = getInternalMutablePackageInfo(packageName);
    if (info == null || info.requestedPermissions == null) return;
    if (info.requestedPermissionsFlags == null || info.requestedPermissionsFlags.length != info.requestedPermissions.length) {
      int[] f = new int[info.requestedPermissions.length];
      if (info.requestedPermissionsFlags != null) {
        System.arraycopy(info.requestedPermissionsFlags, 0, f, 0, Math.min(f.length, info.requestedPermissionsFlags.length));
      }
      info.requestedPermissionsFlags = f;
    }
    for (int i = 0; i < info.requestedPermissions.length; i++) {
      String p = info.requestedPermissions[i];
      if (p == null) continue;
      boolean granted = app.checkPermission(p, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
      info.requestedPermissionsFlags[i] = granted
          ? info.requestedPermissionsFlags[i] | PackageInfo.REQUESTED_PERMISSION_GRANTED
          : info.requestedPermissionsFlags[i] & ~PackageInfo.REQUESTED_PERMISSION_GRANTED;
    }
  }
}
