package dev.apksim;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * ParcelFileDescriptors across apps (docs/multi-app.md phase 4): what the binder driver does when a Parcel with a file
 * descriptor goes to another process, which gets a descriptor of its own for the same open file.
 *
 * <p>Robolectric's ParcelFileDescriptor writes a number into the Parcel that only its own process can turn back into a
 * file (its "files in transit"), and that number cannot be told apart from any other int. So a running instance's
 * ParcelFileDescriptor (the shadow below, which SimRunner adds outside test runs) marks the Parcel item it writes with
 * where the file is: its path, the mode it was opened in and its offset. When {@link RemoteBinders} sends a marked
 * item, the other app opens the file again by that path at that offset and puts it in its own files in transit under
 * a number of its own, so Robolectric's ParcelFileDescriptor.CREATOR there reads a working descriptor. Inside one app
 * nothing changes: the item keeps its number.
 *
 * <p>Reopening by path rather than handing over the descriptor itself (SCM_RIGHTS) works because every app's sandbox may
 * read the others' files (the launcher's sandbox limits writes to the state folder, which holds every app's data), and
 * because Robolectric's pipes are files too. What differs from a device: the two apps' offsets move apart after the
 * hand-over, and a file deleted while open (a temporary file unlinked at once) or replaced at its path since then cannot
 * be reopened, so it is refused (the path's inode is compared with the descriptor's). The other app's descriptor reads,
 * writes or appends as this one's does (F_GETFL), not as the file's permissions would let it.
 * One from adoptFd, fromFd or dup (ShadowSimParcelFileDescriptor), or one the framework made from a FileDescriptor
 * itself, is described by the file its descriptor has open; one of a pipe or socket names none and crosses as its number. A bare
 * Parcel.writeFileDescriptor is not carried.
 */
public final class RemoteFds {  // public: CppApkAssets, in Robolectric's package, asks apkOf
  /** Where a marked item's file is, and whether the writer closed its own descriptor (PARCELABLE_WRITE_RETURN_VALUE). */
  record Ref(String path, String mode, long position, boolean returned) {}

  /** A file that cannot cross (deleted while open, closed): refused when it would go to another app, not before. */
  private static final Ref UNREADABLE = new Ref(null, null, 0, false);

  /** Marked Parcel items (ShadowParcel's FakeEncodedItem, which compares by identity) and their files. */
  private static final Map<Object, Ref> marked = Collections.synchronizedMap(new WeakHashMap<>());
  /** The files this app opened for another app's descriptors, by path: their descriptors may be handed on again. */
  private static final Map<RandomAccessFile, Ref> opened = Collections.synchronizedMap(new WeakHashMap<>());
  /**
   * The numbers of descriptors sent to another app as arguments: the other app opened its own, so when the sender
   * closes its descriptor, the file is closed rather than kept in transit for a reader here that will never come.
   */
  private static final java.util.Set<Integer> sentAway = java.util.concurrent.ConcurrentHashMap.newKeySet();

  private static Field file, origFile, origMode, lazyFileId, transit, nextFileId, fdNumber, pledged, realParcelFd;

  private RemoteFds() {}

  private static synchronized void reflect() throws ReflectiveOperationException {
    if (fdNumber != null) return;
    Class<?> s = ShadowParcelFileDescriptor.class;
    file = field(s, "file");
    origFile = field(s, "origFile");
    origMode = field(s, "origMode");
    lazyFileId = field(s, "lazyFileId");
    transit = field(s, "filesInTransitById");
    nextFileId = field(s, "NEXT_FILE_ID");
    pledged = field(s, "fileIdPledgedOnClose");
    realParcelFd = field(s, "realParcelFd");
    fdNumber = field(FileDescriptor.class, "fd");
  }

