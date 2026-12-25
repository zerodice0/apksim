package dev.apksim.gmsfixture;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.service.notification.StatusBarNotification;
import com.google.android.gms.cloudmessaging.Rpc;
import com.google.android.gms.tasks.Task;
import com.google.firebase.installations.FirebaseInstallations;
import com.google.firebase.installations.InstallationTokenResult;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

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
    // Registration by installation ID (the fidRegistration build, whose manifest opts in): onRegistered gets the ID.
    activity.button("register", () -> report("fcm.register",
        () -> FirebaseMessaging.getInstance().register(), done -> Report.line("fcm.register", "ok")));
    activity.button("unregister", () -> report("fcm.unregister",
        () -> FirebaseMessaging.getInstance().unregister(), done -> Report.line("fcm.unregister", "ok")));
    // Firebase Installations, which a token request registers with first.
    activity.button("installation id", () -> report("fcm.fid",
        () -> FirebaseInstallations.getInstance().getId(), id -> Report.line("fcm.fid", "ok " + id)));
    activity.button("auth token", () -> authToken("fcm.fis", false));
    activity.button("refresh auth", () -> authToken("fcm.fis-refresh", true));
    activity.button("delete installation", () -> report("fcm.fis-delete",
        () -> FirebaseInstallations.getInstance().delete(), done -> Report.line("fcm.fis-delete", "ok")));
    activity.button("fis through a proxy",
        () -> new Thread(FcmScreen::createThroughProxy, "fixture-fis-proxy").start());
    activity.button("fis through a tunnel",
        () -> new Thread(FcmScreen::createThroughTunnel, "fixture-fis-tunnel").start());
    // Notification delegation: who posts the app's notification messages.
    activity.button("delegation", () -> delegation("fcm.delegation"));
    activity.button("delegation on", () -> delegate(true));
    activity.button("delegation off", () -> delegate(false));
    activity.button("notification tags", () -> {
      StringBuilder tags = new StringBuilder();
      for (StatusBarNotification n : activity.getSystemService(NotificationManager.class).getActiveNotifications()) {
        tags.append(' ').append(n.getTag());
      }
      Report.line("fcm.tags", "are" + tags);
    });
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

  /**
   * The same create as OkHttp with a proxy of its own sends it: a CONNECT on a socket to the proxy (one in the app, which
   * only says yes), then TLS layered on that socket.
   */
  private static void createThroughTunnel() {
    String host = "firebaseinstallations.googleapis.com";
    byte[] body = "{\"fid\":\"cFixtureThroughATunnel\"}".getBytes(StandardCharsets.UTF_8);
    try (ServerSocket proxy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      new Thread(() -> accept(proxy), "fixture-connect-proxy").start();
      try (Socket tunnel = new Socket()) {
        tunnel.connect(new InetSocketAddress("127.0.0.1", proxy.getLocalPort()), 10_000);
        tunnel.setSoTimeout(10_000);
        write(tunnel.getOutputStream(), "CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host + ":443\r\n\r\n");
        head(tunnel.getInputStream());
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (SSLSocket tls = (SSLSocket) factory.createSocket(tunnel, host, 443, true)) {
          tls.startHandshake();
          OutputStream out = tls.getOutputStream();
          write(out, "POST /v1/projects/gms-fixture-fake/installations HTTP/1.1\r\nHost: " + host
              + "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n");
          out.write(body);
          out.flush();
          String head = head(tls.getInputStream());
          Report.line("fcm.fis-tunnel", "ok status=" + head.split(" ")[1]
              + " standIn=" + head.contains("X-Apksim-Stand-In"));
        }
      }
    } catch (IOException | RuntimeException e) {
      Report.failure("fcm.fis-tunnel", e);
    }
  }

  private static void accept(ServerSocket proxy) {
    try (Socket client = proxy.accept()) {
      head(client.getInputStream());
      write(client.getOutputStream(), "HTTP/1.1 200 Connection established\r\n\r\n");
    } catch (IOException e) {
      // the client says what it got
    }
  }

  private static void write(OutputStream out, String text) throws IOException {
    out.write(text.getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  /** An HTTP message's head, read to its empty line. */
  private static String head(InputStream in) throws IOException {
    StringBuilder head = new StringBuilder();
    while (!head.toString().endsWith("\r\n\r\n")) {
      int b = in.read();
      if (b < 0) throw new EOFException("closed after " + head.length() + " bytes");
      head.append((char) b);
    }
    return head.toString();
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

  /**
   * The whole token goes to files/fcm-token.txt; the log gets its first 12 characters. The file is renamed into place:
   * getToken and onNewToken write it at once, and the check reads it after either's line.
   */
  static void token(Context context, String item, String token) {
    try {
      File written = File.createTempFile("fcm-token", null, context.getFilesDir());
      try (OutputStream out = new FileOutputStream(written)) {
        out.write(token.getBytes(StandardCharsets.UTF_8));
      }
      if (!written.renameTo(new File(context.getFilesDir(), "fcm-token.txt"))) throw new IOException("not renamed");
    } catch (IOException e) {
      Report.failure(item, e);
    }
    Report.line(item, "ok prefix=" + token.substring(0, Math.min(12, token.length())) + " length=" + token.length());
  }
}
