package dev.apksim.gms.fcm;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
import java.util.function.Consumer;

/**
 * What real FCM keeps between launches, in folders only their owner can read (0700, the files 0600): the tokens
 * registered ({@code fcm-real.properties}), and in {@code device/} under it the checked-in device
 * ({@code checkin.properties}) and the IDs of received messages the server has not heard an ack for
 * ({@code mcs.properties}). {@code --fresh} empties the folder but for {@code device/} (dev.apksim.Storage): the device
 * is the slot's, the tokens are an install's. The device's security token lets its holder receive this device's pushes:
 * the folder must not be in a recording, a bundle or a log. The tokens are kept whole, so that whoever tries a push by
 * hand can read one here to send to. A file is replaced by a rename, so a killed process leaves the old or the new one;
 * one that cannot be read is set aside as NAME.corrupt and counts as absent. Every method is safe from any thread; one
 * instance per folder.
 */
public final class Credentials {
  private static final String REGISTRATION = "device";
  private static final String DEVICE = "checkin.properties";
  private static final String TOKENS = "fcm-real.properties";
  private static final String MCS = "mcs.properties";
  /** Registrations --fresh dropped that Google still has (dev.apksim.Storage moves {@link #TOKENS}'s here). */
  private static final String PENDING = "fcm-unregister.properties";

  private final Path dir;
  private final Consumer<String> log;
  private int forgotten; // guarded by this

  /** DIR is made on the first save, not here. LOG is told of a file set aside. */
  public Credentials(Path dir, Consumer<String> log) {
    this.dir = dir;
    this.log = log;
  }

  /** A token register3 gave. {@link #toString} leaves it out. */
  public record Registration(String packageName, String sender, String token, long registeredAtMillis) {
    @Override
    public String toString() {
      return "Registration[" + packageName + ", " + sender + "]";
    }
  }

  /**
   * Deletes the checked-in device with what belongs to it, its tokens among them; whether there was a device. Every file
   * of {@code device/} goes, and of the folder above it those named after real FCM's: a damaged one, one a killed process
   * half wrote and one an earlier build left there hold the same secrets. The folder above is not real FCM's alone
   * (sign-in keeps its passwords and passkeys in it), so nothing else there is touched.
   */
  public synchronized boolean forgetDevice() throws IOException {
    forgotten++;
    boolean had = Files.exists(file(DEVICE));
    for (Path folder : new Path[] {dir.resolve(REGISTRATION), dir}) {
      if (!Files.isDirectory(folder)) continue;
      boolean shared = folder.equals(dir);
      try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
        for (Path f : files) {
          String name = f.getFileName().toString();
          if (shared && !name.startsWith(TOKENS) && !name.startsWith(DEVICE) && !name.startsWith(MCS)) continue;
          if (!Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(f);
        }
      }
    }
    return had;
  }

  /** How often {@link #forgetDevice} ran: what a request made before it brings back is not saved. */
  synchronized int generation() {
    return forgotten;
  }

  /** As {@link #saveDevice(Checkin.Result)}, unless the device was forgotten since `generation`; whether it was saved. */
  synchronized boolean saveDevice(Checkin.Result device, int generation) throws IOException {
    if (generation != forgotten) return false;
    saveDevice(device);
    return true;
  }

  /** As {@link #saveRegistration(Registration)}, unless the device was forgotten since `generation`; whether it was. */
  synchronized boolean saveRegistration(Registration r, int generation) throws IOException {
    if (generation != forgotten) return false;
    saveRegistration(r);
    return true;
  }

  /** The checked-in device, or null. */
  public synchronized Checkin.Result device() throws IOException {
    Properties p = load(DEVICE);
    if (p.isEmpty()) return null;
    String digest = p.getProperty("digest");
    try {
      if (digest != null) {
        return new Checkin.Result(Long.parseLong(p.getProperty("androidId")),
            Long.parseLong(p.getProperty("securityToken")), digest, Long.parseLong(p.getProperty("checkedInAt")));
      }
    } catch (NumberFormatException e) {
      // set aside below; the message would quote a secret
    }
    setAside(DEVICE);
    return null;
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
    return read(TOKENS);
  }

  /** What an earlier install registered, still to be deleted at Google. */
  synchronized List<Registration> pending() throws IOException {
    return read(PENDING);
  }

  private List<Registration> read(String name) throws IOException {
    Properties p = load(name);
    List<Registration> list = new ArrayList<>();
    for (String key : p.stringPropertyNames()) {
      int bar = key.indexOf('|');
      String[] value = p.getProperty(key).split(" ", 2);
      try {
        if (bar >= 0 && value.length == 2) {
          list.add(new Registration(key.substring(0, bar), key.substring(bar + 1), value[1], Long.parseLong(value[0])));
          continue;
        }
      } catch (NumberFormatException e) {
        // set aside below; the message would quote the line
      }
      setAside(name);
      return new ArrayList<>();
    }
    return list;
  }

  /** One registration per package and sender: saving again replaces it. */
  public synchronized void saveRegistration(Registration r) throws IOException {
    registrations(); // a damaged file is set aside before it is written over
    Properties p = load(TOKENS);
    p.setProperty(r.packageName() + "|" + r.sender(), r.registeredAtMillis() + " " + r.token());
    store(TOKENS, p);
  }

  public synchronized void removeRegistration(String packageName, String sender) throws IOException {
    remove(TOKENS, packageName, sender);
  }

  /** The deletion is done with, or a new registration for the sender has taken the old one's place at Google. */
  synchronized void removePending(String packageName, String sender) throws IOException {
    remove(PENDING, packageName, sender);
  }

  private void remove(String name, String packageName, String sender) throws IOException {
    Properties p = load(name);
    if (p.remove(packageName + "|" + sender) != null) store(name, p);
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
    try (Reader in = Files.newBufferedReader(file(name), StandardCharsets.UTF_8)) {
      p.load(in);
    } catch (NoSuchFileException e) {
      // nothing saved yet
    } catch (IllegalArgumentException | CharacterCodingException e) { // a broken \\u escape, not UTF-8
      setAside(name);
      return new Properties();
    }
    return p;
  }

  /** Where NAME (also as NAME.corrupt) is kept. */
  private Path file(String name) {
    return (name.startsWith(TOKENS) ? dir : dir.resolve(REGISTRATION)).resolve(name);
  }

  private void setAside(String name) throws IOException {
    Files.move(file(name), file(name + ".corrupt"), StandardCopyOption.REPLACE_EXISTING);
    log.accept(name + " is damaged: kept as " + name + ".corrupt, starting over");
  }

  private void store(String name, Properties p) throws IOException {
    Set<PosixFilePermission> folder = PosixFilePermissions.fromString("rwx------");
    Path parent = file(name).getParent();
    Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(folder));
    Files.setPosixFilePermissions(dir, folder);
    Files.setPosixFilePermissions(parent, folder);
    Path temp = Files.createTempFile(parent, name, ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE);
          Writer out = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
        p.store(out, null);
        out.flush();
        channel.force(true);
      }
      Files.move(temp, file(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }
}
