package dev.apksim;

/**
 * The Play services simulation's switch (--play-services sim, docs/internals/play-services.md): the only symbol of it
 * that code running for every app may touch. Everything under dev.apksim.gms is reached only behind {@link #on}, so
 * that with it off none of those classes loads.
 */
public final class GmsGate {
  public static final String GMS = "com.google.android.gms";
  public static final String VENDING = "com.android.vending";
  public static final String GSF = "com.google.android.gsf";

  private GmsGate() {}

  /** --play-services sim. Read on every call: a standby's JVM must not keep the value it booted with. */
  public static boolean on() {
    return "sim".equals(System.getProperty("apksim.playServices"));
  }

  /**
   * --play-services real: Google's own Play services, Play Store and Services Framework run as apps (no stand-in; no
   * dev.apksim.gms class loads), and apksim answers what they need of a device. Read on every call, as {@link #on}.
   */
  public static boolean real() {
    return "real".equals(System.getProperty("apksim.playServices"));
  }

  /** One of Google's own apps --play-services real runs: Play services, the Play Store, the Services Framework. */
  public static boolean googleApp(String pkg) {
    return GMS.equals(pkg) || VENDING.equals(pkg) || GSF.equals(pkg);
  }

  /** "off", "local" or "real" (--fcm); "off" unless {@link #on}. */
  public static String fcm() {
    String mode = on() ? System.getProperty("apksim.fcm") : null;
    return "local".equals(mode) || "real".equals(mode) ? mode : "off";
  }
}
