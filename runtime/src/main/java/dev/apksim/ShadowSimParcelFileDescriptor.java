package dev.apksim;

import android.os.Handler;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * A ParcelFileDescriptor's number and who owns it, as on a device. Robolectric keeps a RandomAccessFile beside an empty
 * descriptor, so detachFd had no number to hand over, adoptFd and fromFd made descriptors getFd threw on, and dup opened
 * the file again (truncating a file opened with MODE_TRUNCATE) or copied it. Here each of those is a real descriptor:
 * detachFd hands the file's number to the caller, and adoptFd, fromFd and dup put theirs under a RandomAccessFile, which
 * the rest of Robolectric's shadow (close, the Parcel) takes as one it opened. A number belongs to one RandomAccessFile:
 * closing it closes the number, and one left unclosed is closed with the object, as on a device. A detached one is closed
 * as the framework's detachFd leaves it (no leak for StrictMode, the close listener told).
 */
@Implements(value = ParcelFileDescriptor.class, isInAndroidSdk = false)
public class ShadowSimParcelFileDescriptor extends ShadowParcelFileDescriptor {
  @RealObject private ParcelFileDescriptor real;

  @Implementation
  protected static ParcelFileDescriptor open(File file, int mode) throws FileNotFoundException {
    return appending(ShadowParcelFileDescriptor.open(file, mode), mode);
  }

  // (Robolectric's calls its own open(File, int), not the one above.)
  @Implementation
  protected static ParcelFileDescriptor open(File file, int mode, Handler handler,
      ParcelFileDescriptor.OnCloseListener listener) throws IOException {
    return appending(ShadowParcelFileDescriptor.open(file, mode, handler, listener), mode);
  }

  /** Robolectric only moves to the end: a device opens with O_APPEND, which the number keeps wherever it goes. */
  private static ParcelFileDescriptor appending(ParcelFileDescriptor opened, int mode) throws FileNotFoundException {
    if ((mode & ParcelFileDescriptor.MODE_APPEND) != 0) {
      try {
        Libc.appends(number(fileOf(Shadow.extract(opened)).getFD()));
      } catch (IOException e) {
        throw new FileNotFoundException(e.getMessage());
      }
    }
    return opened;
  }

  @Implementation
  protected static ParcelFileDescriptor adoptFd(int fd) throws IOException {
    return over(fd);
  }

  @Implementation
  protected static ParcelFileDescriptor fromFd(int fd) throws IOException {
    return over(Libc.dup(fd));
  }

  @Implementation
  protected static ParcelFileDescriptor dup(FileDescriptor fd) throws IOException {
    return over(Libc.dup(number(fd)));
  }

  @Implementation
  @Override
  protected ParcelFileDescriptor dup() throws IOException {
    return over(Libc.dup(number(real.getFileDescriptor())));
  }

  @Implementation
  protected int detachFd() throws IOException {
    // A wrapper's (openFileDescriptor's ParcelFileDescriptorInner) is what it wraps, as in the framework.
    ParcelFileDescriptor wrapped = (ParcelFileDescriptor) get(WRAPPED, real);
    if (wrapped != null) return wrapped.detachFd();
    if (closed()) throw new IllegalStateException("Already closed");
    RandomAccessFile file = fileOf(this);
    // Without a file it is a descriptor the framework made itself (a socket's): its own.
    FileDescriptor descriptor = file != null ? file.getFD() : real.getFileDescriptor();
    int fd = number(descriptor);
    int parcel = (Integer) get(PLEDGED, this);
    // A Parcel it was written to has its own descriptor on a device: the reader gets a second one of this file.
    if (file != null && parcel != 0 && keptForReader(parcel)) transit().put(parcel, holding(Libc.dup(fd)));
    set(PLEDGED, this, 0);
    disown(descriptor);
    set(FD, descriptor, -1);
    if (file != null) file.close();  // closes nothing: the number is the caller's
    set(FILE, this, null);
    set(CLOSED, this, true);
    // The framework's own state, as its detachFd leaves it.
    set(MCLOSED, real, true);
    Object guard = get(GUARD, real);
    call(method(guard.getClass(), "close"), guard);
    Handler handler = (Handler) get(HANDLER, this);
    ParcelFileDescriptor.OnCloseListener listener = (ParcelFileDescriptor.OnCloseListener) get(LISTENER, this);
    if (handler != null && listener != null) {
      handler.post(() -> listener.onClose(new ParcelFileDescriptor.FileDescriptorDetachedException()));
    }
    return fd;
  }

  /** Whether a Parcel's reader is still to take the file this was written with ({@code parcel}'s). */
  protected boolean keptForReader(int parcel) {
    return true;
  }

