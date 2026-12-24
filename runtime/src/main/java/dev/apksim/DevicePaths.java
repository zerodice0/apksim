package dev.apksim;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * External storage at a device's path: the app is told /storage/emulated/0 (Environment, the app's external folders),
 * and native/devicepaths.c, in front of libc in an instance's JVM (the launcher's DYLD_INSERT_LIBRARIES or LD_PRELOAD),
 * sends every file call on that path, or /sdcard, to the data slot's sdcard folder on the host. Before, the app was
 * told that host folder (/Users/NAME/.apksim/cache/data/PKG/crawl-0.device/sdcard), and showed it: a "data folder"
 * setting differed between instances and named the host's user.
 *
 * <p>Only when the library is in the process and a marker written to the slot's folder is found at the mapped path:
 * otherwise (an older launcher, another way of starting the JVM, {@code APKSIM_DEVICE_PATHS=0}, which launches cold,
 * {@code -Dapksim.devicePaths=false}) the app is told the host folder, as before, with a line on stderr unless it was
 * asked for. apksim's own code (adb sync, a tab's file pushes, seeds) keeps using host paths.
 */
public final class DevicePaths {
  /** What the app sees as its external storage. */
  public static final String ROOT = "/storage/emulated/0";

  private DevicePaths() {}

  /** The app was told {@link #ROOT} (the mapping came up): else it has the host folder, and nothing is mapped either way. */
  private static volatile boolean mapped;

  /**
   * A path the app was told ({@link #ROOT}, /storage/self/primary, /sdcard, and what is below them) as the host path
   * it reaches, for a process that is not this one and so has no libc mapping (WebKit's, for a file: URL); any other
   * path as it is, and the same when external storage is not mapped (the app was told the host folder then).
   */
  public static String toHost(String path) {
    Path device = SlotDevice.currentDir();
    if (path == null || device == null || !mapped) return path;
    for (String prefix : new String[] {ROOT, "/storage/self/primary", "/sdcard"}) {
      if (path.equals(prefix) || path.startsWith(prefix + "/")) {
        return device.resolve("sdcard").toAbsolutePath() + path.substring(prefix.length());
      }
    }
    return path;
  }

  /**
   * The other way, for a file: URL a WebKit process reports: a file under the data slot's sdcard folder is at
   * {@link #ROOT} for the app (the host folder, and the host's user name in it, are not the app's to see). Any other URL as it is.
   */
  public static String fromHost(String url) {
    Path device = SlotDevice.currentDir();
    if (url == null || device == null || !mapped || !url.regionMatches(true, 0, "file://", 0, 7)) return url;
    Path sdcard = device.resolve("sdcard").toAbsolutePath();
    java.util.List<String> roots = new java.util.ArrayList<>();
    roots.add(sdcard.toString());
    try {
      roots.add(sdcard.toRealPath().toString());
      roots.add(new java.net.URI("file", null, sdcard.toString(), null).getRawPath());
      roots.add(new java.net.URI("file", null, sdcard.toRealPath().toString(), null).getRawPath());
    } catch (java.io.IOException | java.net.URISyntaxException e) {
      // the names it has
    }
    String path = url.substring(7);
    for (String root : roots) {
      if (path.equals(root) || path.startsWith(root + "/")) return "file://" + ROOT + path.substring(root.length());
    }
    return url;
  }

  private static native boolean nativePreloaded();

  private static native boolean nativeMap(String folder, String skeleton);

  private static native boolean nativeSystemFonts(String folder);

  private static native boolean nativeSystemCerts(String folder);

  private static native boolean nativeProc(String folder);

  /**
   * /proc/cpuinfo and this process's /proc/self/statm, for every file call of this process, as a device has them: a Mac
   * has no /proc, and an app's engine reads both (Flutter's). On Linux the kernel's own answer. Nothing without the
   * library in front of libc, or with {@code -Dapksim.devicePaths=false} or {@code APKSIM_DEVICE_PATHS=0}.
   */
  static synchronized void proc() {
    if (!HostOs.MAC || "false".equals(System.getProperty("apksim.devicePaths")) || "0".equals(System.getenv("APKSIM_DEVICE_PATHS"))) {
      return;
    }
    try {
      System.load(HostOs.runtimeLib("libdevicepaths").toString());
      if (nativePreloaded()) nativeProc(Files.createDirectories(Storage.scratch().resolve("proc")).toAbsolutePath().toString());
    } catch (Throwable e) {
      // no library: no /proc, as before
    }
  }

