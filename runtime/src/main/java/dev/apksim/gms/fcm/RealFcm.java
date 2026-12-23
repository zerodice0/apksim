package dev.apksim.gms.fcm;

import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import dev.apksim.DeviceControls;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import dev.apksim.net.Net;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code --fcm real}: this data slot's anonymous device at Google, the tokens registered for it and the connection its
 * messages arrive on (docs/internals/play-services.md "FCM"). What it keeps is in {@code <slot>.device/gms/private}.
 * Requests to Google are made off the main thread ({@code apksim-gms-iid}, {@code apksim-gms-mcs}); a received message
 * is delivered as {@code push} delivers one. Its logs and status never hold a token, the device ID or its security
 * token.
 */
public final class RealFcm implements RestartState.Holder {
  /** Logins refused in a row before the device is checked in anew. */
  private static final int REFUSALS_BEFORE_CHECKIN = 3;
  /** How long a message waits for the launch to finish, in half seconds. */
  private static final int DELIVERY_TRIES = 60;

  private final Gms gms;
  /** Google's servers, through the proxy the JVM had before the app's code ran. */
  private final Https https = Https.google();
  /**
   * Held while old tokens are deleted and while a registration is made: a deletion names the app and the sender, not the
   * token, so none may be under way once a new token is asked for.
   */
  private final Object deleting = new Object();
  /** This launch has asked for the deletion of what --fresh dropped, and does not again. Guarded by deleting. */
  private boolean deletionTried;
  /** The thread that does so for a slot that connects without a token request was started. */
  private final AtomicBoolean deletionStarted = new AtomicBoolean();
  /** What `gms fcm` says of the deletion `forget-device` asked for, or null. */
  private volatile String forgotten;
  private Credentials store; // guarded by this; null until first used
  private Mcs mcs; // guarded by this
  /** `gms fcm disconnect`, a change of mode, or closed: no connection until `gms fcm connect`. Guarded by this. */
  private boolean held;
  /** Messages that came before the app could take them, oldest first; the main thread's. */
  private final ArrayDeque<Intent> waiting = new ArrayDeque<>();
  /** This launch has replaced a refused device once, and does not again. */
  private volatile boolean checkedInAnew;
  /** What `gms fcm` reports until a login succeeds, or null. */
  private volatile String error;

  static RealFcm of(Gms gms) {
    return gms.state(RealFcm.class, () -> new RealFcm(gms));
  }

  private RealFcm(Gms gms) {
    this.gms = gms;
    Net.onOfflineChange(offline -> reconnect());  // offline: the connection is dropped; online: no waiting to retry
    gms.onClose(this::disconnect);
  }

  private synchronized Credentials store() {
    if (store == null) store = new Credentials(gms.dir().resolve("private"), line -> gms.log("fcm", line));
    return store;
  }

  /**
   * Connects if an earlier launch of this slot registered a token: the client library keeps its token and asks for none
   * again, and messages for it are to arrive. Without a registration nothing is opened. Returns at once.
   */
  public static void resume(Gms gms) {
    RealFcm fcm = of(gms);
    try {
      if (!fcm.store().registrations().isEmpty()) fcm.connect();
      if (!fcm.store().pending().isEmpty() && !fcm.deletionStarted.getAndSet(true)) background(fcm::deletePending);
    } catch (IOException e) {
      gms.log("fcm", "cannot read the saved registration: " + e);
    }
  }

  private static void background(Runnable r) {
    Thread t = new Thread(r, "apksim-gms-unregister");
    t.setDaemon(true);
    t.start();
  }

  /**
   * Deletes at Google what an install before --fresh registered, once a launch. What could not be deleted is left for the
   * next launch.
   */
  private void deletePending() {
    synchronized (deleting) {
      if (deletionTried) return;
      try {
        Credentials store = store();
        // A sender registered since has a new token, which a deletion would take with it.
        for (Credentials.Registration now : store.registrations()) store.removePending(now.packageName(), now.sender());
        List<Credentials.Registration> pending = store.pending();
        if (pending.isEmpty() || Net.offline()) return;
        deletionTried = true;
        Checkin.Result credentials = store.device();
        // Without the device that registered them there is nothing to ask with.
        List<Credentials.Registration> done = credentials == null ? pending
            : Register.deleteAll(https, credentials, device(), app(), pending, line -> gms.log("fcm", line)).done();
        for (Credentials.Registration r : done) store.removePending(r.packageName(), r.sender());
      } catch (IOException | RuntimeException e) {
        gms.log("fcm", "cannot delete the old tokens: " + e);
      }
    }
  }

  private synchronized void connect() {
    if (held || mcs != null) return;
    mcs = new Mcs(https, store(), listener(), () -> !Net.offline());
    mcs.start();
  }

