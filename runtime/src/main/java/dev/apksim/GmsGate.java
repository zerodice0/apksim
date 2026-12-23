package dev.apksim;

/**
 * The Play services simulation's switch (--play-services sim, docs/internals/play-services.md): the only symbol of it
 * that code running for every app may touch. Everything under dev.apksim.gms is reached only behind {@link #on}, so
 * that with it off none of those classes loads.
 */
public final class GmsGate {
  public static final String GMS = "com.google.android.gms";
  public static final String VENDING = "com.android.vending";

  private GmsGate() {}

  /** --play-services sim. Read on every call: a standby's JVM must not keep the value it booted with. */
  public static boolean on() {
    return "sim".equals(System.getProperty("apksim.playServices"));
  }

  /** "off", "local" or "real" (--fcm); "off" unless {@link #on}. */
  public static String fcm() {
    String mode = on() ? System.getProperty("apksim.fcm") : null;
    return "local".equals(mode) || "real".equals(mode) ? mode : "off";
  }
}
