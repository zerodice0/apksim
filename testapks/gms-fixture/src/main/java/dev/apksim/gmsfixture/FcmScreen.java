package dev.apksim.gmsfixture;

import android.Manifest;
import android.content.Context;
import com.google.android.gms.cloudmessaging.Rpc;
import com.google.android.gms.tasks.Task;
import com.google.firebase.installations.FirebaseInstallations;
import com.google.firebase.installations.InstallationTokenResult;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class FcmScreen extends Screen {
  FcmScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.columns = 2;
    activity.button("get token", this::getToken);
    activity.button("request notification permission",
        () -> activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 3));
    // Firebase Installations, which a token request registers with first.
    activity.button("installation id", () -> report("fcm.fid",
        () -> FirebaseInstallations.getInstance().getId(), id -> Report.line("fcm.fid", "ok " + id)));
    activity.button("auth token", () -> authToken("fcm.fis", false));
    activity.button("refresh auth", () -> authToken("fcm.fis-refresh", true));
    activity.button("delete installation", () -> report("fcm.fis-delete",
        () -> FirebaseInstallations.getInstance().delete(), done -> Report.line("fcm.fis-delete", "ok")));
    activity.button("fis through a proxy",
        () -> new Thread(FcmScreen::createThroughProxy, "fixture-fis-proxy").start());
    // Notification delegation: who posts the app's notification messages.
    activity.button("delegation", () -> delegation("fcm.delegation"));
    activity.button("delegation on", () -> delegate(true));
    activity.button("delegation off", () -> delegate(false));
    // What firebase-messaging asks Play services for, to count the notifications it proxied.
    activity.button("retain proxied", () -> report("fcm.retain",
        () -> new Rpc(activity).setRetainProxiedNotifications(true), done -> Report.line("fcm.retain", "ok")));
    activity.button("proxied data", () -> report("fcm.proxied",
        () -> new Rpc(activity).getProxiedNotificationData(), message -> Report.line("fcm.proxied",
            message == null ? "none" : "id=" + message.getMessageId() + " title="
                + message.getIntent().getStringExtra("gcm.notification.title"))));
    Config.initFirebase(activity, activity.getIntent());
    getToken();
  }

  private void delegation(String item) {
    try {
      Report.line(item, "enabled=" + FirebaseMessaging.getInstance().isNotificationDelegationEnabled());
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void delegate(boolean enabled) {
    report("fcm.delegate", () -> FirebaseMessaging.getInstance().setNotificationDelegationEnabled(enabled),
        done -> delegation("fcm.delegate"));
  }

  /** Firebase Installations' create, sent by the app itself through a proxy of its own that nothing listens on. */
  private static void createThroughProxy() {
    try {
      URL url = new URL("https://firebaseinstallations.googleapis.com/v1/projects/gms-fixture-fake/installations");
      HttpURLConnection connection = (HttpURLConnection) url.openConnection(
          new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 9)));
      connection.setConnectTimeout(10_000);
      connection.setReadTimeout(10_000);
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      try (OutputStream out = connection.getOutputStream()) {
        out.write("{\"fid\":\"cFixtureThroughAProxy0\"}".getBytes(StandardCharsets.UTF_8));
      }
      int status = connection.getResponseCode();
      Report.line("fcm.fis-proxy",
          "ok status=" + status + " standIn=" + (connection.getHeaderField("X-Apksim-Stand-In") != null));
    } catch (IOException e) {
      Report.failure("fcm.fis-proxy", e);
    }
  }

  private void authToken(String item, boolean refresh) {
    Supplier<Task<InstallationTokenResult>> call = () -> FirebaseInstallations.getInstance().getToken(refresh);
    report(item, call, result -> {
      String token = result.getToken();
      Report.line(item, "ok prefix=" + token.substring(0, Math.min(12, token.length())) + " hash="
          + Integer.toHexString(token.hashCode()));
    });
  }

  private static <T> void report(String item, Supplier<Task<T>> call, Consumer<T> ok) {
    try {
      call.get().addOnCompleteListener(task -> {
        if (task.isSuccessful()) ok.accept(task.getResult());
        else if (task.getException() != null) Report.failure(item, task.getException());
        else Report.line(item, "canceled");
      });
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void getToken() {
    try {
      FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
        if (task.isSuccessful()) token(activity, "fcm.token", task.getResult());
        else if (task.getException() != null) Report.failure("fcm.token", task.getException());
        else Report.line("fcm.token", "canceled");
      });
    } catch (RuntimeException e) {
      Report.failure("fcm.token", e);
    }
  }

  /** The whole token goes to files/fcm-token.txt; the log gets its first 12 characters. */
  static void token(Context context, String item, String token) {
    try (OutputStream out = context.openFileOutput("fcm-token.txt", Context.MODE_PRIVATE)) {
      out.write(token.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      Report.failure(item, e);
    }
    Report.line(item, "ok prefix=" + token.substring(0, Math.min(12, token.length())) + " length=" + token.length());
  }
}