  /**
   * /system/fonts and /system/etc/fonts.xml, for every file call of this process, are [fonts] (the runtime's fonts
   * folder) and the fonts.xml in it, which names its files, as a device's does. An app's native text engine reads
   * them (Flutter's, through Skia's Android font manager) and has no other fonts. Nothing without the library in front
   * of libc, or with {@code -Dapksim.devicePaths=false} or {@code APKSIM_DEVICE_PATHS=0}.
   */
  static synchronized void systemFonts(Path fonts) {
    if ("false".equals(System.getProperty("apksim.devicePaths")) || "0".equals(System.getenv("APKSIM_DEVICE_PATHS"))) {
      return;
    }
    try {
      System.load(HostOs.runtimeLib("libdevicepaths").toString());
      if (nativePreloaded()) nativeSystemFonts(fonts.toAbsolutePath().toString());
    } catch (Throwable e) {
      // no library: native code finds no system fonts, as before
    }
  }

  /**
   * /system/etc/security/cacerts and /apex/com.android.conscrypt/cacerts, for every file call of this process, are
   * [certs] (the runtime's root certificates folder, Android's layout: scripts/gen-cacerts.java). An app's native TLS
   * reads them (Dart's dart:io in a Flutter app, through BoringSSL's hash-directory lookup) and trusts nothing else.
   * Mapped whether or not the folder is there at this moment: the mapping holds the path, and scripts/gen-cacerts.java
   * replaces the folder with two renames, between which it is briefly missing (a launch then would otherwise lose the
   * mapping for good). With no folder at all an app finds no files at those paths, as without the mapping. Nothing
   * without the library in front of libc, or with {@code -Dapksim.devicePaths=false} or {@code APKSIM_DEVICE_PATHS=0}.
   */
  static synchronized void systemCerts(Path certs) {
    if ("false".equals(System.getProperty("apksim.devicePaths")) || "0".equals(System.getenv("APKSIM_DEVICE_PATHS"))) {
      return;
    }
    try {
      System.load(HostOs.runtimeLib("libdevicepaths").toString());
      if (nativePreloaded()) nativeSystemCerts(certs.toAbsolutePath().toString());
    } catch (Throwable e) {
      // no library: native TLS finds no root certificates, as before
    }
  }

  /**
   * Maps the device prefixes to [sdcard] (the slot's sdcard folder, which exists) for this process, and the rest of
   * /storage to a skeleton in the scratch folder (storage/emulated/0 and storage/self/primary, empty), so its ancestors
   * exist as on a device. True when the app may be told {@link #ROOT}: file calls on it now reach [sdcard]. When the
   * mapping was wanted and does not come up, one stderr line says why: the app then sees the host folder.
   */
  static synchronized boolean map(Path sdcard) {
    if ("false".equals(System.getProperty("apksim.devicePaths")) || "0".equals(System.getenv("APKSIM_DEVICE_PATHS"))) {
      return false;
    }
    String skeleton = null;
    try {
      Path root = Storage.scratch().resolve("device-root");
      Files.createDirectories(root.resolve("storage/emulated/0"));
      Files.createDirectories(root.resolve("storage/self/primary"));
      skeleton = root.toAbsolutePath().toString();
    } catch (Exception e) {
      // no ancestors: /storage and /storage/emulated do not exist, the rest works
    }
    try {
      System.load(HostOs.runtimeLib("libdevicepaths").toString());
      if (!nativePreloaded()) return off("the launcher did not put libdevicepaths in front of libc");
      if (!nativeMap(sdcard.toAbsolutePath().toString(), skeleton)) return off("the slot's folder could not be named");
    } catch (Throwable e) {
      return off("no libdevicepaths (" + e.getMessage() + "): run scripts/build-native.sh");
    }
    // The library rewrites calls only if the process started with it: a probe through the JDK's own file calls, with
    // a marker written through the host path, so a /storage/emulated/0 that happens to exist on the host is not taken.
    Path marker = sdcard.resolve(".apksim-device-paths-" + ProcessHandle.current().pid());
    try {
      Files.writeString(marker, "");
      boolean seen = new File(ROOT, marker.getFileName().toString()).exists();
      Files.deleteIfExists(marker);
      if (seen) {
        mapped = true;
        return true;
      }
    } catch (Exception e) {
      // not seen
    }
    try {
      nativeMap(null, null);
    } catch (Throwable ignored) {
      // nothing mapped either way
    }
    return off("file calls on " + ROOT + " did not reach the slot (dyld or ld.so ignored the library?)");
  }

  private static boolean off(String why) {
    System.err.println("[apksim] device paths off: " + why + "; the app sees its external storage at the host folder");
    return false;
  }
}