  private synchronized void reconnect() {
    if (mcs != null) mcs.reconnect();
  }

  /** Ends the connection and its thread, until {@link #allow}. */
  synchronized void disconnect() {
    held = true;
    if (mcs != null) mcs.close();
    mcs = null;
  }

  /**
   * `gms fcm forget-device`: the connection ends, and this computer drops the slot's device and its tokens. The next
   * token request checks in as a new one. Google keeps the old device; with `tellGoogle` (--fcm real) it is then asked to
   * delete the tokens, on a thread of its own: the command runs on the main thread and does not wait. The log and
   * `gms fcm` say what became of it. Null when there was no device, else what Google is asked, if anything.
   */
  String forgetDevice(boolean tellGoogle) throws IOException {
    Credentials store;
    Checkin.Result credentials;
    List<Credentials.Registration> tokens;
    synchronized (this) {
      if (mcs != null) mcs.close();
      mcs = null;
      error = null;
      checkedInAnew = false;
      store = store();
      credentials = store.device();
      tokens = new ArrayList<>(store.registrations());
      tokens.addAll(store.pending());
      if (!store.forgetDevice()) return null;
    }
    if (!tellGoogle || credentials == null || tokens.isEmpty()) return "";
    if (Net.offline()) return " (the network is offline: Google is not asked to delete the tokens)";
    Checkin.Device device = device();
    Register.App app = app();
    Checkin.Result old = credentials;
    List<Credentials.Registration> asked = tokens;
    forgotten = "asking Google to delete " + asked.size() + " forgotten token(s)";
    background(() -> {
      synchronized (deleting) {
        Register.Deletion result = Register.deleteAll(https, old, device, app, asked, line -> gms.log("fcm", line));
        forgotten = "forgotten token(s): " + result.deleted().size() + " deleted by Google, " + result.refused().size()
            + " refused, " + (asked.size() - result.done().size()) + " not deleted";
        gms.log("fcm", forgotten);
      }
    });
    return " (asking Google to delete its tokens; `gms fcm` says how that went)";
  }

  /** A `gms fcm disconnect` holds through an app's restart; after `gms fcm mode` there is no connection to hold. */
  @Override
  public synchronized List<String> restartCommands() {
    return held && "real".equals(GmsGate.fcm()) ? List.of("gms fcm disconnect") : List.of();
  }

  /** `gms fcm connect`: false for a slot that has no checked-in device to log in with. */
  boolean allow() throws IOException {
    synchronized (this) {
      held = false;
    }
    if (store().device() == null) return false;
    connect();
    reconnect();
    return true;
  }

  /** The answer to a registration request (IidService). Blocks on requests to Google. */
  Bundle answer(Bundle request) {
    String sender = request.getString("sender");
    String pkg = gms.app().getPackageName();
    Map<String, String> extras = new LinkedHashMap<>();
    for (String key : request.keySet()) {
      String value = request.getString(key);
      if (value != null) extras.put(key, value);
    }
    try {
      if (Net.offline()) throw new IOException("the network is offline");
      Checkin.Device device = device();
      Credentials store = store();
      int generation = store.generation(); // `gms fcm forget-device` may run while the requests below do
      Checkin.Result credentials = Checkin.ensure(https, store, device);
      synchronized (this) {
        if (generation != store.generation()) throw new IOException("the device was forgotten meanwhile");
        connect();
      }
      Register.App app = app();
      boolean topic = extras.containsKey("gcm.topic");
      synchronized (deleting) {
        deletePending();
        if (request.containsKey("delete")) {
          Register.unregister(https, credentials, device, app, sender, extras);
          if (!topic) store.removeRegistration(pkg, sender);
          return IidService.result("unregistered", pkg);
        }
        String token = Register.register(https, credentials, device, app, sender, extras);
        if (!topic) {
          if (!store.saveRegistration(new Credentials.Registration(pkg, sender, token, System.currentTimeMillis()),
              generation)) {
            throw new IOException("the device was forgotten meanwhile");
          }
          store.removePending(pkg, sender);
          gms.log("fcm", "a token was issued for sender " + sender);
        }
        return IidService.result("registration_id", token);
      }
    } catch (Register.Rejected e) {
      gms.log("fcm", e.getMessage());
      return IidService.result("error", e.code());
    } catch (IOException | RuntimeException e) {
      gms.log("fcm", "registration failed: " + e);
      return IidService.result("error", "SERVICE_NOT_AVAILABLE");
    }
  }