  private static Field field(Class<?> c, String name) throws NoSuchFieldException {
    Field f = c.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, RandomAccessFile> transit() throws ReflectiveOperationException {
    reflect();
    return (Map<Integer, RandomAccessFile>) transit.get(null);
  }

  /** Running instances only (SimRunner adds it outside test runs): marks the item writeToParcel writes. */
  @Implements(ParcelFileDescriptor.class)
  public static class ShadowSharedParcelFileDescriptor extends ShadowSimParcelFileDescriptor {
    @Implementation
    @Override
    protected void writeToParcel(Parcel out, int flags) {
      int at = out.dataPosition();
      Ref ref;
      try {
        ref = describe(this, (flags & android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE) != 0);
      } catch (Throwable e) {
        ref = UNREADABLE;  // fine in this app; refused if it goes to another
      }
      super.writeToParcel(out, flags);
      Ref described = ref;
      if (described != null) RemoteBinders.mark(out, at, item -> mark(item, described));
    }

    @Implementation
    @Override
    protected void close() throws IOException {
      try {
        reflect();
        int id = pledged.getInt(this);
        if (id != 0 && sentAway.remove(id)) pledged.setInt(this, 0);  // closes the file itself (see sentAway)
      } catch (ReflectiveOperationException ignored) {
        // Kept in transit, as Robolectric does.
      }
      super.close();
    }
  }

  private static Ref describe(ShadowParcelFileDescriptor s, boolean returned) throws ReflectiveOperationException, IOException {
    reflect();
    RandomAccessFile f = (RandomAccessFile) file.get(s);
    if (f == null) {
      int lazy = lazyFileId.getInt(s);
      if (lazy != 0) f = transit().get(lazy);  // read from a Parcel and not opened yet: its file waits in transit
    }
    if (f == null) return bare((ParcelFileDescriptor) realParcelFd.get(s), returned);
    File orig = (File) origFile.get(s);
    Ref from = opened.get(f);
    if (orig == null && from != null) return new Ref(from.path(), from.mode(), f.getFilePointer(), returned);
    int n = fdNumber.getInt(f.getFD());
    String path = orig != null ? orig.getAbsolutePath() : pathOf(f.getFD());
    if (orig != null && !sameFile(n, path)) throw new IOException("replaced or deleted since it was opened: " + path);
    String mode;
    if (orig != null) {
      int m = origMode.getInt(s);
      mode = (m & ParcelFileDescriptor.MODE_APPEND) != 0 ? "rwa"
          : (m & ParcelFileDescriptor.MODE_CREATE) == 0
              && (m & ParcelFileDescriptor.MODE_READ_WRITE) == ParcelFileDescriptor.MODE_READ_ONLY ? "r" : "rw";
    } else {
      mode = modeOf(n);
    }
    return new Ref(path, mode, f.getFilePointer(), returned);
  }

  /**
   * A ParcelFileDescriptor the framework made from a FileDescriptor itself, which Robolectric keeps no file of:
   * the descriptor itself says which file it has open. Null for one that names none (a pipe, a socket, a closed one),
   * which crosses as its number, as before.
   */
  private static Ref bare(ParcelFileDescriptor pfd, boolean returned) throws IOException, ReflectiveOperationException {
    FileDescriptor fd;
    int n;
    long position;
    try {
      fd = pfd.getFileDescriptor();
      n = fdNumber.getInt(fd);
      // (Not through a FileChannel: an interrupted thread's would close the app's descriptor.)
      position = n < 0 ? -1 : lseek(n);
    } catch (RuntimeException e) {
      return null;
    }
    if (position < 0) return null;
    return new Ref(pathOf(fd), modeOf(n), position, returned);  // throws for a deleted or replaced file
  }

  /** The item's file, if it is a marked one. */
  static Ref marked(Object item) {
    return marked.get(item);
  }

  static void mark(Object item, Ref ref) {
    marked.put(item, ref);
  }

  /**
   * After a marked item went to another app. An argument's descriptor is closed for real when its sender closes it
   * (sentAway). A descriptor its writer closed as a return value (an AIDL method's
   * returned ParcelFileDescriptor) was waiting in transit for a reader here that will never come, so it is closed, as
   * a device's binder driver closes the sender's descriptor once the other process has its own.
   */
  static void sent(Ref ref, Object value) {
    if (!(value instanceof Integer id)) return;
    if (!ref.returned()) {
      sentAway.add(id);
      return;
    }
    try {
      RandomAccessFile f = transit().remove(id);
      if (f != null) f.close();
    } catch (ReflectiveOperationException | IOException ignored) {
      // Left open: it goes with the app.
    }
  }

  /** In the receiving app: opens a file another app passed and returns the number Robolectric's CREATOR reads here. */
  static int open(String path, String mode, long position) throws IOException {
    if (!Files.exists(Path.of(path))) throw new IOException("the file another app passed is gone: " + path);
    RandomAccessFile f = new RandomAccessFile(path, mode.equals("r") ? "r" : "rw");
    try {
      f.seek(position);
      reflect();
      if (mode.equals("rwa")) {
        int n = fdNumber.getInt(f.getFD());
        fcntl(n, 4 /* F_SETFL */, MemorySegment.ofAddress(fcntl(n, 3 /* F_GETFL */, MemorySegment.NULL) | O_APPEND));
      }
      int id = ((AtomicInteger) nextFileId.get(null)).incrementAndGet();
      opened.put(f, new Ref(path, mode, 0, false));
      transit().put(id, f);
      return id;
    } catch (ReflectiveOperationException | IOException | RuntimeException e) {
      f.close();
      throw e instanceof IOException io ? io : new IOException(e);
    }
  }

  // ---------------------------------------------------------------- a descriptor's path

  private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");
  private static final int O_APPEND = MAC ? 0x8 : 0x400;
  private static MethodHandle fcntl, lseek;

  private static synchronized void link() {
    if (fcntl != null) return;
    Linker l = Linker.nativeLinker();
    lseek = l.downcallHandle(l.defaultLookup().find("lseek").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
    fcntl = l.downcallHandle(l.defaultLookup().find("fcntl").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        Linker.Option.firstVariadicArg(2));
  }

  private static int fcntl(int n, int command, MemorySegment argument) throws IOException {
    link();
    try {
      int r = (int) fcntl.invokeExact(n, command, argument);
      if (r == -1) throw new IOException("fcntl " + command + " failed for descriptor " + n);
      return r;
    } catch (IOException e) {
      throw e;
    } catch (Throwable e) {
      throw new IOException(e);
    }
  }

  /** The descriptor's offset, or -1 for one that has none (a pipe, a socket). */
  private static long lseek(int n) {
    link();
    try {
      return (long) lseek.invokeExact(n, 0L, 1 /* SEEK_CUR */);
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
  }

  private static String modeOf(int n) throws IOException {
    int flags = fcntl(n, 3 /* F_GETFL */, MemorySegment.NULL);
    return (flags & 3 /* O_ACCMODE */) == 0 ? "r" : (flags & O_APPEND) != 0 ? "rwa" : "rw";
  }

  /** Whether the file at the path is the one descriptor n has open (/dev/fd's inode is the open file's). */
  private static boolean sameFile(int n, String path) throws IOException {
    try {
      return Files.getAttribute(Path.of("/dev/fd/" + n), "unix:ino").equals(Files.getAttribute(Path.of(path), "unix:ino"));
    } catch (java.nio.file.NoSuchFileException e) {
      return false;
    }
  }

  /** The path of the APK (a ZIP) FD has open, or null: for Robolectric's loading of assets from a descriptor. */
  public static String apkOf(FileDescriptor fd) {
    try {
      String path = pathOf(fd);
      try (var in = new FileInputStream(path)) {
        return Arrays.equals(in.readNBytes(4), new byte[] {'P', 'K', 3, 4}) ? path : null;
      }
    } catch (IOException | ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /**
   * The path of the file an open descriptor reads (/proc on Linux, fcntl(F_GETPATH) on macOS); IOException when the file
   * at that path is no longer that one.
   */
  static String pathOf(FileDescriptor fd) throws IOException, ReflectiveOperationException {
    reflect();
    int n = fdNumber.getInt(fd);
    if (n < 0) throw new IOException("a closed descriptor");
    String path;
    Path proc = Path.of("/proc/self/fd/" + n);
    if (Files.exists(Path.of("/proc/self/fd"))) {
      path = Files.readSymbolicLink(proc).toString();
      if (path.endsWith(" (deleted)") || !path.startsWith("/")) throw new IOException("not a file another app can open: " + path);
    } else {
      try (Arena a = Arena.ofConfined()) {
        MemorySegment buf = a.allocate(1024);  // MAXPATHLEN
        fcntl(n, 50 /* F_GETPATH */, buf);
        path = buf.getString(0);
      }
    }
    if (!sameFile(n, path)) throw new IOException("replaced or deleted since it was opened: " + path);
    return path;
  }
}
