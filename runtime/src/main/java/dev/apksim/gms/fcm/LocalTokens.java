package dev.apksim.gms.fcm;

import android.os.Bundle;
import dev.apksim.gms.Gms;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Properties;

/**
 * {@code --fcm local}'s tokens: made from the package, the sender, the app's installation ID and a generation that
 * deleting a token raises, so the same install in the same slot gets the same token again, and no server knows it.
 * The generations and subscribed topics are kept in {@code <slot>.device/gms/fcm-local.properties} (nothing secret),
 * in a test run in memory only.
 */
final class LocalTokens {
  private final Gms gms;
  private Path file;
  /** {@code generation|SENDER} to a number, {@code topic|SENDER|TOPIC} to nothing; null until first used. */
  private Properties kept;
  /** The last token given out at this launch, for `gms fcm`. */
  private String last;

  static LocalTokens of(Gms gms) {
    return gms.state(LocalTokens.class, () -> new LocalTokens(gms));
  }

  private LocalTokens(Gms gms) {
    this.gms = gms;
  }

  private void load() {
    if (kept != null) return;
    kept = new Properties();
    Path dir = gms.dir();  // made here, on the first request
    if (dir == null) return;
    file = dir.resolve("fcm-local.properties");
    try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      kept.load(in);
    } catch (NoSuchFileException e) {
      // nothing deleted or subscribed yet
    } catch (IOException e) {
      gms.log("fcm", "cannot read " + file + ": " + e);
    }
  }

  /** The answer to a registration request (IidService). */
  synchronized Bundle answer(Bundle request) {
    String sender = request.getString("sender");
    String topic = request.getString("gcm.topic");
    String pkg = gms.app().getPackageName();
    load();
    if (request.containsKey("delete")) {
      if (topic != null) kept.remove("topic|" + sender + "|" + topic);
      else kept.setProperty("generation|" + sender, Integer.toString(generation(sender) + 1));
      save();
      return IidService.result("unregistered", pkg);
    }
    if (topic != null && kept.setProperty("topic|" + sender + "|" + topic, "") == null) save();
    String installation = request.getString("appid", "apksim");
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(
          String.join("\n", pkg, sender, installation, Integer.toString(generation(sender)))
              .getBytes(StandardCharsets.UTF_8));
      last = installation + ":APA91b" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
      return IidService.result("registration_id", last);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A registration by installation ID (CloudMessagingService): that ID is the token the app has. */
  synchronized void registered(String installation) {
    last = installation;
  }

  /** `gms fcm`: one line. */
  synchronized String status() {
    return "fcm local; "
        + (last == null ? "no token request at this launch" : "token " + last.substring(0, Math.min(12, last.length())) + "…");
  }

  private int generation(String sender) {
    return Integer.parseInt(kept.getProperty("generation|" + sender, "0"));
  }

  private void save() {
    if (file == null) return;
    try {
      Path temp = file.resolveSibling(file.getFileName() + ".tmp");
      try (Writer out = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
        kept.store(out, null);
      }
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      gms.log("fcm", "cannot save " + file + ": " + e);
    }
  }
}
