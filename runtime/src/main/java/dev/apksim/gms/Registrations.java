package dev.apksim.gms;

import android.app.PendingIntent;
import dev.apksim.SimClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The registrations a device's Play services holds whether or not the app's process runs: geofences, PendingIntent
 * location updates, activity recognition and sleep requests. Kept in {@code <slot>.device/gms/registrations} (the lines
 * of RestartState), written when they change and made again at the next launch of the same APK. As on a device they go
 * with the app's data (--fresh) and with an update (another APK); apksim has no reboot. A test run keeps none.
 */
public final class Registrations implements java.io.Flushable {
  public static final String FILE = "registrations";
  /** The file's first line: raised when a holder's fields change, so an older line is never read as the new form. */
  private static final String FORMAT = "format 1";

  private final Gms gms;
  private volatile boolean dirty;
  private Path file;
  private String apk;
  /** The PendingIntents of the lines last written, as they were then. */
  private Map<PendingIntent, byte[]> sent = Map.of();
  /** What could not be written, each said once: the file is written again at every change. */
  private final Set<String> leftOut = new HashSet<>();

  private Registrations(Gms gms) {
    this.gms = gms;
  }

  private static Registrations of(Gms gms) {
    return gms.state(Registrations.class, () -> new Registrations(gms));
  }

  /** A registration was made, dropped or moved on: written at the next flush. */
  public static void changed(Gms gms) {
    of(gms).dirty = true;
  }

  /**
   * Once a launch, after RestartState: {@code apk} identifies the app's APK. With {@code restore}, a launch that is
   * neither an app's restart nor a replay (those have them from the restart state), the kept ones are made again.
   */
  public static void install(String apk, boolean restore) {
    Gms gms = Gms.current();
    Path dir = gms.dir();
    if (dir == null) return;
    Registrations registrations = of(gms);
    synchronized (registrations) {
      registrations.apk = apk;
      registrations.file = dir.resolve(FILE);
      if (restore) registrations.restore();
      registrations.dirty = true;  // what is held now, which may be nothing
    }
  }

  private void restore() {
    List<String> lines;
    try {
      lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    } catch (NoSuchFileException e) {
      return;
    } catch (IOException e) {
      gms.log("state", "registrations not restored: " + e);
      return;
    }
    if (lines.size() < 3 || !lines.get(0).startsWith("format ") || !lines.get(1).startsWith("apk ")) {
      damaged();
    } else if (!lines.get(0).equals(FORMAT)) {
      gms.log("state", "registrations not restored: another version of apksim wrote them");
    } else if (!lines.get(1).equals("apk " + apk)) {
      gms.log("state", "the app was updated: its registrations with Play services are gone");
    } else {
      long ms;
      try {
        ms = Math.max(0, SimClock.currentTimeMillis() - Long.parseLong(lines.get(2)));
      } catch (NumberFormatException e) {
        damaged();
        return;
      }
      RestartState.restoreAfter(gms, ms, lines.subList(3, lines.size()));
    }
  }

  private void damaged() {
    gms.log("state", "registrations not restored: the file is damaged");
  }

  /** Called every 250 ms at most and as the process ends. */
  @Override
  public synchronized void flush() {
    if (file == null || !dirty && !changedUnderneath()) return;
    dirty = false;
    boolean written = false;
    try {
      written = write();
    } catch (IOException e) {
      if (leftOut.add(e.toString())) gms.log("state", "registrations not saved, tried again: " + e);
    } finally {
      if (!written) dirty = true;  // the file as it was stays until then
    }
  }

  /** Whether the app cancelled a written PendingIntent or changed its intent. */
  private boolean changedUnderneath() {
    for (Map.Entry<PendingIntent, byte[]> each : sent.entrySet()) {
      if (!Arrays.equals(RestartState.sent(each.getKey()), each.getValue())) return true;
    }
    return false;
  }

  /** False when what is registered could not be read. */
  private boolean write() throws IOException {
    Map<PendingIntent, byte[]> now = new IdentityHashMap<>();
    List<String> held = RestartState.registrationLines(gms, why -> {
      if (leftOut.add(why)) gms.log("state", "a registration will be gone at the next launch: " + why);
    }, now);
    if (held == null) return false;
    if (held.isEmpty()) {
      Files.deleteIfExists(file);
    } else {
      List<String> lines = new ArrayList<>();
      lines.add(FORMAT);
      lines.add("apk " + apk);
      lines.add(Long.toString(SimClock.currentTimeMillis()));
      lines.addAll(held);
      Path dir = file.getParent();
      if (!Files.isDirectory(dir)) {
        Files.createDirectories(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
      }
      Path temp = file.resolveSibling(FILE + ".tmp");
      Files.write(temp, lines, StandardCharsets.UTF_8);
      Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
    sent = now;
    return true;
  }
}
