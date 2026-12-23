package dev.apksim.gms.fcm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code /c2dm/register3}: an app's FCM token for a sender, made and deleted as Play services does it, for a device
 * {@link Checkin} made. What identifies the app to current FCM (the Firebase Installations ID and auth token, the
 * Firebase app ID) is in the request the app's own client built; it is forwarded, never made up here.
 *
 * <p>Written from microG GmsCore's {@code org.microg.gms.gcm.RegisterRequest}, {@code PushRegisterManager} and
 * {@code HttpFormClient} (Apache 2.0, commit 998388eba3cc2e09deae4a5387c962e3fc6770e4); no code is copied from it.
 */
public final class Register {
  private static final String URL = "https://android.clients.google.com/c2dm/register3";
  private static final int TIMEOUT_MILLIS = 30_000;

  private Register() {}

  /** The app registering: {@code certSha1} is its signing certificate's digest ({@link #certSha1}). */
  public record App(String packageName, String certSha1, int versionCode, String versionName, int targetSdk) {}

  /**
   * The server refused. {@code code} is its {@code Error=} value ({@code INVALID_SENDER},
   * {@code AUTHENTICATION_FAILED}, {@code PHONE_REGISTRATION_ERROR}, ...), which the client library reads as it is.
   * Any other IOException is {@code SERVICE_NOT_AVAILABLE}.
   */
  public static final class Rejected extends IOException {
    private final String code;

    Rejected(String code) {
      super("register3: " + code);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  /** A certificate's SHA-1 as register3 takes it: lower-case hex. */
  public static String certSha1(byte[] der) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(der));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * A token for {@code sender} (also how a topic is subscribed to: {@code gcm.topic} is among the extras).
   * {@code extras} are the string values of the client's request Bundle ({@code scope}, {@code subtype},
   * {@code appid}, {@code gmp_app_id}, {@code Goog-Firebase-Installations-Auth}, {@code cliv}, ...); each is sent
   * as {@code X-KEY}. {@code sender}, {@code delete} and {@code app} among them are ignored.
   */
  public static String register(Checkin.Result credentials, Checkin.Device device, App app, String sender,
      Map<String, String> extras) throws IOException {
    Map<String, String> answer = post(credentials, device, app, form(credentials, app, sender, extras, false));
    String token = answer.get("token");
    if (token == null || token.isEmpty()) throw new IOException("register3 answered without a token");
    return token;
  }

  /** Deletes what {@link #register} made. */
  public static void unregister(Checkin.Result credentials, Checkin.Device device, App app, String sender,
      Map<String, String> extras) throws IOException {
    Map<String, String> answer = post(credentials, device, app, form(credentials, app, sender, extras, true));
    String done = answer.containsKey("deleted") ? answer.get("deleted") : answer.get("token");
    if (done == null
        || !(done.isEmpty() || done.equals(app.packageName()) || done.equals(sender))) {
      throw new IOException("register3 did not confirm the deletion");
    }
  }

  private static Map<String, String> form(Checkin.Result credentials, App app, String sender,
      Map<String, String> extras, boolean delete) {
    Map<String, String> form = new LinkedHashMap<>();
    form.put("app", app.packageName());
    form.put("cert", app.certSha1());
    form.put("app_ver", Integer.toString(app.versionCode()));
    form.put("sender", sender);
    form.put("device", Long.toString(credentials.androidId()));
    form.put("target_ver", Integer.toString(app.targetSdk()));
    if (delete) form.put("delete", "1");
    extras.forEach((key, value) -> {
      if (value != null && !value.isEmpty() && !key.equals("sender") && !key.equals("delete") && !key.equals("app")) {
        form.put("X-" + key, value);
      }
    });
    if (!delete && app.versionName() != null) form.putIfAbsent("X-app_ver_name", app.versionName());
    return form;
  }

  private static Map<String, String> post(Checkin.Result credentials, Checkin.Device device, App app,
      Map<String, String> form) throws IOException {
    StringBuilder content = new StringBuilder();
    form.forEach((key, value) -> {
      if (content.length() > 0) content.append('&');
      content.append(URLEncoder.encode(key, StandardCharsets.UTF_8)).append('=')
          .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    });
    byte[] body = content.toString().getBytes(StandardCharsets.UTF_8);
    HttpURLConnection connection = (HttpURLConnection) URI.create(URL).toURL().openConnection();
    try {
      connection.setConnectTimeout(TIMEOUT_MILLIS);
      connection.setReadTimeout(TIMEOUT_MILLIS);
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(body.length);
      connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
      connection.setRequestProperty("Authorization",
          "AidLogin " + credentials.androidId() + ":" + credentials.securityToken());
      connection.setRequestProperty("app", app.packageName());
      connection.setRequestProperty("User-Agent",
          "Android-GCM/1.5 (" + device.device() + " " + device.buildId() + ")");
      try (OutputStream out = connection.getOutputStream()) {
        out.write(body);
      }
      int status = connection.getResponseCode();
      String text = "";
      try (InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
        if (in != null) text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
      Map<String, String> answer = new LinkedHashMap<>();
      for (String line : text.split("\n")) {
        int eq = line.indexOf('=');
        if (eq > 0) answer.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
      }
      String error = answer.get("Error");
      if (error != null) throw new Rejected(error);
      if (status != 200) throw new IOException("register3 failed: HTTP " + status);
      return answer;
    } finally {
      connection.disconnect();
    }
  }
}
