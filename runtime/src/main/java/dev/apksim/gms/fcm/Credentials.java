package dev.apksim.gms.fcm;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * What real FCM keeps between launches, in one folder only its owner can read (0700, the files 0600): the checked-in
 * device ({@code checkin.properties}), the tokens registered ({@code fcm-real.properties}) and the IDs of received
 * messages the server has not heard an ack for ({@code mcs.properties}). The device's security token lets its holder
 * receive this device's pushes: the folder must not be in a recording, a bundle or a log. A file is replaced by a
 * rename, so a killed process leaves the old or the new one. Every method is safe from any thread; one instance per
 * folder.
 */
public final class Credentials {
  private static final String DEVICE = "checkin.properties";
  private static final String TOKENS = "fcm-real.properties";
  private static final String MCS = "mcs.properties";

  private final Path dir;

  /** DIR is made on the first save, not here. */
  public Credentials(Path dir) {
    this.dir = dir;
  }

  /** A token register3 gave. {@link #toString} leaves it out. */
  public record Registration(String packageName, String sender, String token, long registeredAtMillis) {
    @Override
    public String toString() {
      return "Registration[" + packageName + ", " + sender + "]";
    }
  }

  /** The checked-in device, or null. */
  public synchronized Checkin.Result device() throws IOException {
    Properties p = load(DEVICE);
    if (p.isEmpty()) return null;
    try {
      return new Checkin.Result(Long.parseLong(p.getProperty("androidId")),
          Long.parseLong(p.getProperty("securityToken")), p.getProperty("digest"),
          Long.parseLong(p.getProperty("checkedInAt")));
    } catch (NumberFormatException e) {
      return null; // unreadable: check in again (the message would quote a secret)
    }
  }

  public synchronized void saveDevice(Checkin.Result device) throws IOException {
    Properties p = new Properties();
    p.setProperty("androidId", Long.toString(device.androidId()));
    p.setProperty("securityToken", Long.toString(device.securityToken()));
    p.setProperty("digest", device.digest());
    p.setProperty("checkedInAt", Long.toString(device.checkedInAtMillis()));
    store(DEVICE, p);
  }

  public synchronized List<Registration> registrations() throws IOException {
    Properties p = load(TOKENS);
    List<Registration> list = new ArrayList<>();
    for (String key : p.stringPropertyNames()) {
      int bar = key.indexOf('|');
      String[] value = p.getProperty(key).split(" ", 2);
      if (bar < 0 || value.length != 2) continue;
      list.add(new Registration(key.substring(0, bar), key.substring(bar + 1), value[1], Long.parseLong(value[0])));
    }
    return list;
  }

  /** One registration per package and sender: saving again replaces it. */
  public synchronized void saveRegistration(Registration r) throws IOException {
    Properties p = load(TOKENS);
    p.setProperty(r.packageName() + "|" + r.sender(), r.registeredAtMillis() + " " + r.token());
    store(TOKENS, p);
  }

  public synchronized void removeRegistration(String packageName, String sender) throws IOException {
    Properties p = load(TOKENS);
    if (p.remove(packageName + "|" + sender) != null) store(TOKENS, p);
  }

  /** The received message IDs to repeat in the next MCS login. */
  synchronized Set<String> persistentIds() throws IOException {
    return load(MCS).stringPropertyNames();
  }

  synchronized void addPersistentId(String id) throws IOException {
    Properties p = load(MCS);
    p.setProperty(id, "");
    store(MCS, p);
  }

  synchronized void removePersistentIds(Collection<String> ids) throws IOException {
    Properties p = load(MCS);
    boolean changed = false;
    for (String id : ids) changed |= p.remove(id) != null;
    if (changed) store(MCS, p);
  }

  private Properties load(String name) throws IOException {
    Properties p = new Properties();
    try (Reader in = Files.newBufferedReader(dir.resolve(name), StandardCharsets.UTF_8)) {
      p.load(in);
    } catch (NoSuchFileException e) {
      // nothing saved yet
    }
    return p;
  }

  private void store(String name, Properties p) throws IOException {
    Set<PosixFilePermission> folder = PosixFilePermissions.fromString("rwx------");
    Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(folder));
    Files.setPosixFilePermissions(dir, folder);
    Path temp = Files.createTempFile(dir, name, ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE);
          Writer out = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
        p.store(out, null);
        out.flush();
        channel.force(true);
      }
      Files.move(temp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }
}
