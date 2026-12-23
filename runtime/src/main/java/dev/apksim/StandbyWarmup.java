package dev.apksim;

import android.app.Activity;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowLooper;

/**
 * What a {@link Standby} runs before it waits: one test with no APK (Robolectric's default application). It builds the
 * sandbox {@link Host} will reuse, loads the native runtime, sets up an application, and runs a minimal NoActionBar
 * activity lifecycle so the framework's Activity/PhoneWindow/ViewRootImpl/Resources paths are warm without inflating
 * ActionBar widgets, View widgets, or RenderThread/HWUI native caches into waiting standbys. Robolectric then resets
 * its state, as between any two tests. No app code is involved. The annotations must match Host's, or Host gets a
 * sandbox of its own.
 */
@RunWith(SimRunner.class)
@Config(sdk = 37)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class StandbyWarmup {
  private static final int ROUNDS = Integer.getInteger("apksim.standbyWarmRounds", 1);

  @Test
  public void warm() {
    android.app.Application app = RuntimeEnvironment.getApplication();
    Timing.detail("warm-app");
    try {
      // What Host sets up for every app (registrations are reset after this test; classes and libraries stay).
      ClassCache.runtimeHash();
      InstallState.warm(app);
      AppLoader.warm();
      conscrypt();
      services(app);
      tls();
    } catch (Exception e) {
      System.err.println("[apksim] standby: warm-up step failed: " + e);
    }
    for (int round = 0; round < ROUNDS; round++) {
      try {
        activityRound(round);
      } catch (Throwable t) {
        // A warm-up that cannot run fully only makes the launch less warm.
        System.err.println("[apksim] standby: warm-up round " + round + " stopped: " + t);
        t.printStackTrace();
        return;
      }
      Timing.detail("warm-round-" + round);
    }
  }

  /**
   * Conscrypt's native library (Robolectric's conscrypt-openjdk), loaded once per process: OkHttp's Android platform
   * asks Conscrypt.isAvailable() when it starts, which loads it (NativeCryptoJni: from work/runtime on the Mac, else
   * unpacked from its jar, ~125 ms). Since
   * running instances create the app's content providers before Application.onCreate, as a device does, that is AndroidX
   * Startup's OkHttp initializer in a launch's first 0.3 s. Only checked: no security provider is installed.
   */
  private static void conscrypt() {
    try {
      Class.forName("org.conscrypt.Conscrypt", true, StandbyWarmup.class.getClassLoader()).getMethod("isAvailable").invoke(null);
    } catch (ReflectiveOperationException | LinkageError e) {
      System.err.println("[apksim] standby: conscrypt: " + e);
    }
  }

  /**
   * The first lookup of these costs a launch's main thread: each makes its Binder proxy classes, and the first network
   * callback reads NetworkInterface's static state (androidx.work starts all of it from a content provider, before
   * Application.onCreate). android.R.styleable is the large table AppCompat's and Material's views are read with. The
   * service objects are the warm-up's and go with Robolectric's reset; the classes and the registered fetchers stay, so
   * what a lookup sets up must not depend on being the process's first (LazySystemServices.onLookup).
   */
  private static void services(android.app.Application app) throws java.net.SocketException, ClassNotFoundException {
    for (String name : new String[] {android.content.Context.CONNECTIVITY_SERVICE, android.content.Context.WIFI_SERVICE,
        android.content.Context.JOB_SCHEDULER_SERVICE, android.content.Context.ALARM_SERVICE,
        android.content.Context.NOTIFICATION_SERVICE}) {
      app.getSystemService(name);
    }
    java.net.NetworkInterface.getNetworkInterfaces();
    Class.forName("android.R$styleable", true, StandbyWarmup.class.getClassLoader());
  }

  /** Held: the JDK keeps its default trust managers only weakly, and the standby's collections clear weak references. */
  private static javax.net.ssl.TrustManager[] trust;

  /**
   * JSSE's one-time work, which an app's first HTTPS client (OkHttp's constructor) otherwise pays for on the main thread:
   * the ~150 root certificates read and parsed, and the TLS classes set up. No socket is opened and no provider
   * installed. A launch that names another javax.net.ssl.trustStore has it read afresh. No SSLEngine is made: that added
   * about 4 MB more to a waiting standby.
   */
  private static void tls() throws java.security.GeneralSecurityException {
    javax.net.ssl.TrustManagerFactory factory =
        javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
    factory.init((java.security.KeyStore) null);
    trust = factory.getTrustManagers();
    javax.net.ssl.SSLContext.getInstance("TLS").init(null, trust, null);
  }

  private static void activityRound(int round) {
    // Minimal NoActionBar activity lifecycle without HwRenderer/RenderThread or View widgets: warms
    // Activity/PhoneWindow/ViewRootImpl/Resources for fast warm first frame while keeping waiting standbys lean.
    ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class);
    controller.get().setTheme(android.R.style.Theme_DeviceDefault_NoActionBar);
    controller.setup().pause().stop().destroy();
    ShadowLooper.idleMainLooper();
    if (round == 0) Timing.detail("warm-first-activity");
  }
}
