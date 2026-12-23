package dev.apksim.gms.fcm;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;

/**
 * {@code /c2dm/register3}: an app's FCM token for a sender, made and deleted as Play services does it, for a device
 * {@link Checkin} made. What identifies the app to current FCM (the Firebase Installations ID and auth token, the
 * Firebase app ID) is in the request the app's own client built; it is forwarded, never made up here.
 *
 * <p>Written from microG GmsCore's {@code org.microg.gms.gcm.RegisterRequest}, {@code PushRegisterManager} and
 * {@code HttpFormClient} (Apache 2.0, commit 998388eba3cc2e09deae4a5387c962e3fc6770e4); no code is copied from it.
 */
public final class Register {
  private static final String HOST = "android.clients.google.com";
  /**
   * The form fields the network tap may keep as they are: what the app is and asks for. Every other field, the device
   * ID and the Installations ID and auth token among them, is blanked, and so is one the client library adds later.
   */
  private static final Set<String> SHOWN_FIELDS = Set.of("app", "cert", "app_ver", "sender", "target_ver", "delete",
      "X-scope", "X-subtype", "X-gcm.topic", "X-gmp_app_id", "X-cliv", "X-gmsv", "X-osv", "X-app_ver",
      "X-app_ver_name");
  /** An answer's `token=` is blanked: only why it was refused and what was deleted are kept. */
  private static final Https.Shown SHOWN = new Https.Shown(
      body -> blanked(body, "&", SHOWN_FIELDS), body -> blanked(body, "\n", Set.of("Error", "deleted")));

  /**
   * `KEY=VALUE` parts split at `separator`, the value of every key not in `kept` replaced. Keys are compared as they
   * are: the kept names are ones URL encoding leaves alone, and a server's answer is not encoded.
   */
  private static byte[] blanked(byte[] body, String separator, Set<String> kept) {
    StringJoiner shown = new StringJoiner(separator);
    for (String part : new String(body, StandardCharsets.UTF_8).split(separator)) {
      int eq = part.indexOf('=');
      shown.add(eq < 0 || kept.contains(part.substring(0, eq)) ? part : part.substring(0, eq + 1) + "REDACTED");
    }
    return shown.toString().getBytes(StandardCharsets.UTF_8);
  }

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
  static String register(Https https, Checkin.Result credentials, Checkin.Device device, App app, String sender,
      Map<String, String> extras) throws IOException {
    Map<String, String> answer = post(https, credentials, device, app, form(credentials, app, sender, extras, false));
    String token = answer.get("token");
    if (token == null || token.isEmpty()) throw new IOException("register3 answered without a token");
    return token;
  }

  /** Deletes what {@link #register} made. */
  static void unregister(Https https, Checkin.Result credentials, Checkin.Device device, App app, String sender,
      Map<String, String> extras) throws IOException {
    Map<String, String> answer = post(https, credentials, device, app, form(credentials, app, sender, extras, true));
    String done = answer.containsKey("deleted") ? answer.get("deleted") : answer.get("token");
    if (done == null
        || !(done.isEmpty() || done.equals(app.packageName()) || done.equals(sender))) {
      throw new IOException("register3 did not confirm the deletion");
    }
  }

  /** The {@code Error=} values that say "not now": the request is worth making again. */
  private static final Set<String> TRANSIENT =
      Set.of("SERVICE_NOT_AVAILABLE", "INTERNAL_SERVER_ERROR", "InternalServerError", "PHONE_REGISTRATION_ERROR");

  /** What became of a deletion: the registrations Google deleted, and those it refused for good. */
  record Deletion(List<Credentials.Registration> deleted, List<Credentials.Registration> refused) {
    /** Those not to ask about again. */
    List<Credentials.Registration> done() {
      List<Credentials.Registration> all = new ArrayList<>(deleted);
      all.addAll(refused);
      return all;
    }
  }

  /**
   * Asks Google to delete each of the app's `registrations`, as Play services does when an app's data goes: no request of
   * the client's is at hand, so the app and the sender name them. One that is in neither list could not be asked, or was
   * told to try later.
   */
  static Deletion deleteAll(Https https, Checkin.Result credentials, Checkin.Device device, App app,
      List<Credentials.Registration> registrations, Consumer<String> log) {
    Deletion deletion = new Deletion(new ArrayList<>(), new ArrayList<>());
    for (Credentials.Registration r : registrations) {
      if (!r.packageName().equals(app.packageName())) continue;
      try {
        unregister(https, credentials, device, app, r.sender(), Map.of());
        log.accept("Google deleted an old token of sender " + r.sender());
        deletion.deleted().add(r);
      } catch (Rejected e) {
        log.accept("Google did not delete an old token of sender " + r.sender() + ": " + e.getMessage());
        if (!TRANSIENT.contains(e.code())) deletion.refused().add(r);
      } catch (IOException e) {
        log.accept("cannot delete an old token of sender " + r.sender() + ": " + e);
      }
    }
    return deletion;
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

  private static Map<String, String> post(Https https, Checkin.Result credentials, Checkin.Device device, App app,
      Map<String, String> form) throws IOException {
    StringBuilder content = new StringBuilder();
    form.forEach((key, value) -> {
      if (content.length() > 0) content.append('&');
      content.append(URLEncoder.encode(key, StandardCharsets.UTF_8)).append('=')
          .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    });
    Https.Response response = https.post(HOST, "/c2dm/register3", Map.of(
        "Content-Type", "application/x-www-form-urlencoded",
        "Authorization", "AidLogin " + credentials.androidId() + ":" + credentials.securityToken(),
        "app", app.packageName(),
        "User-Agent", "Android-GCM/1.5 (" + device.device() + " " + device.buildId() + ")"),
        content.toString().getBytes(StandardCharsets.UTF_8), SHOWN);
    Map<String, String> answer = new LinkedHashMap<>();
    for (String line : new String(response.body(), StandardCharsets.UTF_8).split("\n")) {
      int eq = line.indexOf('=');
      if (eq > 0) answer.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
    }
    // Before the status: a refusal may come as 401.
    String error = answer.get("Error");
    if (error != null) throw new Rejected(error);
    if (response.status() != 200) throw new IOException("register3 failed: HTTP " + response.status());
    return answer;
  }
}
