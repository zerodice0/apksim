package dev.apksim.gms.billing;

import android.app.Activity;
import android.content.Intent;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play Store's purchase sheet, answered without one: the outcome is `gms billing next`'s (default: bought). Two
 * cases show a dialog first: a product the store does not have (the store's error, then ERROR, as measured on a device)
 * and the choice of payment of an app that offers its own billing.
 */
public final class BuyActivity implements GmsActivity {
  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    List<String> products = intent.getStringArrayListExtra("products");
    String names = String.join("+", products);
    Catalog catalog = Catalog.of(gms);
    if (products.stream().anyMatch(each -> catalog.get(each, intent.getStringExtra("type")) == null)) {
      StoreScreens.show(request, "Error", "The item you requested is not available for purchase.", chosen -> {
        gms.log("billing", "purchase of " + names + ": not sold (response code " + BillingService.ERROR + ")");
        answer(request, BillingService.ERROR);
      }, "OK");
    } else if (intent.hasExtra("choice")) {
      StoreScreens.show(request, "Choose how to pay", "Buy " + names + " with:", chosen -> {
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
    List<String> products = intent.getStringArrayListExtra("products");
    String replaced = intent.getStringExtra("replaced");
    Purchases owned = Purchases.of(gms);
    String outcome = owned.takeNext();
    int code;
    if (outcome.equals("cancel")) {
      code = BillingService.USER_CANCELED;
    } else if (outcome.startsWith("error ")) {
      code = Integer.parseInt(outcome.substring("error ".length()));
    } else if (products.stream().anyMatch(each -> owned.owns(each, replaced))) {
      code = BillingService.ITEM_ALREADY_OWNED;  // the same product's sheet, shown twice
    } else {
      code = BillingService.OK;
    }
    gms.log("billing", "purchase of " + String.join("+", products) + ": " + outcome + " (response code " + code + ")");
    if (code != BillingService.OK) {
      answer(request, code);
      return;
    }
    Purchases.Purchase purchase = owned.buy(products, intent.getStringExtra("type"), outcome.equals("pending"),
        intent.getStringExtra("accountId"), intent.getStringExtra("profileId"), replaced);
    Intent result = new Intent().putExtras(BillingService.result(code));
    try {
      String data = purchase.data(gms.app().getPackageName(), null);
      result.putExtra("INAPP_PURCHASE_DATA", data).putExtra("INAPP_DATA_SIGNATURE", PurchaseKey.of(gms).sign(data));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    request.finish(Activity.RESULT_OK, result);
  }

  /**
   * The user chose the app's own billing: its UserChoiceBillingListener or DeveloperProvidedBillingListener gets the
   * details, and nothing is bought.
   */
  private static void alternative(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    List<String> products = intent.getStringArrayListExtra("products");
    List<String> offers = intent.getStringArrayListExtra("offerTokens");
    String token = intent.getStringExtra("externalTransactionToken");
    String link = intent.getStringExtra("linkUri");
    String details;
    try {
      JSONArray list = new JSONArray();
      for (int i = 0; i < products.size(); i++) {
        list.put(new JSONObject().put("productId", products.get(i)).put("productType", intent.getStringExtra("type"))
            .putOpt("offerToken", offers == null || i >= offers.size() ? null : offers.get(i)));
      }
      details = new JSONObject()
          .put("externalTransactionToken", token != null ? token : Purchases.of(gms).externalToken())
          .putOpt("originalExternalTransactionId", intent.getStringExtra("originalExternalTransactionId"))
          .putOpt("linkUri", link)
          .put("products", list)
          .toString();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    gms.log("billing", "purchase of " + String.join("+", products) + ": the user chose alternative billing"
        + (link != null && intent.getBooleanExtra("open", false) ? "; a device would now open " + link : ""));
    request.finish(Activity.RESULT_OK, new Intent().putExtras(BillingService.result(BillingService.OK))
        .putExtra("ALTERNATIVE_BILLING_USER_CHOICE_DATA", details));
  }

  private static void answer(GmsActivityRequest request, int code) {
    request.finish(Activity.RESULT_CANCELED, new Intent().putExtras(BillingService.result(code)));
  }
}
