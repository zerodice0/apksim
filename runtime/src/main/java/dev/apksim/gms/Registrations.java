package dev.apksim.gms;

import dev.apksim.SimClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The registrations a device's Play services holds whether or not the app's process runs: geofences, PendingIntent
 * location updates, activity recognition and sleep requests. Kept in {@code <slot>.device/gms/registrations} (the lines
 * of RestartState), written when they change and made again at the next launch of the same APK. As on a device they go
 * with the app's data (--fresh) and with an update (another APK); apksim has no reboot. A test run keeps none.
 */
public final class Registrations implements java.io.Flushable {
  static final String FILE = "registrations";

  private final Gms gms;
  private volatile boolean dirty;
  private Path file;
  private String apk;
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
    if (lines.size() < 2 || !lines.get(0).equals("apk " + apk)) {
      gms.log("state", "the app was updated: its registrations with Play services are gone");
      return;
    }
    try {
      RestartState.restoreAfter(gms, Math.max(0, SimClock.currentTimeMillis() - Long.parseLong(lines.get(1))),
          lines.subList(2, lines.size()));
    } catch (NumberFormatException e) {
      gms.log("state", "registrations not restored: " + e);
    }
  }

  @Override
  public synchronized void flush() throws IOException {
    if (!dirty || file == null) return;
    dirty = false;
    List<String> lines = new ArrayList<>();
    lines.add("apk " + apk);
    lines.add(Long.toString(SimClock.currentTimeMillis()));
    lines.addAll(RestartState.registrationLines(gms, why -> {
      if (leftOut.add(why)) gms.log("state", "a registration will be gone at the next launch: " + why);
    }));
    if (lines.size() == 2) {
      Files.deleteIfExists(file);
      return;
    }
    Path dir = file.getParent();
    if (!Files.isDirectory(dir)) {
      Files.createDirectories(dir);
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    }
    Path temp = file.resolveSibling(FILE + ".tmp");
    Files.write(temp, lines, StandardCharsets.UTF_8);
    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }
}
