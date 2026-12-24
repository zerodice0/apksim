package dev.apksim.gms.billing;

import android.app.Activity;
import android.content.Intent;
import dev.apksim.BillingSpec;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsActivity;
import dev.apksim.gms.GmsActivityRequest;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play Store's purchase sheet, answered without one: the outcome is `gms billing next`'s (default: bought). Two
 * cases show a dialog first: a product the store does not have (the store's error, then ERROR, as measured on a device),
 * or an offer token it has no offer for or that the account may not take, and the choice of payment of an app that
 * offers its own billing.
 */
public final class BuyActivity implements GmsActivity {
  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    Intent intent = request.intent();
    List<String> products = intent.getStringArrayListExtra("products");
    String names = String.join("+", products);
    if (!sold(gms, intent)) {
      notSold(request, names);
    } else if (intent.hasExtra("choice")) {
      StoreScreens.show(request, "Choose how to pay", "Buy " + names + " with:", chosen -> {
        switch (chosen) {
          case 0 -> {
            // The product or offer may have gone while the screen was up.
            if (sold(gms, intent)) buy(request);
            else notSold(request, names);
          }
          case 1 -> alternative(request);
          default -> answer(request, BillingService.USER_CANCELED);
        }
      }, "Google Play", "Alternative billing");
    } else {
      buy(request);
    }
  }

  /** The store's error screen, then ERROR. */
  private static void notSold(GmsActivityRequest request, String names) {
    StoreScreens.show(request, "Error", "The item you requested is not available for purchase.", chosen -> {
      request.gms().log("billing", "purchase of " + names + ": not sold (response code " + BillingService.ERROR + ")");
      answer(request, BillingService.ERROR);
    }, "OK");
  }

  /** Whether the store has every product of the purchase, each subscription with the offer its token names. */
  private static boolean sold(Gms gms, Intent intent) {
    List<String> products = intent.getStringArrayListExtra("products");
    Purchases.Purchase replaced = Purchases.of(gms).byToken(intent.getStringExtra("replaced"));
    for (int i = 0; i < products.size(); i++) {
      BillingSpec.Product product = Catalog.of(gms).get(products.get(i), intent.getStringExtra("type"));
      if (product == null) return false;
      if (!product.type().equals("subs")) continue;
      Catalog.Choice choice = choice(gms, intent, product, i);
      if (choice == null) return false;
      // Play does not let an installment plan change to another kind of plan of the same subscription.
      if (replaced != null && replaced.term() != null && replaced.term().kind.equals(Term.INSTALLMENTS)
          && replaced.products().contains(product.id()) && !choice.plan().type().equals(Term.INSTALLMENTS)) {
        return false;
      }
    }
    return true;
  }

  /** The plan and offer of the {@code index}th product, a subscription; null if the account may not have them. */
  private static Catalog.Choice choice(Gms gms, Intent intent, BillingSpec.Product product, int index) {
    List<String> offers = intent.getStringArrayListExtra("offerTokens");
    String token = offers == null || index >= offers.size() ? null : offers.get(index);
    Purchases owned = Purchases.of(gms);
    return Catalog.choose(product, token, offer -> BillingService.eligible(owned, product.id(), offer),
        BillingService.country(gms));
  }

  /**
   * The billing the purchase starts: of a subscription, its first product's plan and offer (a subscription's add-ons
   * renew with it); of one-time products, none.
   */
  private static Term term(Gms gms, Intent intent) {
    String type = intent.getStringExtra("type");
    if (!type.equals("subs")) return null;
    BillingSpec.Product product = Catalog.of(gms).get(intent.getStringArrayListExtra("products").get(0), type);
    Catalog.Choice choice = choice(gms, intent, product, 0);
    BillingSpec.Plan plan = choice.plan();
    Term term = new Term();
    term.plan = plan.id();
    term.kind = plan.type();
    term.period = plan.period();
    term.currency = product.currency();
    term.recurring = Catalog.micros(plan.price());
    term.grace = plan.graceDays();
    int free = 0;
    if (choice.offer() != null) {
      for (BillingSpec.Phase phase : choice.offer().phases()) {
        for (int i = 0; i < phase.cycles(); i++) {
          term.intro.add(new Term.Cycle(phase.period(), Catalog.micros(phase.price())));
        }
        if (phase.price().signum() == 0) free += phase.cycles();
      }
    }
    // A free trial is no payment of the commitment; an introductory price is.
    if (plan.commitment() > 0) term.commitment = plan.commitment() + free;
    term.subsequent = plan.subsequent();
    // South Korea asks the subscriber to consent before each step up from an offer's price.
    term.stepUp = choice.offer() != null && BillingService.country(gms).equals("KR");
    return term;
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
    } else if (BillingService.owned(gms, products, intent.getStringExtra("type"),
        intent.getStringArrayListExtra("offerTokens"), replaced)) {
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
        intent.getStringExtra("accountId"), intent.getStringExtra("profileId"), replaced, term(gms, intent));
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