  @Implementation
  @Override
  protected int getFd() {
    if (closed()) throw new IllegalStateException("Already closed");
    try {
      RandomAccessFile file = fileOf(this);
      return number(file != null ? file.getFD() : real.getFileDescriptor());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @Implementation
  @Override
  protected long getStatSize() {
    try {
      RandomAccessFile file = fileOf(this);
      FileDescriptor descriptor = file != null ? file.getFD() : real.getFileDescriptor();
      BasicFileAttributes stat = Files.readAttributes(Path.of("/dev/fd/" + number(descriptor)), BasicFileAttributes.class);
      return stat.isRegularFile() && !robolectricPipe(descriptor) ? stat.size() : -1;
    } catch (IOException e) {
      return -1;
    }
  }

  /** Robolectric's pipes are files (createPipe); a device's have no size. */
  private static boolean robolectricPipe(FileDescriptor descriptor) {
    try {
      Path path = Path.of(RemoteFds.pathOf(descriptor));
      return path.getFileName().toString().startsWith("pipe-")
          && path.getParent().endsWith("ShadowParcelFileDescriptor");
    } catch (IOException | ReflectiveOperationException e) {
      return false;
    }
  }

  // ---------------------------------------------------------------- Robolectric's and java.io's insides

  private static final Field FD = field(FileDescriptor.class, "fd");
  private static final Field FILE = field(ShadowParcelFileDescriptor.class, "file");
  private static final Field CLOSED = field(ShadowParcelFileDescriptor.class, "closed");
  private static final Field PLEDGED = field(ShadowParcelFileDescriptor.class, "fileIdPledgedOnClose");
  private static final Field TRANSIT = field(ShadowParcelFileDescriptor.class, "filesInTransitById");
  private static final Field HANDLER = field(ShadowParcelFileDescriptor.class, "handler");
  private static final Field LISTENER = field(ShadowParcelFileDescriptor.class, "onCloseListener");
  private static final Field WRAPPED = field(ParcelFileDescriptor.class, "mWrapped");
  private static final Field MCLOSED = field(ParcelFileDescriptor.class, "mClosed");
  private static final Field GUARD = field(ParcelFileDescriptor.class, "mGuard");
  private static final Method GET_FILE = method(ShadowParcelFileDescriptor.class, "getFile");
  private static final Method NEW = method(ShadowParcelFileDescriptor.class, "newParcelFileDescriptor");
  private static final Method OWN = method("java.io.FileCleanable", "register");
  private static final Method DISOWN = method("java.io.FileCleanable", "unregister");

  /** A ParcelFileDescriptor that owns descriptor number {@code fd}. */
  private static ParcelFileDescriptor over(int fd) throws IOException {
    ParcelFileDescriptor made = (ParcelFileDescriptor) call(NEW, null);
    set(FILE, Shadow.extract(made), holding(fd));
    return made;
  }

  /** A file over descriptor number {@code fd}, which closing it closes (an unclosed one, when it is collected). */
  private static RandomAccessFile holding(int fd) throws IOException {
    RandomAccessFile file = new RandomAccessFile("/dev/null", "rw");
    FileDescriptor descriptor = file.getFD();
    int placeholder = number(descriptor);
    disown(descriptor);
    set(FD, descriptor, fd);
    call(OWN, null, descriptor);
    Libc.close(placeholder);
    return file;
  }

  @SuppressWarnings("unchecked")
  private static java.util.Map<Integer, RandomAccessFile> transit() {
    return (java.util.Map<Integer, RandomAccessFile>) get(TRANSIT, null);
  }

  /** The descriptor's number is no longer its object's to close. */
  private static void disown(FileDescriptor descriptor) {
    call(DISOWN, null, descriptor);
  }

  private static int number(FileDescriptor descriptor) throws IOException {
    int fd = (Integer) get(FD, descriptor);
    if (fd < 0) throw new IOException("Bad file descriptor");
    return fd;
  }

  private boolean closed() {
    return (Boolean) get(CLOSED, this);
  }

  /** The shadow's file, taken from a Parcel's transit if it came that way; null for one the framework made itself. */
  private static RandomAccessFile fileOf(Object shadow) {
    return (RandomAccessFile) call(GET_FILE, shadow);
  }

  private static Field field(Class<?> of, String name) {
    try {
      Field f = of.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (NoSuchFieldException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Method method(Class<?> of, String name) {
    try {
      Method m = of.getDeclaredMethod(name);
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Method method(String of, String name) {
    try {
      Method m = Class.forName(of).getDeclaredMethod(name, FileDescriptor.class);
      m.setAccessible(true);
      return m;
    } catch (ClassNotFoundException | NoSuchMethodException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Object get(Field f, Object on) {
    try {
      return f.get(on);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void set(Field f, Object on, Object value) {
    try {
      f.set(on, value);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Object call(Method m, Object on, Object... args) {
    try {
      return m.invoke(on, args);
    } catch (java.lang.reflect.InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException r) throw r;
      throw new IllegalStateException(e.getCause());
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final class Libc {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final MethodHandle DUP = link("dup", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    private static final MethodHandle CLOSE = link("close", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    private static final MethodHandle FCNTL = LINKER.downcallHandle(LINKER.defaultLookup().find("fcntl").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        Linker.Option.firstVariadicArg(2));

    private static MethodHandle link(String name, FunctionDescriptor shape) {
      return LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(), shape);
    }

    static int dup(int fd) throws IOException {
      try {
        int made = (int) DUP.invokeExact(fd);
        if (made < 0) throw new IOException("Bad file descriptor");
        return made;
      } catch (IOException e) {
        throw e;
      } catch (Throwable e) {
        throw new IOException(e);
      }
    }

    static void close(int fd) {
      try {
        int ignored = (int) CLOSE.invokeExact(fd);
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
    }

    static void appends(int fd) throws IOException {
      try {
        int flags = (int) FCNTL.invokeExact(fd, 3 /* F_GETFL */, MemorySegment.NULL);
        int append = System.getProperty("os.name").startsWith("Mac") ? 0x8 : 0x400;  // O_APPEND
        int set = (int) FCNTL.invokeExact(fd, 4 /* F_SETFL */, MemorySegment.ofAddress(flags | append));
        if (flags < 0 || set < 0) throw new IOException("cannot append with descriptor " + fd);
      } catch (IOException e) {
        throw e;
      } catch (Throwable e) {
        throw new IOException(e);
      }
    }
  }
}
