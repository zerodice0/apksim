package dev.apksim.gmsfixture;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.credentials.ClearCredentialStateException;
import android.credentials.ClearCredentialStateRequest;
import android.credentials.CredentialManager;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.net.Uri;
import android.os.Bundle;
import android.os.OutcomeReceiver;
import android.os.ParcelFileDescriptor;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * The flows that go through a Play services screen, in an instrumented test: the old GoogleSignIn (its result in
 * onActivityResult) and a purchase (its result in the PurchasesUpdatedListener), each succeeding and cancelled, the
 * account screen of "Sign in with Google" and the consent screen of the authorization API, which show over the app, and
 * the Play Store's dialogs, whose buttons the test presses: the alternative billing information dialog, and the
 * subscription center the app links to (a start not for a result). For
 * apksim with --play-services sim: the outcomes are set with `apksim gms` shell commands. Every test expects the empty
 * stand-in a new process has. One test leaves a sign-in under way, and the next one, by name, looks at what became of
 * its activities.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class PlayScreensTest {
  private static final String PRODUCT = "gms_fixture_fake_product";
  private static final String EMAIL = "test@example.com";

  /** The activities signInLeftRunning's Application saw created, and those of them not destroyed since. */
  private static final List<String> created = new ArrayList<>();
  private static final List<Activity> alive = new ArrayList<>();

  /** The framework's manager, kept by a test for the next one, as an app keeps it in a static. */
  private static CredentialManager kept;

  @Test
  public void keptCredentialManager() throws Exception {
    kept = ApplicationProvider.getApplicationContext().getSystemService(CredentialManager.class);
    clear(kept);
  }

  /** A device's system service lives on between tests: the kept manager answers, from the stand-in of this test. */
  @Test
  public void keptCredentialManagerInTheNextTest() throws Exception {
    Assume.assumeNotNull(kept);  // run alone
    clear(kept);
    gms("signin password add kept-user kept-password");
    gms("signin next ok");
    CompletableFuture<String> got = new CompletableFuture<>();
    kept.getCredential(ApplicationProvider.getApplicationContext(), new GetCredentialRequest.Builder(new Bundle())
            .addCredentialOption(new CredentialOption.Builder("android.credentials.TYPE_PASSWORD_CREDENTIAL",
                new Bundle(), new Bundle()).build()).build(),
        null, Runnable::run, new OutcomeReceiver<GetCredentialResponse, GetCredentialException>() {
          @Override
          public void onResult(GetCredentialResponse response) {
            got.complete(response.getCredential().getData().getString("androidx.credentials.BUNDLE_KEY_ID"));
          }

          @Override
          public void onError(GetCredentialException e) {
            got.completeExceptionally(e);
          }
        });
    Assert.assertEquals("kept-user", got.get(10, TimeUnit.SECONDS));
  }

  private static void clear(CredentialManager manager) throws Exception {
    CompletableFuture<Void> done = new CompletableFuture<>();
    manager.clearCredentialState(new ClearCredentialStateRequest(new Bundle()), null, Runnable::run,
        new OutcomeReceiver<Void, ClearCredentialStateException>() {
          @Override
          public void onResult(Void result) {
            done.complete(null);
          }

          @Override
          public void onError(ClearCredentialStateException e) {
            done.completeExceptionally(e);
          }
        });
    done.get(10, TimeUnit.SECONDS);
  }

  @Test
  public void signInLeftRunning() throws Exception {
    gms("signin account " + EMAIL);
    ApplicationProvider.<Application>getApplicationContext()
        .registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
          @Override
          public void onActivityCreated(Activity activity, Bundle state) {
            created.add(activity.getClass().getSimpleName());
            alive.add(activity);
          }

          @Override
          public void onActivityDestroyed(Activity activity) {
            alive.remove(activity);
          }

          @Override
          public void onActivityStarted(Activity activity) {}

          @Override
          public void onActivityResumed(Activity activity) {}

          @Override
          public void onActivityPaused(Activity activity) {}

          @Override
          public void onActivityStopped(Activity activity) {}

          @Override
          public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        });
    // Neither closed nor waited for: the test ends with the library's activity still to be started.
    press(open("signin"), "GoogleSignIn");
  }

  @Test
  public void signInLeftRunningThenGone() {
    Assume.assumeFalse(created.isEmpty());  // run alone: nothing was left
    Assert.assertTrue("not destroyed, of " + created + ": " + alive, alive.isEmpty());
  }

  @Test
  public void signInSucceeds() throws Exception {
    gms("signin account " + EMAIL);
    try (ActivityScenario<MainActivity> screen = open("signin")) {
      press(screen, "GoogleSignIn");
      Assert.assertEquals("signin.legacy ok resultCode=-1 email=" + EMAIL, await(screen, "signin.legacy "));
    }
  }

  @Test
  public void signInCancelled() throws Exception {
    gms("signin account " + EMAIL);
    gms("signin next cancel");
    try (ActivityScenario<MainActivity> screen = open("signin")) {
      press(screen, "GoogleSignIn");
      String line = await(screen, "signin.legacy ");
      Assert.assertTrue(line, line.startsWith("signin.legacy failure resultCode=0 ") && line.contains("code=12501"));
    }
  }

  @Test
  public void accountScreenSignsIn() throws Exception {
    gms("signin account " + EMAIL);
    try (ActivityScenario<MainActivity> screen = open("signin")) {
      press(screen, "Google button");
      tapDialog(screen, EMAIL);
      String line = await(screen, "signin.siwg ");
      Assert.assertTrue(line, line.startsWith("signin.siwg ok id=" + EMAIL));
    }
  }

  @Test
  public void consentScreenAuthorizes() throws Exception {
    gms("signin account " + EMAIL);
    Intent auth = new Intent(Intent.ACTION_VIEW, Uri.parse("gmsfixture://signin/auth"),
        ApplicationProvider.getApplicationContext(), MainActivity.class);
    try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(auth)) {
      screen.onActivity(activity -> Report.LINES.clear());
      press(screen, "Authorize");
      awaitDialog(screen, "Allow");
      // As a Play services screen on a device: not an activity of the app's to PackageManager or to the test's lifecycle
      // monitor, in which the app's own is paused.
      Assert.assertEquals(0, resumed().size());
      Context app = ApplicationProvider.getApplicationContext();
      for (ActivityInfo activity : app.getPackageManager()
          .getPackageInfo(app.getPackageName(), PackageManager.GET_ACTIVITIES).activities) {
        Assert.assertFalse(activity.name, activity.name.endsWith(".ScreenActivity"));
      }
      tapDialog(screen, "Allow");
      String line = await(screen, "auth.drive ");
      Assert.assertTrue(line, line.startsWith("auth.drive ok token=ya29.apksim-"));
      Assert.assertEquals(1, resumed().size());
    }
  }

  private static Collection<Activity> resumed() {
    List<Activity> resumed = new ArrayList<>();
    InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> resumed.addAll(
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)));
    return resumed;
  }

  /** Presses the button of the stand-in's screen (a dialog over the app), once it is up. */
  private static void tapDialog(ActivityScenario<MainActivity> screen, String text) throws InterruptedException {
    Button button = awaitDialog(screen, text);
    screen.onActivity(activity -> button.performClick());
  }

  private static Button awaitDialog(ActivityScenario<MainActivity> screen, String text) throws InterruptedException {
    AtomicReference<Button> found = new AtomicReference<>();
    for (int i = 0; i < 200 && found.get() == null; i++) {
      Thread.sleep(50);
      screen.onActivity(activity -> {
        for (View window : WindowInspector.getGlobalWindowViews()) {
          Button button = find(window, text);
          if (button != null) found.set(button);
        }
      });
    }
    Assert.assertNotNull("no screen with " + text, found.get());
    return found.get();
  }

  @Test
  public void purchaseSucceeds() throws Exception {
    gms("billing product add " + PRODUCT + " inapp 0.99 USD");
    try (ActivityScenario<MainActivity> screen = openBilling()) {
      press(screen, "launchBillingFlow");
      String line = await(screen, "billing.updated ");
      Assert.assertTrue(line, line.startsWith("billing.updated code=0 ")
          && line.endsWith("purchases=[" + PRODUCT + ":state=1]"));
    }
  }

  @Test
  public void purchaseCancelled() throws Exception {
    gms("billing product add " + PRODUCT + " inapp 0.99 USD");
    gms("billing next cancel");
    try (ActivityScenario<MainActivity> screen = openBilling()) {
      press(screen, "launchBillingFlow");
      String line = await(screen, "billing.updated ");
      Assert.assertTrue(line, line.startsWith("billing.updated code=1 ") && line.endsWith("purchases=null"));
    }
  }

  /**
   * The pages an error's resolution leads to come back cancelled, also through the library's GoogleApiActivity, which a
   * test run starts for that. (The error dialog's button is in a window of its own: scripts/gms_checks/availability.py
   * presses it.)
   */
  @Test
  public void resolutionsComeBack() throws Exception {
    try (ActivityScenario<MainActivity> screen = open("availability")) {
      press(screen, "disabled intent");
      Assert.assertEquals("availability.resolved intent resultCode=0", await(screen, "availability.resolved intent "));
      press(screen, "resolver");
      Assert.assertEquals("availability.resolved resolver resultCode=0",
          await(screen, "availability.resolved resolver "));
    }
  }

  @Test
  public void alternativeBillingDialogAccepted() throws Exception {
    gms("billing enroll alternative-billing-only on");
    try (ActivityScenario<MainActivity> screen = open("programs")) {
      await(screen, "programs.connect ");
      press(screen, "altDialog");
      pressDialog("Continue");
      Assert.assertEquals("programs.alternativeDialogClosed code=0", await(screen, "programs.alternativeDialogClosed "));
    }
  }

  @Test
  public void subscriptionCancelledInTheStore() throws Exception {
    String subscription = "gms_fixture_fake_sub_basic";
    gms("billing product add " + PRODUCT + " inapp 0.99 USD");
    gms("billing product add " + subscription + " subs 1.99 USD");
    try (ActivityScenario<MainActivity> screen = openBilling()) {
      press(screen, "subscribeBasic");
      await(screen, "billing.updated ");
      press(screen, "manageSubscription");
      pressDialog("Cancel subscription");
      Assert.assertEquals("billing.resumed code=0 message=\"\" purchases=[" + subscription + ":state=1 cancelled]",
          await(screen, "billing.resumed "));
    }
  }

  /** Presses a button of a dialog over the screen, once it is up. */
  private static void pressDialog(String text) throws InterruptedException {
    AtomicReference<Button> found = new AtomicReference<>();
    for (int i = 0; i < 200 && found.get() == null; i++) {
      Thread.sleep(50);
      InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
        for (View window : WindowInspector.getGlobalWindowViews()) {
          Button button = find(window, text);
          if (button != null) {
            found.set(button);
            button.performClick();
            return;
          }
        }
      });
    }
    Assert.assertNotNull("no dialog button " + text, found.get());
  }

  /** The billing screen, connected, with its product known and nothing owned: what an empty stand-in answers. */
  private static ActivityScenario<MainActivity> openBilling() throws Exception {
    ActivityScenario<MainActivity> screen = open("billing");
    String products = await(screen, "billing.products ");
    Assert.assertTrue(products, products.contains(" found=" + PRODUCT + " "));
    String owned = await(screen, "billing.purchases ");
    Assert.assertTrue(owned, owned.endsWith("purchases=[]"));
    return screen;
  }

  private static ActivityScenario<MainActivity> open(String name) {
    ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class);
    screen.onActivity(activity -> Report.LINES.clear());  // an earlier test's: the app's statics live on
    press(screen, name);  // the menu's button
    return screen;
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

  /** The screen's first line that starts with prefix. */
  private static String await(ActivityScenario<MainActivity> screen, String prefix) throws InterruptedException {
    AtomicReference<String> found = new AtomicReference<>();
    AtomicReference<String> all = new AtomicReference<>();
    for (int i = 0; i < 200 && found.get() == null; i++) {
      Thread.sleep(50);
      screen.onActivity(activity -> {
        all.set(Report.LINES.toString());
        for (String line : Report.LINES) {
          if (line.startsWith(prefix) && found.get() == null) found.set(line);
        }
      });
    }
    Assert.assertNotNull("no line " + prefix + "in " + all.get(), found.get());
    return found.get();
  }

  /** `apksim gms ARGS`, as a test sets what the stand-in answers. */
  static void gms(String args) throws IOException {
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
