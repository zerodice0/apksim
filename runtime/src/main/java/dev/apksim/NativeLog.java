package dev.apksim;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Native code's log lines in the log `adb logcat` reads (AdbLog), as a device's logd keeps what liblog sends it:
 * `__android_log_print` and the rest, which native/bionic.c passes to native/nativelog.c as well as stderr. Native
 * threads (Dart's own, an engine's) log, so none of them is attached to the JVM: nativelog.c keeps their lines in a
 * ring, and one daemon thread here takes them out and adds them to AdbLog. The ring takes nothing until both the log
 * is kept (AdbLog.install) and the native library is loaded (ElfLoader), in either order; an instance nobody reads the
 * log of pays one flag test per line. Both hosts: native/linux/bionic_linux.c hands its lines on as bionic.c does.
 */
final class NativeLog {
  private static boolean logKept;
  private static boolean libraryLoaded;
  private static volatile boolean started;

  private NativeLog() {}

  /** AdbLog keeps the log from now on. */
  static synchronized void adbLogKept() {
    logKept = true;
    startIfReady();
  }

  /** libelfloader is loaded: its native methods can be called. */
  static synchronized void libraryLoaded() {
    libraryLoaded = true;
    startIfReady();
  }

  private static void startIfReady() {
    if (started || !logKept || !libraryLoaded) return;
    started = true;
    nativeStart();
    Thread t = new Thread(NativeLog::run, "apksim-native-log");
    t.setDaemon(true);
    t.start();
  }

  private static void run() {
    while (true) {
      byte[] records = nativeDrain();
      if (records == null) {
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          return;
        }
        continue;
      }
      add(ByteBuffer.wrap(records).order(ByteOrder.LITTLE_ENDIAN));
      nativeAck();
    }
  }

  /**
   * Waits (up to [ms]) until every line native code has logged so far is in AdbLog: before a test's failure bundle
   * reads the test's lines, and before the process ends. Nothing when the ring is not kept.
   */
  static void flush(int ms) {
    if (started) nativeFlush(ms);
  }

  /** The records nativelog.c lays out: length, priority, tag length, thread, epoch nanoseconds, tag, message. */
  private static void add(ByteBuffer b) {
    while (b.remaining() >= 4) {
      int body = b.getInt();
      int end = b.position() + body;
      int prio = b.get() & 0xff;
      b.get();
      int tagLength = b.getShort() & 0xffff;
      long tid = b.getLong();
      long nanos = b.getLong();
      byte[] bytes = b.array();
      String tag = new String(bytes, b.position(), tagLength, StandardCharsets.UTF_8);
      int msgStart = b.position() + tagLength;
      String msg = new String(bytes, msgStart, end - msgStart, StandardCharsets.UTF_8);
      b.position(end);
      char level = prio >= 2 && prio <= 7 ? "VDIWEF".charAt(prio - 2) : prio > 7 ? 'F' : 'I';
      // A device's log has one entry per Log call; here each line of a message is one, as for the app's own (AdbLog).
      if (msg.endsWith("\n")) msg = msg.substring(0, msg.length() - 1);
      for (String line : msg.split("\n", -1)) AdbLog.addNative(level, tag, line, tid, nanos);
    }
  }

  private static native void nativeStart();

  /** The records of the last drain are in AdbLog. */
  private static native void nativeAck();

  private static native void nativeFlush(int ms);

  /** The records waiting, in one array; blocks until there are some. */
  private static native byte[] nativeDrain();
}
