package dev.apksim.gms;

import android.app.Activity;
import android.content.Intent;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** For-result starts that leave the app for Play services or the Play Store (ActivityResults.outside). */
public final class GmsActivities {
  private GmsActivities() {}

  /**
   * Whether {@code className} is a client library's own activity between the app and a screen here: the old
   * GoogleSignIn's hub, the billing library's purchase proxy, or Play Core's dialog wrapper (Play Integrity). A test
   * run, which starts no activity, starts these.
   */
  public static boolean libraryActivity(String className) {
    return className.equals("com.google.android.gms.auth.api.signin.internal.SignInHubActivity")
        || className.equals("com.android.billingclient.api.ProxyBillingActivity")
        || className.equals("com.google.android.play.core.common.PlayCoreDialogWrapperActivity");
  }

  /**
   * Answers {@code intent} if the table has its screen: then true, and {@code deliver} gets the result on the main
   * thread once the screen finishes. False leaves it to the caller.
   */
  public static boolean start(Activity requester, Intent intent, BiConsumer<Integer, Intent> deliver) {
    Gms gms = Gms.current();
    if (gms == null) return false;
    String pkg = intent.getPackage();
    if (pkg == null && intent.getComponent() != null) pkg = intent.getComponent().getPackageName();
    GmsTable.Screen row = GmsTable.screen(pkg, intent.getAction());
    if (row == null) return false;
    if (!GmsTable.present(row.impl())) {
      gms.refused(row.action());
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
