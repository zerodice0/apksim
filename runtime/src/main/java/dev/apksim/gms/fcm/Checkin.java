package dev.apksim.gms.fcm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.security.SecureRandom;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The anonymous Android device checkin: what gives a device the {@code android_id} and {@code security_token} that
 * register3 and MCS authenticate with. No account is sent. Every request registers, or refreshes, a device with
 * Google, so a caller keeps the result ({@link #ensure}) and makes one device per data slot.
 *
 * <p>Written from microG GmsCore's {@code org.microg.gms.checkin.CheckinClient} and {@code checkin.proto}
 * (Apache 2.0, commit 998388eba3cc2e09deae4a5387c962e3fc6770e4); no code is copied from it.
 */
public final class Checkin {
  private static final String URL = "https://android.clients.google.com/checkin";
  /** The digest of no settings, which a first checkin sends. */
  private static final String INITIAL_DIGEST = "1-929a0dca0eee55513280171a8585da7dcd3700f8";
  private static final long REFRESH_AFTER_MILLIS = 7L * 24 * 60 * 60 * 1000;
  private static final int TIMEOUT_MILLIS = 30_000;

  private Checkin() {}

  /**
   * The device the server is told about: {@code android.os.Build}'s values as the app sees them, so the device that
   * registers is the one the app believes it runs on. {@code buildTimeSeconds} is {@code Build.TIME / 1000},
   * {@code buildId} is {@code Build.ID}, {@code locale} is like {@code en_US}, {@code timeZone} a zone ID.
   */
  public record Device(String fingerprint, String hardware, String brand, String radio, String bootloader,
      long buildTimeSeconds, String product, String device, int sdk, String model, String manufacturer,
      String buildId, String locale, String timeZone) {}

  /** A checked-in device. {@code securityToken} is a secret; {@link #toString} leaves it and the ID out. */
  public record Result(long androidId, long securityToken, String digest, long checkedInAtMillis) {
    @Override
    public String toString() {
      return "Checkin.Result[redacted]";
    }
  }

  /**
   * The saved device, checking in and saving first when there is none or it is over seven days old. A failed refresh
   * of a saved device returns the saved one: its credentials still work.
   */
  public static Result ensure(Credentials store, Device device) throws IOException {
    synchronized (Checkin.class) { // not the store: its readers need not wait out a request
      Result saved = store.device();
      if (saved != null && System.currentTimeMillis() - saved.checkedInAtMillis() < REFRESH_AFTER_MILLIS) return saved;
      try {
        Result fresh = request(device, saved);
        store.saveDevice(fresh);
        return fresh;
      } catch (IOException e) {
        if (saved != null) return saved;
        throw e;
      }
    }
  }

  /** One checkin round trip: a new device when {@code previous} is null, else a refresh of that one. */
  public static Result request(Device device, Result previous) throws IOException {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(body)) {
      gzip.write(encode(device, previous, System.currentTimeMillis()));
    }
    HttpURLConnection connection = (HttpURLConnection) URI.create(URL).toURL().openConnection();
    try {
      connection.setConnectTimeout(TIMEOUT_MILLIS);
      connection.setReadTimeout(TIMEOUT_MILLIS);
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(body.size());
      connection.setRequestProperty("Content-Type", "application/x-protobuffer");
      connection.setRequestProperty("Content-Encoding", "gzip");
      connection.setRequestProperty("Accept-Encoding", "gzip");
      connection.setRequestProperty("User-Agent",
          "Android-Checkin/2.0 (" + device.device() + " " + device.buildId() + "); gzip");
      try (OutputStream out = connection.getOutputStream()) {
        body.writeTo(out);
      }
      int status = connection.getResponseCode();
      if (status != 200) throw new IOException("checkin failed: HTTP " + status);
      try (InputStream in = connection.getInputStream()) {
        InputStream plain = "gzip".equalsIgnoreCase(connection.getContentEncoding()) ? new GZIPInputStream(in) : in;
        return decode(plain.readAllBytes(), previous);
      }
    } finally {
      connection.disconnect();
    }
  }

  // CheckinRequest, by checkin.proto's field numbers.
  private static byte[] encode(Device device, Result previous, long now) {
    Proto.Writer build = new Proto.Writer()
        .string(1, device.fingerprint())
        .string(2, device.hardware())
        .string(3, device.brand())
        .string(4, device.radio())
        .string(5, device.bootloader())
        .string(6, "android-google")
        .varint(7, device.buildTimeSeconds())
        .string(9, device.device())
        .varint(10, device.sdk())
        .string(11, device.model())
        .string(12, device.manufacturer())
        .string(13, device.product())
        .varint(14, 0); // otaInstalled
    Proto.Writer event = new Proto.Writer()
        .string(1, previous == null ? "event_log_start" : "system_update")
        .string(2, previous == null ? null : "1536,0,-1,NULL")
        .varint(3, now);
    Proto.Writer checkin = new Proto.Writer()
        .message(1, build)
        .varint(2, previous == null ? 0 : previous.checkedInAtMillis())
        .message(3, event)
        .string(8, "WIFI::")
        .varint(9, 0); // userNumber
    Proto.Writer request = new Proto.Writer()
        .varint(2, previous == null ? 0 : previous.androidId())
        .string(3, previous == null ? INITIAL_DIGEST : previous.digest())
        .message(4, checkin)
        .string(6, device.locale())
        .varint(7, new SecureRandom().nextLong()) // loggingId
        .string(11, "") // accountCookie: no account
        .string(12, device.timeZone())
        .varint(14, 3) // version
        .string(15, "71Q6Rn2DDZl1zPDVaaeEHItd") // otaCert
        .varint(20, previous == null ? 0 : 1); // fragment
    if (previous != null) request.fixed64(13, previous.securityToken());
    return request.toByteArray();
  }

  private static Result decode(byte[] response, Result previous) throws IOException {
    long androidId = 0;
    long securityToken = 0;
    String digest = null;
    Proto.Reader r = new Proto.Reader(response);
    while (r.next()) {
      switch (r.field()) {
        case 4 -> digest = r.string();
        case 7 -> androidId = r.fixed64();
        case 8 -> securityToken = r.fixed64();
        default -> r.skip();
      }
    }
    if (previous != null) {
      if (androidId == 0) androidId = previous.androidId();
      if (securityToken == 0) securityToken = previous.securityToken();
      if (digest == null) digest = previous.digest();
    }
    if (androidId == 0 || securityToken == 0) throw new IOException("checkin answered without device credentials");
    return new Result(androidId, securityToken, digest == null ? INITIAL_DIGEST : digest, System.currentTimeMillis());
  }
}
