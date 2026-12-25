package dev.apksim;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;

/**
 * {@code APKSIM_QUERY_TRACE=1}: what the app asks of the device, on stderr, for comparing each answer with a device's
 * (docs/internals/native.md "What an app asks"). Here the Java half: the package manager's answers about packages, their
 * installer and signatures, and the system paths the app's code names in a File; native/nativetrace.c reports what its
 * native libraries ask. Read from the environment once, so it is a cold launch's (the launcher sees to that).
 */
public final class QueryTrace {
  public static final boolean ON = on(System.getenv("APKSIM_QUERY_TRACE"));
  // The process's own stderr, not System.err: an app may put a stream of its own there, whose code would then run for
  // each line (and, making a File of a system path, trace again from inside it).
  private static final PrintStream OUT = ON ? new PrintStream(new FileOutputStream(FileDescriptor.err), true) : null;
  private static final String[] SYSTEM_PATHS = {"/proc", "/sys", "/system", "/vendor", "/product", "/apex", "/dev", "/sbin",
      "/data/local", "/su", "/magisk", "/cache", "/metadata", "/odm"};

  private QueryTrace() {}

  private static boolean on(String v) {
    return v != null && !v.isEmpty() && !v.equals("0");
  }

  /** One line; call only when {@link #ON}. */
  public static void log(String line) {
    OUT.println("[apksim] query-trace java " + line.replace('\n', ' '));
  }

  /** A path the app's code made a File or stream of, when it is the system's rather than the app's own. */
  static void path(String path) {
    for (String root : SYSTEM_PATHS) {
      if (path.equals(root) || path.startsWith(root) && path.charAt(root.length()) == '/') {
        log("File(\"" + path + "\")");
        return;
      }
    }
  }
}
