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
 * {@code <slot>.device/gms/adsid.properties}: the ID is made from a random seed, made at the slot's first launch with
 * the simulation, and the number of resets, so it stays for the data slot and --fresh gives another. A test run keeps
 * nothing and starts from a fixed seed.
 */
public final class AdvertisingId {
  /** What Android 12 and later give an app that may not have the ID. */
  private static final String ZEROS = "00000000-0000-0000-0000-000000000000";
  private static final String PERMISSION = "com.google.android.gms.permission.AD_ID";

  private final Gms gms;
  private Path file;
  private boolean loaded;
  private String seed;
  private int resets;
  private boolean limit;
  /** Whether the device has an AndroidX Advertising ID provider (`gms adsid provider on`). */
  private boolean provider;

  static AdvertisingId of(Gms gms) {
    return gms.state(AdvertisingId.class, () -> new AdvertisingId(gms));
  }

  private AdvertisingId(Gms gms) {
    this.gms = gms;
  }

  /**
   * At each launch: the slot has its seed before any recording's checkpoint copies it, so a replay gives the app the ID
   * it got, however late it first asked.
   */
  public static void keepSeed(Gms gms) {
    AdvertisingId id = of(gms);
    synchronized (id) {
      id.load();
    }
  }

  private void load() {
    if (loaded) return;
    Path dir = gms.dir();
    if (dir == null) {
      seed = "test run";
      loaded = true;
      return;
    }
    file = dir.resolve("adsid.properties");
    Properties kept = new Properties();
    try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      kept.load(in);
      resets = Integer.parseInt(kept.getProperty("resets", "0"));
      limit = Boolean.parseBoolean(kept.getProperty("limit"));
      provider = Boolean.parseBoolean(kept.getProperty("provider"));
      seed = kept.getProperty("seed");
    } catch (NoSuchFileException e) {
      // the slot's first launch
    } catch (IOException | IllegalArgumentException e) {  // a damaged escape or number too
      gms.log("adsid", "cannot read " + file + ", so a new advertising ID: " + e);
    }
    if (seed == null) {
      seed = UUID.randomUUID().toString();
      save();
    }
    loaded = true;
  }

  private void save() {
    if (file == null) return;
    Properties kept = new Properties();
    kept.setProperty("seed", seed);
    kept.setProperty("resets", Integer.toString(resets));
    kept.setProperty("limit", Boolean.toString(limit));
    kept.setProperty("provider", Boolean.toString(provider));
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

  /** Whether this device answers androidx.ads.identifier; not by default, as the phones compared do not. */
  public static boolean provider(Gms gms) {
    AdvertisingId id = of(gms);
    synchronized (id) {
      id.load();
      return id.provider;
    }
  }

  String provider(boolean on) {
    synchronized (this) {
      load();
      provider = on;
      save();
    }
    gms.listServices();  // the package gets or loses the provider's service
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
        + (limit ? "zeros (tracking is limited)" : permitted() ? "it" : "zeros (no " + PERMISSION + " permission)")
        + (provider ? "; AndroidX provider on" : "");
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
