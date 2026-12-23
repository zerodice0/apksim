package dev.apksim.gms.integrity;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Intent;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.ResultReceiver;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import java.util.Objects;

/**
 * The Play Store's remediation dialog. The library's PlayCoreDialogWrapperActivity starts the PendingIntent the
 * integrity service answered with for a result; here a dialog on that activity asks for the outcome, unless
 * `gms integrity next dialog` set it. The outcome goes to the wrapper's ResultReceiver, with the codes it sends itself:
 * 1 successful, 2 cancelled, 3 failed, which the library turns into IntegrityDialogResponseCode. A successful dialog
 * changes the verdict first, so that a token asked for from the app's listener has it.
 */
public final class DialogActivity implements GmsActivity {
  static final String ACTION = "dev.apksim.gms.integrity.DIALOG";
  /** IntegrityDialogTypeCode's names, from 1. */
  static final String[] NAMES = {"GET_LICENSED", "CLOSE_UNKNOWN_ACCESS_RISK", "CLOSE_ALL_ACCESS_RISK",
      "GET_INTEGRITY", "GET_STRONG_INTEGRITY"};
  private static final String[] ACCEPT = {"Get license", "Close all", "Close all", "Fix", "Fix"};
  private static final String[] ASKS = {
      "Get this app from Google Play, which licenses it to the account.",
      "Close the apps from outside Google Play that can capture the screen or control the device.",
      "Close every app that can capture the screen or control the device.",
      "Fix the device, the license and the app.",
      "Fix the device, the license, the app and Play Protect.",
  };

  @Override
  public void start(GmsActivityRequest request) {
    Intent intent = request.intent();
    int type = intent.getIntExtra("type", 0);
    String outcome = intent.getStringExtra("outcome");
    Activity wrapper = request.requester();
    // Both posted: the requester is still in the call that started the screen.
    if (outcome != null) {
      request.gms().onMain(() -> answer(request, wrapper, type, outcome));
    } else if (!wrapper.isDestroyed()) {
      new Shown(request, wrapper, type, intent.getIntExtra("error", 0)).showSoon();
    }
  }

  private static void answer(GmsActivityRequest request, Activity wrapper, int type, String outcome) {
    Gms gms = request.gms();
    IntegrityService.State.of(gms).dialogClosed(type, outcome);
    gms.log("integrity", "dialog " + NAMES[type - 1] + ": " + outcome);
    ResultReceiver receiver = wrapper.getIntent().getParcelableExtra("result_receiver", ResultReceiver.class);
    if (receiver == null) {  // not the library's wrapper: an activity result alone
      request.finish(outcome.equals("successful") ? Activity.RESULT_OK : Activity.RESULT_CANCELED, null);
      return;
    }
    receiver.send(outcome.equals("successful") ? 1 : outcome.equals("cancelled") ? 2 : 3, new Bundle());
    wrapper.finish();
  }

  /**
   * The dialog on the wrapper, and on the wrapper that replaces it when the activity is recreated. A wrapper destroyed
   * for good (`restart`, a test's end) takes it with it.
   */
  private static final class Shown implements Application.ActivityLifecycleCallbacks {
    private final GmsActivityRequest request;
    private final int type;
    private final int error;
    private final Parcelable confirmation;
    private final Class<?> wrapperClass;
    /** Null between a destroy and the instance that replaces it. */
    private Activity wrapper;
    private AlertDialog dialog;

    Shown(GmsActivityRequest request, Activity activity, int type, int error) {
      this.request = request;
      this.type = type;
      this.error = error;
      wrapper = activity;
      wrapperClass = activity.getClass();
      confirmation = activity.getIntent().getParcelableExtra("confirmation_intent", Parcelable.class);
      request.gms().app().registerActivityLifecycleCallbacks(this);
      request.gms().log("integrity", "dialog " + NAMES[type - 1] + " is up: tap " + ACCEPT[type - 1]
          + ", Cancel or Fail");
    }

    /** Posted: a window added from inside a resume would sit under the activity's own. */
    void showSoon() {
      Activity activity = wrapper;
      request.gms().onMain(() -> {
        if (wrapper == activity && dialog == null && !activity.isDestroyed()) show(activity);
      });
    }

    private void show(Activity activity) {
      dialog = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
          .setTitle("Google Play (apksim stand-in)")
          .setMessage(NAMES[type - 1] + "\n" + ASKS[type - 1] + (error == 0 ? "" : "\nThe request failed with error " + error + "."))
          .setPositiveButton(ACCEPT[type - 1], (d, which) -> choose("successful"))
          .setNegativeButton("Cancel", (d, which) -> choose("cancelled"))
          .setNeutralButton("Fail", (d, which) -> choose("failed"))
          .setOnCancelListener(d -> choose("cancelled"))
          .create();
      dialog.show();
    }

    private void choose(String outcome) {
      release();
      answer(request, wrapper, type, outcome);
    }

    private void release() {
      request.gms().app().unregisterActivityLifecycleCallbacks(this);
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle state) {
      if (wrapper == null && activity.getClass() == wrapperClass && Objects.equals(confirmation,
          activity.getIntent().getParcelableExtra("confirmation_intent", Parcelable.class))) {
        wrapper = activity;
      }
    }

    @Override
    public void onActivityResumed(Activity activity) {
      if (activity == wrapper && dialog == null) showSoon();
    }

    @Override
    public void onActivityPreDestroyed(Activity activity) {
      if (activity != wrapper) return;
      if (dialog != null && dialog.isShowing()) dialog.dismiss();
      dialog = null;
      wrapper = null;
      // A recreation makes the next instance in the same main-thread step, before this runs.
      request.gms().onMain(() -> {
        if (wrapper == null) release();
      });
    }

    @Override
    public void onActivityStarted(Activity activity) {}

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
  }
}
