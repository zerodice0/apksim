package dev.apksim.gmsfixture.oldfcm;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import com.google.firebase.iid.FirebaseInstanceId;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Asks for a token on launch and at "get token", and deletes it at "delete token". The whole token goes to
 * files/fcm-token.txt. Each result is one "gms-fixture: ITEM RESULT" log line.
 */
@SuppressWarnings("deprecation")
public class OldFcmActivity extends Activity {
  static void line(String item, String result) {
    Log.i("gms-fixture", item + " " + result.replace('\n', ' '));
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setFitsSystemWindows(true);
    button(root, "get token", this::getToken);
    button(root, "delete token", this::deleteToken);
    setContentView(root);
    getToken();
  }

  private void button(LinearLayout root, String text, Runnable pressed) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    root.addView(button);
  }

  /** getToken(sender, scope) asks Play services and waits: never on the main thread. */
  private void getToken() {
    new Thread(() -> {
      try {
        String token = FirebaseInstanceId.getInstance().getToken(OldFcmApp.SENDER, "FCM");
        try (OutputStream out = new FileOutputStream(new java.io.File(getFilesDir(), "fcm-token.txt"))) {
          out.write(token.getBytes(StandardCharsets.UTF_8));
        }
        line("oldfcm.token", "ok prefix=" + token.substring(0, Math.min(12, token.length())) + " length=" + token.length());
      } catch (IOException | RuntimeException e) {
        line("oldfcm.token", "failure " + e);
      }
    }, "fixture-old-token").start();
  }

  private void deleteToken() {
    new Thread(() -> {
      try {
        FirebaseInstanceId.getInstance().deleteToken(OldFcmApp.SENDER, "FCM");
        line("oldfcm.delete", "ok");
      } catch (IOException | RuntimeException e) {
        line("oldfcm.delete", "failure " + e);
      }
    }, "fixture-old-delete").start();
  }
}
