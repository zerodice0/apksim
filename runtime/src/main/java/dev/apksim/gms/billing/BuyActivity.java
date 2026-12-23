package dev.apksim.gms.billing;

import android.app.Activity;
import android.content.Intent;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play Store's purchase sheet, answered without one: the outcome is `gms billing next`'s (default: bought). Two
 * cases show a dialog first: a product the store does not have (the store's error, then ERROR, as measured on a device)
 * and a user choice billing app's choice of payment.
 */
public final class BuyActivity implements GmsActivity {
  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    String productId = intent.getStringExtra("productId");
    if (Catalog.of(gms).get(productId, intent.getStringExtra("type")) == null) {
      StoreScreens.show(request, "Error", "The item you requested is not available for purchase.", chosen -> {
        gms.log("billing", "purchase of " + productId + ": not sold (response code " + BillingService.ERROR + ")");
        answer(request, BillingService.ERROR);
      }, "OK");
    } else if (intent.getBooleanExtra("choice", false)) {
      StoreScreens.show(request, "Choose how to pay", "Buy " + productId + " with:", chosen -> {
        switch (chosen) {
          case 0 -> buy(request);
          case 1 -> alternative(request);
          default -> answer(request, BillingService.USER_CANCELED);
        }
      }, "Google Play", "Alternative billing");
    } else {
      buy(request);
    }
  }

  private static void buy(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    String productId = intent.getStringExtra("productId");
    Purchases owned = Purchases.of(gms);
    String outcome = owned.takeNext();
    int code;
    if (outcome.equals("cancel")) {
      code = BillingService.USER_CANCELED;
    } else if (outcome.startsWith("error ")) {
      code = Integer.parseInt(outcome.substring("error ".length()));
    } else if (owned.owns(productId)) {
      code = BillingService.ITEM_ALREADY_OWNED;  // the same product's sheet, shown twice
    } else {
      code = BillingService.OK;
    }
    gms.log("billing", "purchase of " + productId + ": " + outcome + " (response code " + code + ")");
    if (code != BillingService.OK) {
      answer(request, code);
      return;
    }
    Purchases.Purchase purchase = owned.buy(productId, intent.getStringExtra("type"), outcome.equals("pending"),
        intent.getStringExtra("accountId"), intent.getStringExtra("profileId"), intent.getStringExtra("replaced"));
    Intent result = new Intent().putExtras(BillingService.result(code));
    try {
      String data = purchase.data(gms.app().getPackageName(), null);
      result.putExtra("INAPP_PURCHASE_DATA", data).putExtra("INAPP_DATA_SIGNATURE", PurchaseKey.of(gms).sign(data));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    request.finish(Activity.RESULT_OK, result);
  }

  /** The user chose the app's own billing: the UserChoiceBillingListener gets the details, and nothing is bought. */
  private static void alternative(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    String productId = intent.getStringExtra("productId");
    String details;
    try {
      details = new JSONObject().put("externalTransactionToken", Purchases.of(gms).externalToken())
          .putOpt("originalExternalTransactionId", intent.getStringExtra("originalExternalTransactionId"))
          .put("products", new JSONArray().put(new JSONObject().put("productId", productId)
              .put("productType", intent.getStringExtra("type")).putOpt("offerToken",
                  intent.getStringExtra("offerToken"))))
          .toString();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    gms.log("billing", "purchase of " + productId + ": the user chose alternative billing");
    request.finish(Activity.RESULT_OK, new Intent().putExtras(BillingService.result(BillingService.OK))
        .putExtra("ALTERNATIVE_BILLING_USER_CHOICE_DATA", details));
  }

  private static void answer(GmsActivityRequest request, int code) {
    request.finish(Activity.RESULT_CANCELED, new Intent().putExtras(BillingService.result(code)));
  }
}
