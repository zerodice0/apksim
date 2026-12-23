package dev.apksim.gms;

import android.app.Activity;
import android.content.Intent;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** For-result starts that leave the app for Play services or the Play Store (ActivityResults.outside). */
public final class GmsActivities {
  private GmsActivities() {}

  /** The stand-in's screen activity: in the app's package, as Robolectric launches every activity, and hidden. */
  public static final String SCREEN_ACTIVITY = "dev.apksim.gms.signin.ScreenActivity";

  /**
   * Whether {@code className} is an activity a test run has to start, though it starts none of the app's: a client
   * library's own on the way to a screen here (the old GoogleSignIn's hub, the billing library's two proxies (purchases
   * and in-app messages; the information dialogs), Play Core's dialog wrapper for Play Integrity, or the one that
   * resolves a ConnectionResult), or a screen of the stand-in (signin.ScreenActivity).
   */
  public static boolean libraryActivity(String className) {
    return className.equals("com.google.android.gms.auth.api.signin.internal.SignInHubActivity")
        || className.equals("com.android.billingclient.api.ProxyBillingActivity")
        || className.equals("com.android.billingclient.api.ProxyBillingActivityV2")
        || className.equals("com.google.android.play.core.common.PlayCoreDialogWrapperActivity")
        || className.equals("com.google.android.gms.common.api.GoogleApiActivity")
        || className.equals(SCREEN_ACTIVITY);
  }

  /**
   * Answers {@code intent} if the table has its screen: then true, and {@code deliver} gets the result on the main
   * thread once the screen finishes. False leaves it to the caller.
   */
  public static boolean start(Activity requester, Intent intent, BiConsumer<Integer, Intent> deliver) {
    Gms gms = Gms.current();
    if (gms == null) return false;
    GmsTable.Screen row = GmsTable.screen(intent);
    if (row == null) return false;
    if (!GmsTable.present(row.impl())) {
      gms.refused(intent.getAction());
      return false;
    }
    AtomicBoolean done = new AtomicBoolean();
    GmsActivity screen = gms.instance(row.impl(), GmsActivity.class);
    screen.start(new GmsActivityRequest() {
      @Override
      public Gms gms() {
        return gms;
      }

      @Override
      public Activity requester() {
        return requester;
      }

      @Override
      public Intent intent() {
        return intent;
      }

      @Override
      public void finish(int resultCode, Intent data) {
        // Posted, not called from here: a device delivers a result after startActivityForResult has returned.
        if (done.compareAndSet(false, true)) gms.onMain(() -> deliver.accept(resultCode, data));
      }
    });
    return true;
  }
}
