package dev.apksim.gmsfixture;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.google.android.gms.common.api.ApiException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Every result: one logcat line "gms-fixture: ITEM RESULT", and the same text on the screen. */
final class Report {
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  /** The lines so far, and who shows new ones; both on the main thread only. */
  static final List<String> LINES = new ArrayList<>();
  static Consumer<String> screen;
  /**
   * On once a link names a real server client ID or cloud project (or says secrets=file), and for the rest of the
   * process: tokens, passwords and what names the account are written to the app's files folder instead of the log.
   * secrets=plain on such a link leaves them in the log.
   */
  static boolean secretsToFiles;

  /**
   * VALUE as a result line shows it. With {@link #secretsToFiles} it is in files/secrets/NAME, a file for the app's user
   * alone, and the line has its length. Delete the folder after use; do not record (--rec) a run that writes it.
   */
  static String secret(Context context, String name, String value) {
    if (!secretsToFiles || value == null) return value;
    Path folder = new File(context.getFilesDir(), "secrets").toPath();
    try {
      Files.createDirectories(folder);
      Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
      Path file = folder.resolve(name);
      Files.deleteIfExists(file);
      Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.write(file, value.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      return "(not written: " + e.getClass().getSimpleName() + ")";
    }
    return "(" + value.length() + " chars in files/secrets/" + name + ")";
  }

  static void line(String item, String result) {
    String text = item + " " + result.replace('\n', ' ');
    Log.i("gms-fixture", text);
    MAIN.post(() -> {
      LINES.add(text);
      if (screen != null) screen.accept(text);
    });
  }

  static void failure(String item, Throwable e) {
    line(item, "failure " + describe(e));
  }

  static String describe(Throwable e) {
    StringBuilder s = new StringBuilder(e.getClass().getName());
    if (e instanceof ApiException) s.append(" code=").append(((ApiException) e).getStatusCode());
    if (e.getMessage() != null) s.append(": ").append(e.getMessage());
    if (e.getCause() != null && e.getCause() != e) s.append(" (cause ").append(describe(e.getCause())).append(')');
    return s.toString();
  }
}
