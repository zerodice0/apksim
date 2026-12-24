package dev.apksim;

import android.accounts.AccountManager;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;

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
    RealGmsAccounts.install();
    tethering();
    new Handler(Looper.getMainLooper()).post(RealGms::reportUncaught);  // after the app has set its handler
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

  /**
   * Google's apps are privileged system apps on a device: they hold every permission they ask for, and AccountManager's
   * (ACCOUNT_MANAGER, which AccountManagerService holds when it calls their authenticators; here apksim calls them).
   */
  static void grantPrivileged(Application app) {
    String pkg = app.getPackageName();
    if (!GmsGate.GMS.equals(pkg) && !GmsGate.VENDING.equals(pkg) && !"com.google.android.gsf".equals(pkg)) return;
    try {
      String[] asked = app.getPackageManager().getPackageInfo(pkg, PackageManager.GET_PERMISSIONS).requestedPermissions;
      var shadow = (ShadowApplication) org.robolectric.shadow.api.Shadow.extract(app);
      if (asked != null) shadow.grantPermissions(asked);
      shadow.grantPermissions("android.permission.ACCOUNT_MANAGER");
    } catch (PackageManager.NameNotFoundException e) {
      // The running app is installed.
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

  /**
   * The `gms` command under --play-services real, on the Play services instance: {@code gms id} prints the GSF ID that
   * its check-in got (to register an uncertified device with), {@code gms signin} starts Google's own add-account screen
   * as Settings does (AccountManager.addAccount), {@code gms accounts} counts the accounts (no names: the answer is
   * logged).
   */
  static String command(Context app, String[] a) {
    if (!app.getPackageName().equals(GmsGate.GMS)) return "error: gms: run it on the Google Play services instance";
    String sub = a.length > 1 ? a[1] : "id";
    switch (sub) {
      case "id" -> {
        String id = app.getSharedPreferences("Checkin", Context.MODE_PRIVATE).getString("android_id", null);
        return id == null ? "error: no GSF ID yet (check-in has not succeeded; `logcat on` shows it)"
            : "GSF ID " + id + " (register it at https://www.google.com/android/uncertified)";
      }
      case "signin" -> {
        signIn(app);
        return "ok";
      }
      case "accounts" -> {
        return "accounts: " + RealGmsAccounts.accounts(null).length;
      }
      default -> {
        return "error: gms id|signin|accounts";
      }
    }
  }

  /**
   * Play services' uncaught-exception handler kills the process without saying why (its crash report goes to Google):
   * prints the exception first.
   */
  private static void reportUncaught() {
    Thread.UncaughtExceptionHandler app = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
      System.err.println("[apksim] uncaught exception on " + thread.getName() + ":");
      e.printStackTrace();
      if (app != null) app.uncaughtException(thread, e);
    });
  }

  private static void signIn(Context app) {
    AccountManager.get(app).addAccount(RealGmsAccounts.TYPE, null, null, null, null, future -> {
      try {
        Bundle result = future.getResult();
        Intent screen = result.getParcelable(AccountManager.KEY_INTENT, Intent.class);
        if (screen != null) app.startActivity(screen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        else System.err.println("[apksim] gms signin: " + result.keySet());
      } catch (Exception e) {
        System.err.println("[apksim] gms signin: " + e);
      }
    }, new Handler(Looper.getMainLooper()));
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

  /**
   * Robolectric's "tethering" never answers a request, and TetheringManager blocks its caller until it does: a Play
   * services onDestroy asks isTetheringSupported on the main thread, which ended the app as not responding.
   */
  @SuppressWarnings({"unchecked", "rawtypes"})
  private static void tethering() {
    try {
      Class iface = Class.forName("android.net.ITetheringConnector", false, ClassLoader.getSystemClassLoader());
      org.robolectric.shadows.ShadowServiceManager.addBinderService(
          "tethering", iface, silent(iface).queryLocalInterface(iface.getName()));
    } catch (ClassNotFoundException e) {
      // Not in this framework: there is no TetheringManager to block.
    }
  }

  /** Answers a call's result listener (tethering's IIntResultListener) with TETHER_ERROR_UNSUPPORTED. */
  private static void unsupported(Object[] args) throws ReflectiveOperationException {
    if (args == null) return;
    for (Object a : args) {
      if (!(a instanceof IInterface i) || !(i.asBinder() instanceof Binder b)) continue;
      if (!"android.net.IIntResultListener".equals(b.getInterfaceDescriptor())) continue;
      Class.forName("android.net.IIntResultListener", false, ClassLoader.getSystemClassLoader())
          .getMethod("onResult", int.class).invoke(a, 3);
    }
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
      unsupported(args);
      Class<?> r = method.getReturnType();
      if (!r.isPrimitive() || r == void.class) return null;
      return java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(r, 1), 0);
    });
    binder.attachInterface((IInterface) service[0], iface.getName());
    return binder;
  }
}
