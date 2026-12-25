package dev.apksim.gmsfixture;

import static androidx.test.espresso.intent.Intents.intended;
import static androidx.test.espresso.intent.Intents.intending;
import static androidx.test.espresso.intent.matcher.IntentMatchers.hasComponent;
import static androidx.test.espresso.intent.matcher.IntentMatchers.isInternal;
import static dev.apksim.gmsfixture.PlayScreensTest.gms;
import static org.hamcrest.Matchers.not;

import android.app.Activity;
import android.app.Instrumentation.ActivityResult;
import android.widget.Button;
import android.view.View;
import android.view.ViewGroup;
import androidx.test.core.app.ActivityScenario;
import androidx.test.espresso.intent.Intents;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

/**
 * Espresso Intents and the Play services screens, as on a device: a stub replaces a screen the app starts itself (the
 * old GoogleSignIn's, and the Billing Library's ProxyBillingActivity), while the Play Store's screen, started from an
 * IntentSender, goes past the stubs, since Activity.startIntentSenderForResult never reaches Instrumentation. And a
 * result the test hands the app itself while the real screen waits (`gms signin next wait`).
 */
public class IntentStubsTest {
  private static final String SIGN_IN_HUB = "com.google.android.gms.auth.api.signin.internal.SignInHubActivity";
  private static final String PROXY_BILLING = "com.android.billingclient.api.ProxyBillingActivity";
  private static final String PRODUCT = "gms_fixture_fake_product";
  /** SignInScreen's request code. */
  private static final int LEGACY = 4;

  @Before
  public void watch() throws IOException {
    gms("signin account test@example.com");
    Intents.init();
  }

  @After
  public void release() {
    Intents.release();
  }

  @Test
  public void stubbedGoogleSignInGivesTheStubAlone() throws Exception {
    intending(hasComponent(SIGN_IN_HUB)).respondWith(new ActivityResult(Activity.RESULT_CANCELED, null));
    try (ActivityScenario<MainActivity> screen = open("signin")) {
      press(screen, "GoogleSignIn");
      assertOne(screen, "signin.legacy failure resultCode=0 ");
      intended(hasComponent(SIGN_IN_HUB));
    }
  }

  @Test
  public void aResultOfTheTestsOwnWhileTheScreenWaits() throws Exception {
    gms("signin next wait");
    try (ActivityScenario<MainActivity> screen = open("signin")) {
      press(screen, "GoogleSignIn");
      Thread.sleep(500);
      screen.onActivity(activity -> activity.onActivityResult(LEGACY, Activity.RESULT_CANCELED, null));
      assertOne(screen, "signin.legacy failure resultCode=0 ");
    }
  }

  @Test
  public void stubbedBillingActivityBuysNothing() throws Exception {
    gms("billing product add " + PRODUCT + " inapp 0.99 USD");
    intending(hasComponent(PROXY_BILLING)).respondWith(new ActivityResult(Activity.RESULT_CANCELED, null));
    try (ActivityScenario<MainActivity> screen = openBilling()) {
      press(screen, "launchBillingFlow");
      Thread.sleep(2000);
      intended(hasComponent(PROXY_BILLING));
      Assert.assertEquals(List.of(), lines(screen, "billing.updated "));
    }
  }

  /** Every start to another app stubbed: the purchase goes through, as the Play Store's start is an IntentSender's. */
  @Test
  public void stubsDoNotCatchThePlayStoresIntentSender() throws Exception {
    gms("billing product add " + PRODUCT + " inapp 0.99 USD");
    intending(not(isInternal())).respondWith(new ActivityResult(Activity.RESULT_CANCELED, null));
    try (ActivityScenario<MainActivity> screen = openBilling()) {
      press(screen, "launchBillingFlow");
      assertOne(screen, "billing.updated code=0 ");
    }
  }

  private static ActivityScenario<MainActivity> openBilling() throws InterruptedException {
    ActivityScenario<MainActivity> screen = open("billing");
    for (int i = 0; i < 200
        && (lines(screen, "billing.products ").isEmpty() || lines(screen, "billing.purchases ").isEmpty()); i++) {
      Thread.sleep(50);
    }
    return screen;
  }

  private static ActivityScenario<MainActivity> open(String name) {
    ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class);
    screen.onActivity(activity -> Report.LINES.clear());
    press(screen, name);
    return screen;
  }

  private static List<String> lines(ActivityScenario<MainActivity> screen, String prefix) {
    List<String> found = new ArrayList<>();
    screen.onActivity(activity -> {
      for (String line : Report.LINES) if (line.startsWith(prefix)) found.add(line);
    });
    return found;
  }

  /** One line starting with prefix, and no second result within a second of it. */
  private static void assertOne(ActivityScenario<MainActivity> screen, String prefix) throws InterruptedException {
    String item = prefix.substring(0, prefix.indexOf(' ') + 1);
    for (int i = 0; i < 200 && lines(screen, item).isEmpty(); i++) Thread.sleep(50);
    Thread.sleep(1000);
    List<String> got = lines(screen, item);
    Assert.assertTrue(got.toString(), got.size() == 1 && got.get(0).startsWith(prefix));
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
}
