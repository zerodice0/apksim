package org.conscrypt;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * apksim's copy of Conscrypt 2.8.0's NativeCryptoJni, ahead of it on the class path: it loads the Mac's library that
 * {@code scripts/build.sh} unpacked into {@code work/runtime}. Conscrypt's own loader unpacks a new copy into the temp
 * folder in every JVM, and macOS checks the code signature of a file it has not loaded before: ~100 ms of every cold
 * launch and standby boot, holding dyld's lock, so the framework's native runtime waited behind it
 * (docs/internals/launch.md "Conscrypt's library"). Without that file (Linux, a check's own class path), or when it does
 * not load (damaged, refused by code signing), it loads as Conscrypt does. Re-copy at a Conscrypt upgrade.
 */
final class NativeCryptoJni {
  private NativeCryptoJni() {}

  static void init() throws UnsatisfiedLinkError {
    String runtime = System.getProperty("apksim.runtime");
    UnsatisfiedLinkError unpacked = null;
    if (runtime != null) {
      File lib = new File(runtime, System.mapLibraryName("conscrypt_openjdk_jni-" + platform()));
      if (lib.isFile()) {
        try {
          System.load(lib.getAbsolutePath());
          return;
        } catch (UnsatisfiedLinkError e) {
          System.err.println("[apksim] " + e.getMessage() + " (loading Conscrypt's own copy instead)");
          unpacked = e;
        }
      }
    }
    List<NativeLibraryLoader.LoadResult> results = new ArrayList<>();
    if (NativeLibraryLoader.loadFirstAvailable(NativeCrypto.class.getClassLoader(), results,
        "conscrypt_openjdk_jni-" + platform(), "conscrypt_openjdk_jni", "conscrypt")) {
      return;
    }
    UnsatisfiedLinkError failed = new UnsatisfiedLinkError("cannot load Conscrypt's native library");
    if (unpacked != null) failed.addSuppressed(unpacked);
    for (NativeLibraryLoader.LoadResult result : results) {
      result.log();
      if (result.error != null) failed.addSuppressed(result.error);
    }
    throw failed;
  }

  private static String platform() {
    return HostProperties.OS.getFileComponent() + "-" + HostProperties.ARCH.getFileComponent();
  }
}