  /** `gms fcm`: one line. */
  String status() throws IOException {
    Credentials store = store();
    Checkin.Result device = store.device();
    StringBuilder s = new StringBuilder("fcm real; ");
    if (device == null) {
      s.append("not checked in");
    } else {
      String id = Long.toUnsignedString(device.androidId());
      s.append("checked in (android id …").append(id.substring(Math.max(0, id.length() - 4))).append(')');
    }
    synchronized (this) {
      s.append(held ? ", disconnected by command" : mcs == null ? ", no connection"
          : mcs.connected() ? ", connected" : ", connecting");
    }
    List<Credentials.Registration> registrations = store.registrations();
    if (registrations.isEmpty()) s.append("; no token");
    for (Credentials.Registration r : registrations) {
      s.append("; token ").append(r.token(), 0, Math.min(12, r.token().length())).append("… (sender ")
          .append(r.sender()).append(')');
    }
    String problem = error;
    if (problem != null) s.append("; error: ").append(problem);
    String asked = forgotten;
    if (asked != null) s.append("; ").append(asked);
    return s.toString();
  }

  private Mcs.Listener listener() {
    return new Mcs.Listener() {
      @Override
      public void message(Mcs.Message message) {
        String pkg = gms.app().getPackageName();
        if (!pkg.equals(message.category())) return;
        Intent receive = new Intent("com.google.android.c2dm.intent.RECEIVE").setPackage(pkg);
        message.extras().forEach((key, value) -> {
          switch (value) {
            case String text -> receive.putExtra(key, text);
            case Long number -> receive.putExtra(key, number.longValue());
            case Integer number -> receive.putExtra(key, number.intValue());
            case byte[] bytes -> receive.putExtra(key, bytes);
            default -> throw new IllegalStateException(key);
          }
        });
        gms.log("fcm", "a message from " + message.from());
        gms.onMain(() -> {
          waiting.add(receive);
          if (waiting.size() == 1) deliver(DELIVERY_TRIES); // else a retry is pending, and takes it in turn
        });
      }

      @Override
      public void connected() {
        error = null;
        gms.log("fcm", "connected to Google's push server");
      }

      @Override
      public void disconnected(String reason, long retryInMillis) {
        gms.log("fcm", "disconnected: " + reason + " (next attempt in " + retryInMillis / 1000 + " s)");
      }

      @Override
      public void loginRefused(int consecutive) {
        if (consecutive % REFUSALS_BEFORE_CHECKIN == 0) checkInAnew();
      }
    };
  }

  /**
   * Delivers the waiting messages in the order they came, as `push` does (main thread). Google hands a slot its queued
   * messages at login, which can be before the launch has a running instance to take them: they wait for it.
   */
  private void deliver(int tries) {
    for (Intent receive; (receive = waiting.peek()) != null; waiting.remove()) {
      if (DeviceControls.receivePush(receive)) continue;
      if (tries > 0 && !gms.app().getPackageManager().queryBroadcastReceivers(receive, 0).isEmpty()) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> deliver(tries - 1), 500);
        return;
      }
      gms.log("fcm", "a message was dropped: no running instance, or the app has no FCM receiver");
    }
  }

  /** The device's credentials no longer work: a new device, and the tokens of the old one are forgotten. */
  private void checkInAnew() {
    if (checkedInAnew) {
      error = "Google refuses this device's credentials, also after a new checkin at this launch: launch again";
      gms.log("fcm", error);
      return;
    }
    try {
      Credentials store = store();
      int generation = store.generation();
      if (store.device() == null) return; // forgotten: the next token request checks in
      if (!store.saveDevice(Checkin.request(https, device(), null), generation)) return;
      checkedInAnew = true;
      for (Credentials.Registration r : store.registrations()) store.removeRegistration(r.packageName(), r.sender());
      for (Credentials.Registration r : store.pending()) store.removePending(r.packageName(), r.sender());
      gms.log("fcm", "checked in as a new device; the old tokens receive nothing, the app gets a new one when it asks");
    } catch (IOException e) {
      gms.log("fcm", "cannot check in again: " + e);
    }
  }

  /** The device Google is told about: Build's values as the app sees them. */
  private static Checkin.Device device() {
    return new Checkin.Device(Build.FINGERPRINT, Build.HARDWARE, Build.BRAND, Build.getRadioVersion(), Build.BOOTLOADER,
        Build.TIME / 1000, Build.PRODUCT, Build.DEVICE, Build.VERSION.SDK_INT, Build.MODEL, Build.MANUFACTURER, Build.ID,
        Locale.getDefault().toString(), TimeZone.getDefault().getID());
  }

  private Register.App app() throws IOException {
    Application app = gms.app();
    PackageInfo info;
    try {
      info = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);  // the app's own package
    }
    Signature[] signers = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    if (signers == null || signers.length == 0) throw new IOException("the APK has no signing certificate");
    return new Register.App(info.packageName, Register.certSha1(signers[0].toByteArray()),
        (int) info.getLongVersionCode(), info.versionName, app.getApplicationInfo().targetSdkVersion);
  }
}
