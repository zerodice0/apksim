package dev.apksim.gms.wear;

import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * Descriptors the Data Layer passes between the app and the simulation. Robolectric's createPipe is one file opened
 * twice, where a read finds the end as soon as it reaches what has been written:
 *
 * <ul>
 * <li>A channel's streams are real pipes (pipe(2)), so that a read waits for the watch as on a device.
 * <li>An asset sent by bytes comes as such a file while the client still writes it on another thread. With the
 * simulation on, createPipe keeps which write end belongs to a read end, so that the simulation reads the asset once
 * the client has closed it.
 * </ul>
 */
final class Pipes {
  private Pipes() {}

  /** Read end's file to write end's, of the pipes the app made. */
  private static final Map<RandomAccessFile, RandomAccessFile> writers = Collections.synchronizedMap(new WeakHashMap<>());

  /** One end of a pipe the simulation keeps, and the other as the app's descriptor. */
  record Pipe(ParcelFileDescriptor app, FileDescriptor mine) {
    FileOutputStream out() {
      return new FileOutputStream(mine);
    }

    FileInputStream in() {
      return new FileInputStream(mine);
    }
  }

  private static MethodHandle pipe;
  private static MethodHandle poll;
  private static MethodHandle dup2;
  private static MethodHandle close;
  private static Field fdField;

