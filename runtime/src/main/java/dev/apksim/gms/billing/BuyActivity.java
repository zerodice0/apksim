package dev.apksim.gms.billing;

import android.app.Activity;
import android.content.Intent;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import org.json.JSONException;

/** The Play Store's purchase sheet, answered without one: the outcome is `gms billing next`'s (default: bought). */
public final class BuyActivity implements GmsActivity {
  @Override
  public void start(GmsActivityRequest request) {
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
    Intent result = new Intent().putExtras(BillingService.result(code));
    if (code != BillingService.OK) {
      request.finish(Activity.RESULT_CANCELED, result);
      return;
    }
    Purchases.Purchase purchase = owned.buy(productId, intent.getStringExtra("type"), outcome.equals("pending"),
        intent.getStringExtra("accountId"), intent.getStringExtra("profileId"), intent.getStringExtra("replaced"));
    try {
      String data = purchase.data(gms.app().getPackageName(), null);
      result.putExtra("INAPP_PURCHASE_DATA", data).putExtra("INAPP_DATA_SIGNATURE", PurchaseKey.of(gms).sign(data));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    request.finish(Activity.RESULT_OK, result);
  }
}
