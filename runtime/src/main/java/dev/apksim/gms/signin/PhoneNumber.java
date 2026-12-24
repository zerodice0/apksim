package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** The number the phone number hint offers: `gms signin phone`'s, kept in the slot (in memory in a test run). */
final class PhoneNumber {
  private static final String FILE = "signin-phone";

  private final Gms gms;
  private String number;
  private boolean read;

  private PhoneNumber(Gms gms) {
    this.gms = gms;
  }

  static PhoneNumber of(Gms gms) {
    return gms.state(PhoneNumber.class, () -> new PhoneNumber(gms));
  }

  /** null: the device has no number. */
  synchronized String get() {
    if (!read) {
      read = true;
      Path dir = gms.dir();
      try {
        if (dir != null && Files.exists(dir.resolve(FILE))) {
          String saved = Files.readString(dir.resolve(FILE), StandardCharsets.UTF_8).strip();
          if (!saved.isEmpty()) number = saved;
        }
      } catch (IOException e) {
        gms.log("signin", "not read: " + e);
      }
    }
    return number;
  }

  synchronized void set(String number) {
    this.number = number;
    read = true;
    Path dir = gms.dir();
    if (dir == null) return;
    try {
      if (number == null) Files.deleteIfExists(dir.resolve(FILE));
      else Files.writeString(dir.resolve(FILE), number, StandardCharsets.UTF_8);
    } catch (IOException e) {
      gms.log("signin", "not saved: " + e);
    }
  }
}
