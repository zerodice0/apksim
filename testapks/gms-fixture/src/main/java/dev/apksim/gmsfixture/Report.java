package dev.apksim.gmsfixture;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.google.android.gms.common.api.ApiException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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
   * The link said secrets=file (a signed-in real account): tokens and what names the account are written to the app's
   * files folder instead of the log.
   */
  static boolean secretsToFiles;

  /** VALUE as a result line shows it; with secrets=file it is in files/secrets/NAME and the line has its length. */
  static String secret(Context context, String name, String value) {
    if (!secretsToFiles || value == null) return value;
    File folder = new File(context.getFilesDir(), "secrets");
    folder.mkdirs();
    try (OutputStream out = new FileOutputStream(new File(folder, name))) {
      out.write(value.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      return "(not written: " + e + ")";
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
