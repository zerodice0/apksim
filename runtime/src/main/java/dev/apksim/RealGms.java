package dev.apksim;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.robolectric.Shadows;

/**
 * --play-services real: what Google's own Play services, Play Store and Services Framework need of a device that an app
 * does not. Reached only behind {@link GmsGate#real}. docs/internals/play-services-real.md.
 */
final class RealGms {
  private RealGms() {}

  private static final Map<String, IBinder> BINDERS = new HashMap<>();

  /**
   * ActivityThread.initializeMainlineModules' service managers, which a device sets in every app process and
   * Robolectric leaves null: StatsManager (Google Play services reports statsd atoms) threw a NullPointerException.
   * Each on its own: one already set, or absent from this framework, does not keep the others unset.
   */
  static void beforeAttach(Context context) {
    frameworkPackage(context);
    plainSockets();
    RealGmsTrust.install();
    for (String t : System.getProperty("apksim.dbgTags", "").split(",")) {
      if (!t.isEmpty()) org.robolectric.shadows.ShadowLog.setLoggable(t, android.util.Log.VERBOSE);
    }
    for (String[] s : new String[][] {
        {"android.os.StatsFrameworkInitializer", "setStatsServiceManager", "android.os.StatsServiceManager"},
        {"android.telephony.TelephonyFrameworkInitializer", "setTelephonyServiceManager", "android.os.TelephonyServiceManager"},
        {"android.media.MediaFrameworkInitializer", "setMediaServiceManager", "android.media.MediaServiceManager"},
        {"android.provider.DeviceConfigInitializer", "setDeviceConfigServiceManager", "android.provider.DeviceConfigServiceManager"}}) {
      try {
        ClassLoader l = ClassLoader.getSystemClassLoader();
        Class<?> manager = Class.forName(s[2], true, l);
        var make = manager.getDeclaredConstructor();
        make.setAccessible(true);
        Method set = Class.forName(s[0], true, l).getDeclaredMethod(s[1], manager);
        set.setAccessible(true);
        set.invoke(null, make.newInstance());
      } catch (ReflectiveOperationException | RuntimeException e) {
        // Already set (Robolectric's or apksim's), or not in this framework.
      }
    }
  }

  private static boolean plainSockets;

  /**
   * Play services' Conscrypt reads a socket's descriptor as Socket.impl.fd, as Android keeps it. OpenJDK's Socket holds
   * a SocksSocketImpl that delegates to the NIO one, whose fd field alone is set: the TLS handshake found none ("Socket
   * is closed"), and check-in failed. Sockets made after this hold the NIO impl itself (no SOCKS proxy then).
   */
  @SuppressWarnings("deprecation")
  private static synchronized void plainSockets() {
    if (plainSockets) return;
    plainSockets = true;
    try {
      var impl = Class.forName("sun.nio.ch.NioSocketImpl").getDeclaredConstructor(boolean.class);
      impl.setAccessible(true);
      java.net.Socket.setSocketImplFactory(() -> {
        try {
          return (java.net.SocketImpl) impl.newInstance(false);
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(e);
        }
      });
    } catch (ReflectiveOperationException | java.io.IOException e) {
      System.err.println("[apksim] real Play services: TLS sockets may fail: " + e);
    }
  }

  /** The framework's own package, which every device has and Robolectric's PackageManager does not. */
  private static void frameworkPackage(Context context) {
    var pm = Shadows.shadowOf(context.getPackageManager());
    ApplicationInfo ai = new ApplicationInfo();
    ai.packageName = "android";
    ai.uid = android.os.Process.SYSTEM_UID;
    ai.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
    ai.enabled = true;
    PackageInfo pi = new PackageInfo();
    pi.packageName = "android";
    pi.applicationInfo = ai;
    pm.installPackage(pi);
  }

  /** A binder for a system service Robolectric has none for, or null. */
  static synchronized IBinder service(String name) {
    String iface = switch (name) {
      case "statsmanager" -> "android.os.IStatsManagerService";
      default -> null;
    };
    if (iface == null) return null;
    IBinder made = BINDERS.get(name);
    if (made != null) return made;
    try {
      made = silent(Class.forName(iface, false, ClassLoader.getSystemClassLoader()));
    } catch (ClassNotFoundException e) {
      return null;
    }
    BINDERS.put(name, made);
    return made;
  }

  /** A service that takes every call and answers nothing: false, 0, null. */
  private static IBinder silent(Class<?> iface) {
    Binder binder = new Binder();
    Object[] service = new Object[1];
    service[0] = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, (proxy, method, args) -> {
      if (method.getDeclaringClass() == Object.class) {
        return switch (method.getName()) {
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          default -> iface.getName() + " (apksim)";
        };
      }
      if (method.getName().equals("asBinder")) return binder;
      Class<?> r = method.getReturnType();
      if (!r.isPrimitive() || r == void.class) return null;
      return java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(r, 1), 0);
    });
    binder.attachInterface((IInterface) service[0], iface.getName());
    return binder;
  }
}
