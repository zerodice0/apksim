package dev.apksim.gms.billing;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;

/**
 * The Play Store's screens that wait for a person, drawn as dialogs over the activity that asked: in-app messages, the
 * information dialogs of alternative billing and offers and the subscription management actions (over the billing
 * library's transparent proxies), and the subscription center an app links to (over the app's own activity, paused
 * meanwhile). A test presses their buttons as it presses the app's.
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
    if (Intent.ACTION_VIEW.equals(intent.getAction())) {
      subscriptions(request);
      return;
    }
    switch (String.valueOf(intent.getStringExtra("screen"))) {
      case "message" -> message(request);
      case "manage" -> manage(request);
      case "alternative-billing" -> show(request, "Alternative billing",
          "This app offers purchases that are not billed by Google Play.", chosen -> {
            if (chosen == 0) Purchases.of(gms).inform(Purchases.ALTERNATIVE_ONLY);
            finish(request, chosen == 0);
          }, "Continue", "Cancel");
      case "program-information" -> show(request, "Choose how to pay",
          "This app lets you choose between Google Play's billing and its own.", chosen -> {
            if (chosen == 0) Purchases.of(gms).inform(Purchases.BILLING_CHOICE);
            finish(request, chosen == 0);
          }, "Continue", "Cancel");
      case "external-offer" -> show(request, "Leaving Google Play",
          "This app offers purchases outside Google Play.", chosen -> finish(request, chosen == 0), "Continue",
          "Cancel");
      // The information screens of an app not in the program, as devices showed them.
      case "alternative-billing-unavailable" -> show(request, "Alternative billing",
          "This app is not in the alternative billing program.", chosen -> finish(request, false), "OK");
      case "program-unavailable" -> show(request, "Choose how to pay", "Something went wrong.",
          chosen -> finish(request, false), "OK");
      case "server-error" -> show(request, "Error", "Server error.", chosen -> request.finish(Activity.RESULT_CANCELED,
          new Intent().putExtras(BillingService.result(BillingService.ERROR))), "OK");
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

  /**
   * The in-app message of a subscription: a declined payment, else a price increase or step up waiting for consent.
   * InAppMessageResult's code is 1 (updated) once fixed or accepted, else 0 (no action).
   */
  private static void message(GmsActivityRequest request) {
    Gms gms = request.gms();
    Purchases owned = Purchases.of(gms);
    String token = request.intent().getStringExtra("token");
    Purchases.Purchase purchase = owned.byToken(token);
    String name = purchase == null ? "your subscription" : String.join(" + ", purchase.products());
    boolean declined = purchase == null || purchase.payment() != null;
    String action = declined ? "FIX_PAYMENT"
        : purchase.unconfirmed() != null ? "CONFIRM_PRICE_CHANGE" : "CONFIRM_PRICE_STEP_UP";
    String title = declined ? "Payment declined" : "Price change";
    String text = declined ? "Fix your payment method to keep " + name + "." : priceNotice(purchase, action);
    show(request, title, text, chosen -> {
      boolean done = chosen == 0
          && (declined ? owned.payment(token, null) == null : owned.confirm(token, action));
      Intent result = new Intent().putExtra("IN_APP_MESSAGE_RESPONSE_CODE", done ? 1 : 0);
      if (done) result.putExtra("IN_APP_MESSAGE_PURCHASE_TOKEN", token);
      request.finish(Activity.RESULT_OK, result);
    }, declined ? "Update payment method" : "Accept new price", "Not now");
  }

  /** What a price increase (CONFIRM_PRICE_CHANGE) or step up (CONFIRM_PRICE_STEP_UP) changes, and when. */
  private static String priceNotice(Purchases.Purchase purchase, String action) {
    Term term = purchase.term();
    Term.Change change = action.equals("CONFIRM_PRICE_CHANGE") ? purchase.unconfirmed() : purchase.stepUp();
    String name = String.join(" + ", purchase.products());
    String when = action.equals("CONFIRM_PRICE_CHANGE") ? "with the first renewal on or after " : "on ";
    return "The price of " + name + " goes up from " + price(term.price, term) + " to " + price(change.price(), term)
        + " " + when + date(change.from()) + ". Accept it to keep the subscription.";
  }

  private static String price(long micros, Term term) {
    return Catalog.formatted(BigDecimal.valueOf(micros, 6), term.currency);
  }

  private static String date(long at) {
    return DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(at));
  }

  /**
   * One subscription management action (launchSubscriptionManagementActionFlow). Done, the flow is answered OK and the
   * purchases listener is told the purchase as it is now; dismissed, USER_CANCELED. An action the subscription does not
   * have now says so, then answers USER_CANCELED and tells the listener the purchase as it is.
   */
  private static void manage(GmsActivityRequest request) {
    Gms gms = request.gms();
    Purchases owned = Purchases.of(gms);
    String token = request.intent().getStringExtra("token");
    String action = request.intent().getStringExtra("action");
    Purchases.Purchase purchase = owned.byToken(token);
    if (purchase == null || !purchase.actions().contains(action)) {
      show(request, "Subscription", "This action is not available.", chosen -> {
        finish(request, false);
        told(gms, token);
      }, "OK");
      return;
    }
    String name = String.join(" + ", purchase.products());
    IntConsumer done = chosen -> {
      boolean ok = chosen >= 0 && switch (action) {
        case "CANCEL" -> chosen == 0 && owned.cancel(token, true);
        case "RESTORE" -> chosen == 0 && owned.cancel(token, false);
        case "PAUSE" -> owned.pause(token, purchase.term().pauses().get(chosen)) == null;
        case "RESUME" -> chosen == 0 && owned.resume(token);
        case "FIX_PAYMENT" -> chosen == 0 && owned.payment(token, null) == null;
        default -> chosen == 0 && owned.confirm(token, action);  // CONFIRM_PRICE_CHANGE, CONFIRM_PRICE_STEP_UP
      };
      finish(request, ok);
      if (ok) {
        gms.log("billing", "subscription " + name + ": " + action);
        told(gms, token);
      }
    };
    switch (action) {
      case "CANCEL" -> show(request, name, "Cancel this subscription?", done, "Cancel subscription", "Keep");
      case "RESTORE" -> show(request, name, "Resubscribe: it renews again.", done, "Resubscribe", "Close");
      case "PAUSE" -> {
        List<String> lengths = purchase.term().pauses();
        String[] items = lengths.stream().map(StoreScreens::length).toArray(String[]::new);
        open(request, "Pause " + name + " for", builder -> {}, items, done);
      }
      case "RESUME" -> show(request, name,
          purchase.paused() ? "Resume it now?" : "Keep it from pausing?", done, "Resume", "Close");
      case "FIX_PAYMENT" -> show(request, name, "Fix your payment method to keep it.", done, "Update payment method",
          "Not now");
      default -> show(request, name, priceNotice(purchase, action), done, "Accept new price", "Not now");
    }
  }

  /** Tells the app's purchases listener the purchase with the token as it is now; none for one that is gone. */
  private static void told(Gms gms, String token) {
    Purchases.Purchase now = Purchases.of(gms).byToken(token);
    BillingService.updated(gms, now == null ? List.of() : List.of(now));
  }

  /** "1 week", "3 months" for an ISO 8601 pause length. */
  private static String length(String period) {
    String unit = period.endsWith("W") ? "week" : "month";
    String count = period.substring(1, period.length() - 1);
    return count + " " + unit + (count.equals("1") ? "" : "s");
  }

  /**
   * The subscription center of https://play.google.com/store/account/subscriptions: the app's subscriptions, or with
   * sku= and package= one of them, each to cancel or restore. The app is paused meanwhile and resumed after, so that one
   * that asks for its purchases again in onResume sees the change.
   */
  private static void subscriptions(GmsActivityRequest request) {
    Gms gms = request.gms();
    Uri uri = request.intent().getData();
    String packageName = uri.getQueryParameter("package");
    String sku = uri.getQueryParameter("sku");
    List<Purchases.Purchase> listed = new ArrayList<>();
    if (packageName == null || packageName.equals(gms.app().getPackageName())) {
      for (Purchases.Purchase purchase : Purchases.of(gms).all()) {
        if (purchase.type().equals("subs") && !purchase.pending() && (sku == null || purchase.products().contains(sku))) {
          listed.add(purchase);
        }
      }
    }
    Activity activity = request.requester();
    gms.log("billing", "subscription center opened: " + listed.size() + " subscriptions");
    Runnable left = () -> {
      gms.onMain(() -> resume(activity));
      request.finish(Activity.RESULT_CANCELED, null);
    };
    gms.onMain(() -> {
      pause(activity);
      if (sku != null && listed.size() == 1) {
        subscription(request, listed.get(0), left);
      } else if (listed.isEmpty()) {
        show(request, "Subscriptions", "You have no subscriptions of this app.", chosen -> left.run(), "Close");
      } else {
        String[] names = listed.stream()
            .map(p -> String.join(" + ", p.products())
                + (p.prepaid() ? " (prepaid)" : p.paused() ? " (paused)" : p.canceled() ? " (cancelled)" : " (active)"))
            .toArray(String[]::new);
        open(request, "Subscriptions", builder -> {}, names, chosen -> {
          if (chosen < 0) left.run();
          else subscription(request, listed.get(chosen), left);
        });
      }
    });
  }

  private static void subscription(GmsActivityRequest request, Purchases.Purchase purchase, Runnable left) {
    Gms gms = request.gms();
    String name = String.join(" + ", purchase.products());
    if (purchase.prepaid()) {
      show(request, name, "Prepaid: it ends " + date(purchase.term().end) + ".", chosen -> left.run(), "Close");
      return;
    }
    boolean paused = purchase.paused();
    String action = purchase.unconfirmed() != null ? "CONFIRM_PRICE_CHANGE"
        : purchase.stepUp() != null ? "CONFIRM_PRICE_STEP_UP" : null;
    String state = paused ? "Paused." : purchase.canceled() ? "Cancelled: it does not renew."
        : purchase.payment() != null ? "Its last payment was declined."
        : action != null ? priceNotice(purchase, action) : "It renews automatically.";
    String change = paused ? "Resume" : purchase.canceled() ? "Resubscribe" : "Cancel subscription";
    IntConsumer changed = chosen -> {
      if (chosen == 0) {
        Purchases owned = Purchases.of(gms);
        if (paused ? owned.resume(purchase.token()) : owned.cancel(purchase.token(), !purchase.canceled())) {
          gms.log("billing", "subscription " + name + (paused ? " resumed"
              : purchase.canceled() ? " restored" : " cancelled"));
        }
      }
      left.run();
    };
    if (action == null) {
      show(request, name, state, changed, change, "Close");
      return;
    }
    // A price to accept: the same screen takes it.
    show(request, name, state, chosen -> {
      if (chosen == 0 && Purchases.of(gms).confirm(purchase.token(), action)) {
        gms.log("billing", "subscription " + name + ": " + action);
      }
      changed.accept(chosen == 1 ? 0 : -1);
    }, "Accept new price", change, "Close");
  }

  private static void pause(Activity activity) {
    if (activity.isResumed()) controller(activity).pause();
  }

  private static void resume(Activity activity) {
    // Not one that has been stopped meanwhile (`home`): coming back resumes it.
    if (!activity.isDestroyed() && !activity.isResumed()
        && !ReflectionHelpers.<Boolean>getField(activity, "mStopped")) {
      controller(activity).resume();
    }
  }

  private static org.robolectric.android.controller.ActivityController<?> controller(Activity activity) {
    return ReflectionHelpers.getField(Shadow.extract(activity), "controller");
  }

  /** The information dialogs' answer: OK, or USER_CANCELED. */
  private static void finish(GmsActivityRequest request, boolean accepted) {
    request.finish(accepted ? Activity.RESULT_OK : Activity.RESULT_CANCELED, new Intent()
        .putExtras(BillingService.result(accepted ? BillingService.OK : BillingService.USER_CANCELED)));
  }

  /**
   * A dialog with a message and up to three buttons; {@code chosen} gets the pressed one's index, or -1 for a dismissal
   * (Back, or the activity under it destroyed). Called once, on the main thread.
   */
  static void show(GmsActivityRequest request, String title, String message, IntConsumer chosen, String... buttons) {
    open(request, title,
        builder -> builder.setMessage(message + "\n\nThe simulated Play Store of apksim: nothing is charged."), null,
        chosen, buttons);
  }

  /** As {@link #show}; with {@code items}, {@code chosen} gets the pressed item's index. */
  private static void open(GmsActivityRequest request, String title, Consumer<AlertDialog.Builder> content,
      String[] items, IntConsumer chosen, String... buttons) {
    Activity activity = request.requester();
    // Posted: a screen is asked for from the activity's onCreate, before it has a window.
    request.gms().onMain(() -> {
      if (activity.isFinishing() || activity.isDestroyed()) {
        chosen.accept(-1);
        return;
      }
      Application app = activity.getApplication();
      boolean[] answered = {false};
      Application.ActivityLifecycleCallbacks[] watch = {null};
      IntConsumer once = index -> {
        if (answered[0]) return;
        answered[0] = true;
        app.unregisterActivityLifecycleCallbacks(watch[0]);
        chosen.accept(index);
      };
      AlertDialog.Builder builder = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Light_Dialog_Alert)
          .setTitle(title).setOnCancelListener(dialog -> once.accept(-1));
      content.accept(builder);
      if (items != null) {
        builder.setItems(items, (dialog, which) -> once.accept(which))
            .setNegativeButton("Close", (dialog, which) -> once.accept(-1));
      }
      if (buttons.length > 0) builder.setPositiveButton(buttons[0], (dialog, which) -> once.accept(0));
      if (buttons.length > 1) builder.setNegativeButton(buttons[1], (dialog, which) -> once.accept(1));
      if (buttons.length > 2) builder.setNeutralButton(buttons[2], (dialog, which) -> once.accept(2));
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