  private static synchronized void link() throws ReflectiveOperationException {
    if (pipe != null) return;
    Linker linker = Linker.nativeLinker();
    dup2 = linker.downcallHandle(linker.defaultLookup().find("dup2").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    close = linker.downcallHandle(linker.defaultLookup().find("close").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    fdField = FileDescriptor.class.getDeclaredField("fd");
    fdField.setAccessible(true);
    poll = linker.downcallHandle(linker.defaultLookup().find("poll").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    pipe = linker.downcallHandle(linker.defaultLookup().find("pipe").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
  }

  /** Whether a read of {@code fd} would return within {@code timeoutMs}: there are bytes, or the other end is closed. */
  static boolean readable(FileDescriptor fd, int timeoutMs) throws IOException {
    try (Arena arena = Arena.ofConfined()) {
      link();
      // struct pollfd { int fd; short events; short revents; } with POLLIN
      MemorySegment set = arena.allocate(8, 4);
      set.set(ValueLayout.JAVA_INT, 0, fdField.getInt(fd));
      set.set(ValueLayout.JAVA_SHORT, 4, (short) 1);
      return (int) poll.invokeExact(set, 1, timeoutMs) > 0;
    } catch (Throwable e) {
      throw new IOException("cannot poll a pipe", e);
    }
  }

  /** A new pipe: the app gets its read end if {@code appReads}, else its write end. */
  static Pipe open(boolean appReads) throws IOException {
    try (Arena arena = Arena.ofConfined()) {
      link();
      // A ParcelFileDescriptor over a file of its own, whose number is then given the pipe's end. Opened before the
      // pipe: a failure to open it leaves no descriptor behind.
      ParcelFileDescriptor app = ParcelFileDescriptor.open(new File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE);
      int number = fdField.getInt(app.getFileDescriptor());
      MemorySegment fds = arena.allocate(ValueLayout.JAVA_INT, 2);
      if ((int) pipe.invokeExact(fds) != 0) {
        app.close();
        throw new IOException("pipe failed");
      }
      int read = fds.getAtIndex(ValueLayout.JAVA_INT, 0);
      int write = fds.getAtIndex(ValueLayout.JAVA_INT, 1);
      int theirs = appReads ? read : write;
      if ((int) dup2.invokeExact(theirs, number) < 0) {
        int ignored = (int) close.invokeExact(read) + (int) close.invokeExact(write);
        app.close();
        throw new IOException("dup2 failed");
      }
      int ignored = (int) close.invokeExact(theirs);
      FileDescriptor mine = new FileDescriptor();
      fdField.setInt(mine, appReads ? write : read);
      return new Pipe(app, mine);
    } catch (IOException e) {
      throw e;
    } catch (Throwable e) {
      throw new IOException("cannot make a pipe", e);
    }
  }

  /**
   * The descriptor of one the app passed with the call still going on: Robolectric has its file once the app closed its
   * own (the client does so after the call), and asking before loses it for good. Waits for that.
   */
  static FileDescriptor passed(ParcelFileDescriptor fd) throws IOException {
    try {
      Field lazy = ShadowParcelFileDescriptor.class.getDeclaredField("lazyFileId");
      lazy.setAccessible(true);
      int id = lazy.getInt(org.robolectric.shadow.api.Shadow.extract(fd));
      if (id != 0) {
        Field transit = ShadowParcelFileDescriptor.class.getDeclaredField("filesInTransitById");
        transit.setAccessible(true);
        Map<?, ?> files = (Map<?, ?>) transit.get(null);
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!files.containsKey(id)) {
          if (System.nanoTime() > deadline) throw new IOException("the app has not closed the descriptor it passed");
          Thread.sleep(2);
        }
      }
      return fd.getFileDescriptor();
    } catch (ReflectiveOperationException | RuntimeException e) {
      throw new IOException("Robolectric's ParcelFileDescriptor is not as expected", e);
    } catch (InterruptedException e) {
      throw new IOException(e);
    }
  }

  /**
   * Reads what {@code fd} holds, from its position. A read end of the app's own createPipe is read once its write end is
   * closed, waiting up to {@code timeoutMs}.
   */
  static byte[] readAll(ParcelFileDescriptor fd, long timeoutMs) throws IOException {
    FileDescriptor descriptor = fd.getFileDescriptor();
    RandomAccessFile writer = null;
    synchronized (writers) {
      for (Map.Entry<RandomAccessFile, RandomAccessFile> e : writers.entrySet()) {
        if (descriptor == e.getKey().getFD()) writer = e.getValue();
      }
    }
    long deadline = System.nanoTime() + timeoutMs * 1_000_000;
    while (writer != null && writer.getChannel().isOpen()) {
      if (System.nanoTime() > deadline) throw new IOException("the app has not closed the pipe it writes");
      try {
        Thread.sleep(2);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
    }
    try (FileInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
      return in.readAllBytes();
    }
  }

  private static boolean unknownShadow;

  /**
   * Keeps a new pipe's ends. Every app's createPipe comes here with the simulation on: a Robolectric whose descriptor
   * cannot be read this way is said once, and the pipe is the app's as it would be without this.
   */
  private static void made(ParcelFileDescriptor[] ends) {
    try {
      Field file = ShadowParcelFileDescriptor.class.getDeclaredField("file");
      file.setAccessible(true);
      writers.put((RandomAccessFile) file.get(org.robolectric.shadow.api.Shadow.extract(ends[0])),
          (RandomAccessFile) file.get(org.robolectric.shadow.api.Shadow.extract(ends[1])));
    } catch (ReflectiveOperationException | RuntimeException e) {
      if (!unknownShadow) System.err.println("[apksim] gms: wear: an asset sent through createPipe may be cut: " + e);
      unknownShadow = true;
    }
  }

  /** createPipe of a running instance, over the shadow that lets descriptors go to another app. */
  @Implements(value = ParcelFileDescriptor.class, isInAndroidSdk = false)
  public static class ShadowRunningPipes extends dev.apksim.RemoteFds.ShadowSharedParcelFileDescriptor {
    @Implementation
    protected static ParcelFileDescriptor[] createPipe() throws IOException {
      ParcelFileDescriptor[] ends = ShadowParcelFileDescriptor.createPipe();
      made(ends);
      return ends;
    }
  }

  /** createPipe of a test run. */
  @Implements(value = ParcelFileDescriptor.class, isInAndroidSdk = false)
  public static class ShadowTestPipes extends dev.apksim.ShadowSimParcelFileDescriptor {
    @Implementation
    protected static ParcelFileDescriptor[] createPipe() throws IOException {
      ParcelFileDescriptor[] ends = ShadowParcelFileDescriptor.createPipe();
      made(ends);
      return ends;
    }
  }
}
