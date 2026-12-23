package dev.apksim.gms.adid;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import dev.apksim.gms.Gms;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;

/**
 * The simulated device's advertising ID and its limit ad tracking setting, kept in
 * {@code <slot>.device/gms/adsid.properties}: the ID is made from a random seed at its first use and the number of
 * resets, so it stays for the data slot and --fresh gives another. A test run keeps nothing and starts from a fixed seed.
 */
final class AdvertisingId {
  /** What Android 12 and later give an app that may not have the ID. */
  private static final String ZEROS = "00000000-0000-0000-0000-000000000000";
  private static final String PERMISSION = "com.google.android.gms.permission.AD_ID";

  private final Gms gms;
  private Path file;
  private boolean loaded;
  private String seed;
  private int resets;
  private boolean limit;

  static AdvertisingId of(Gms gms) {
    return gms.state(AdvertisingId.class, () -> new AdvertisingId(gms));
  }

  private AdvertisingId(Gms gms) {
    this.gms = gms;
  }

  private void load() {
    if (loaded) return;
    loaded = true;
    Path dir = gms.dir();
    if (dir == null) {
      seed = "test run";
      return;
    }
    file = dir.resolve("adsid.properties");
    Properties kept = new Properties();
    try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      kept.load(in);
    } catch (NoSuchFileException e) {
      // the slot's first use
    } catch (IOException e) {
      gms.log("adsid", "cannot read " + file + ": " + e);
    }
    seed = kept.getProperty("seed");
    resets = Integer.parseInt(kept.getProperty("resets", "0"));
    limit = Boolean.parseBoolean(kept.getProperty("limit"));
    if (seed == null) {
      seed = UUID.randomUUID().toString();
      save();
    }
  }

  private void save() {
    if (file == null) return;
    Properties kept = new Properties();
    kept.setProperty("seed", seed);
    kept.setProperty("resets", Integer.toString(resets));
    kept.setProperty("limit", Boolean.toString(limit));
    try {
      Path temp = file.resolveSibling(file.getFileName() + ".tmp");
      try (Writer out = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
        kept.store(out, null);
      }
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      gms.log("adsid", "cannot save " + file + ": " + e);
    }
  }

  /** The device's ID, whoever asks: a version 4 UUID, as Play services makes them. */
  private String id() {
    load();
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(("apksim-adsid\n" + seed + "\n" + resets).getBytes(StandardCharsets.UTF_8));
      digest[6] = (byte) (digest[6] & 0x0f | 0x40);
      digest[8] = (byte) (digest[8] & 0x3f | 0x80);
      ByteBuffer bytes = ByteBuffer.wrap(digest);
      return new UUID(bytes.getLong(), bytes.getLong()).toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** What getId answers this app: zeros with ad tracking limited, or without the permission an app of Android 13 needs. */
  synchronized String given() {
    load();
    return limit || !permitted() ? ZEROS : id();
  }

  synchronized boolean limit() {
    load();
    return limit;
  }

  synchronized String limit(boolean on) {
    load();
    limit = on;
    save();
    return "ok";
  }

  synchronized String reset() {
    load();
    resets++;
    save();
    return "ok: advertising ID " + id();
  }

  /** `gms adsid`: one line. */
  synchronized String status() {
    String id = id();
    return "advertising ID " + id + "; limit ad tracking " + (limit ? "on" : "off") + "; the app gets "
        + (limit ? "zeros (tracking is limited)" : permitted() ? "it" : "zeros (no " + PERMISSION + " permission)");
  }

  /** An app that targets Android 13 or later must declare the permission (a normal one: declaring it grants it). */
  private boolean permitted() {
    Context app = gms.app();
    if (app.getApplicationInfo().targetSdkVersion < Build.VERSION_CODES.TIRAMISU) return true;
    try {
      String[] asked = app.getPackageManager()
          .getPackageInfo(app.getPackageName(), PackageManager.GET_PERMISSIONS).requestedPermissions;
      return asked != null && Arrays.asList(asked).contains(PERMISSION);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);  // the app's own package
    }
  }
}
