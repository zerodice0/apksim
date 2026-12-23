package dev.apksim.gmsfixture;

import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Assert;
import org.junit.Test;

/**
 * A Play Integrity remediation dialog in an instrumented test: the library's PlayCoreDialogWrapperActivity is started
 * and the outcome `apksim gms integrity next dialog` set reaches the app. For apksim with --play-services sim.
 */
public class IntegrityDialogTest {
  @Test
  public void dialogSucceeds() throws Exception {
    gms("integrity next dialog successful");
    Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse("gmsfixture://integrity"))
        .setClass(ApplicationProvider.getApplicationContext(), MainActivity.class);
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(open)) {
      screen.onActivity(activity -> Report.LINES.clear());
      press(screen, "Classic token");
      await(screen, "integrity.classic ok ");
      press(screen, "Licensed dialog");
      await(screen, "integrity.dialog ok code=3");
    }
  }

  private static void press(ActivityScenario<MainActivity> screen, String text) {
    screen.onActivity(activity -> {
      Button button = find(activity.getWindow().getDecorView(), text);
      Assert.assertNotNull("no button " + text, button);
      button.performClick();
    });
  }

  private static Button find(View view, String text) {
    if (view instanceof Button && text.contentEquals(((Button) view).getText())) return (Button) view;
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) {
        Button found = find(group.getChildAt(i), text);
        if (found != null) return found;
      }
    }
    return null;
  }

  /** Waits for a line of the screen that starts with prefix. */
  private static void await(ActivityScenario<MainActivity> screen, String prefix) throws InterruptedException {
    AtomicBoolean found = new AtomicBoolean();
    for (int i = 0; i < 200 && !found.get(); i++) {
      Thread.sleep(50);
      screen.onActivity(activity -> {
        for (String line : Report.LINES) {
          if (line.startsWith(prefix)) found.set(true);
        }
      });
    }
    Assert.assertTrue("no line " + prefix, found.get());
  }

  private static void gms(String args) throws IOException {
    ParcelFileDescriptor out = InstrumentationRegistry.getInstrumentation().getUiAutomation()
        .executeShellCommand("apksim gms " + args);
    ByteArrayOutputStream answer = new ByteArrayOutputStream();
    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(out)) {
      byte[] buffer = new byte[1024];
      for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) answer.write(buffer, 0, n);
    }
    String said = answer.toString("UTF-8");
    Assert.assertTrue("gms " + args + ": " + said, said.startsWith("ok"));
  }
}
