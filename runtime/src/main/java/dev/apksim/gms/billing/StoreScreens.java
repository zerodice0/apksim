package dev.apksim.gms.billing;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Intent;
import android.os.Bundle;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import java.util.function.IntConsumer;

/**
 * The Play Store's screens that wait for a person, drawn as dialogs over the activity that asked (the billing library's
 * transparent proxies): in-app messages and the information dialogs of alternative billing and external offers. A test
 * presses their buttons as it presses the app's.
 */
public final class StoreScreens implements GmsActivity {
  private static final String ACTION = "dev.apksim.gms.billing.SCREEN";

  /** The intent of one screen (GmsTable's billing-dialog row). */
  static Intent intent(String screen) {
    return new Intent(ACTION).setPackage(GmsGate.VENDING).putExtra("screen", screen);
  }

  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    switch (String.valueOf(intent.getStringExtra("screen"))) {
      case "message" -> message(request);
      case "alternative-billing" -> show(request, "Alternative billing",
          "This app offers purchases that are not billed by Google Play.", chosen -> {
            if (chosen == 0) Purchases.of(gms).inform();
            finish(request, chosen == 0);
          }, "Continue", "Cancel");
      case "external-offer" -> show(request, "Leaving Google Play",
          "This app offers purchases outside Google Play.", chosen -> finish(request, chosen == 0), "Continue",
          "Cancel");
      case "external-link" -> {
        String uri = intent.getStringExtra("uri");
        show(request, "Leaving Google Play", "You are leaving the app for " + uri, chosen -> {
          if (chosen == 0) {
            gms.log("billing", "external link accepted"
                + (intent.getBooleanExtra("open", false) ? "; a device would now open " + uri : ": " + uri));
          }
          finish(request, chosen == 0);
        }, "Continue", "Cancel");
      }
      default -> request.finish(Activity.RESULT_CANCELED,
          new Intent().putExtras(BillingService.result(BillingService.ERROR)));
    }
  }

  /** A declined subscription payment: InAppMessageResult's code is 1 (updated) once fixed, else 0 (no action). */
  private static void message(GmsActivityRequest request) {
    Purchases owned = Purchases.of(request.gms());
    String token = request.intent().getStringExtra("token");
    Purchases.Purchase purchase = owned.byToken(token);
    String name = purchase == null ? "your subscription" : purchase.productId();
    show(request, "Payment declined", "Fix your payment method to keep " + name + ".", chosen -> {
      boolean fixed = chosen == 0 && owned.payment(token, null);
      Intent result = new Intent().putExtra("IN_APP_MESSAGE_RESPONSE_CODE", fixed ? 1 : 0);
      if (fixed) result.putExtra("IN_APP_MESSAGE_PURCHASE_TOKEN", token);
      request.finish(Activity.RESULT_OK, result);
    }, "Update payment method", "Not now");
  }

  /** The information dialogs' answer: OK, or USER_CANCELED. */
  private static void finish(GmsActivityRequest request, boolean accepted) {
    request.finish(accepted ? Activity.RESULT_OK : Activity.RESULT_CANCELED, new Intent()
        .putExtras(BillingService.result(accepted ? BillingService.OK : BillingService.USER_CANCELED)));
  }

  /**
   * A dialog with up to two buttons; {@code chosen} gets the pressed one's index, or -1 for a dismissal (Back, or the
   * activity under it destroyed). Called once, on the main thread.
   */
  static void show(GmsActivityRequest request, String title, String message, IntConsumer chosen, String... buttons) {
    Activity activity = request.requester();
    // Posted: the screen is asked for from the activity's onCreate, before it has a window.
    request.gms().onMain(() -> {
      if (activity.isFinishing() || activity.isDestroyed()) {
        chosen.accept(-1);
        return;
      }
      Application app = activity.getApplication();
      boolean[] answered = {false};
      AlertDialog.Builder builder = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Light_Dialog_Alert)
          .setTitle(title).setMessage(message + "\n\nThe simulated Play Store of apksim: nothing is charged.");
      Application.ActivityLifecycleCallbacks[] watch = {null};
      IntConsumer once = index -> {
        if (answered[0]) return;
        answered[0] = true;
        app.unregisterActivityLifecycleCallbacks(watch[0]);
        chosen.accept(index);
      };
      builder.setPositiveButton(buttons[0], (dialog, which) -> once.accept(0))
          .setOnCancelListener(dialog -> once.accept(-1));
      if (buttons.length > 1) builder.setNegativeButton(buttons[1], (dialog, which) -> once.accept(1));
      AlertDialog dialog = builder.create();
      dialog.setCanceledOnTouchOutside(false);
      watch[0] = new Gone(activity, () -> {
        dialog.dismiss();
        once.accept(-1);
      });
      app.registerActivityLifecycleCallbacks(watch[0]);
      dialog.show();
    });
  }

  /** Runs {@code then} when {@code activity} is destroyed: its dialog goes with it, and the app still gets an answer. */
  private record Gone(Activity activity, Runnable then) implements Application.ActivityLifecycleCallbacks {
    @Override
    public void onActivityDestroyed(Activity destroyed) {
      if (destroyed == activity) then.run();
    }

    @Override
    public void onActivityCreated(Activity a, Bundle state) {}

    @Override
    public void onActivityStarted(Activity a) {}

    @Override
    public void onActivityResumed(Activity a) {}

    @Override
    public void onActivityPaused(Activity a) {}

    @Override
    public void onActivityStopped(Activity a) {}

    @Override
    public void onActivitySaveInstanceState(Activity a, Bundle state) {}
  }
}
