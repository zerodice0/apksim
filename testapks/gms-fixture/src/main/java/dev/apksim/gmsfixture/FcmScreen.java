package dev.apksim.gmsfixture;

import android.Manifest;
import android.content.Context;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

final class FcmScreen extends Screen {
  FcmScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("get token", this::getToken);
    activity.button("request notification permission",
        () -> activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 3));
    Config.initFirebase(activity, activity.getIntent());
    getToken();
  }

  private void getToken() {
    try {
      FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
        if (task.isSuccessful()) token(activity, "fcm.token", task.getResult());
        else if (task.getException() != null) Report.failure("fcm.token", task.getException());
        else Report.line("fcm.token", "canceled");
      });
    } catch (RuntimeException e) {
      Report.failure("fcm.token", e);
    }
  }

  /** The whole token goes to files/fcm-token.txt; the log gets its first 12 characters. */
  static void token(Context context, String item, String token) {
    try (OutputStream out = context.openFileOutput("fcm-token.txt", Context.MODE_PRIVATE)) {
      out.write(token.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      Report.failure(item, e);
    }
    Report.line(item, "ok prefix=" + token.substring(0, Math.min(12, token.length())) + " length=" + token.length());
  }
}
