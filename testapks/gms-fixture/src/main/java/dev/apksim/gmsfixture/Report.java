package dev.apksim.gmsfixture;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.google.android.gms.common.api.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Every result: one logcat line "gms-fixture: ITEM RESULT", and the same text on the screen. */
final class Report {
  private static final Handler MAIN = new Handler(Looper.getMainLooper());
  /** The lines so far, and who shows new ones; both on the main thread only. */
  static final List<String> LINES = new ArrayList<>();
  static Consumer<String> screen;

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
