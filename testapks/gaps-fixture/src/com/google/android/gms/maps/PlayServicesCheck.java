package com.google.android.gms.maps;

import android.content.Context;
import android.content.pm.PackageManager;

/**
 * Stands in for the Maps SDK's own Google Play services check, which apksim recognises by this package name: like the
 * SDK's (GooglePlayServicesUtil.isGooglePlayServicesAvailable), it asks the package manager for the Play Store
 * (flags 8256) and then for Play services (flags 64), and takes a NameNotFoundException for "missing". Not the SDK:
 * it draws nothing and loads nothing.
 */
public final class PlayServicesCheck {
  private PlayServicesCheck() {}

  /** What each lookup answered, as the fixture says it. */
  public static String run(Context context) {
    PackageManager pm = context.getPackageManager();
    return "Play Store " + lookup(pm, "com.android.vending", 8256) + ", Play services "
        + lookup(pm, "com.google.android.gms", 64);
  }

  private static String lookup(PackageManager pm, String name, int flags) {
    try {
      pm.getPackageInfo(name, flags);
      return "found";
    } catch (PackageManager.NameNotFoundException e) {
      return "missing";
    }
  }
}
