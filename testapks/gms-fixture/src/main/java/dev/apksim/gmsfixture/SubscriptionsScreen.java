package dev.apksim.gmsfixture;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.android.billingclient.api.SubscriptionManagementActionFlowParams;
import com.android.billingclient.api.SubscriptionManagementActionFlowParams.SubscriptionManagementAction;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A subscription's base plans, offers and lifecycle: the offers of the basic subscription, a purchase of the first one
 * listed (or of the first one listed earlier, which may no longer be offered), what is owned, each purchase's management
 * actions and the flow of each action on the first subscription.
 */
final class SubscriptionsScreen extends Screen {
  private static final String SUB_BASIC = "gms_fixture_fake_sub_basic";

  private BillingClient client;
  private String remembered;

  SubscriptionsScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.columns = 2;
    activity.button("queryOffers", this::queryOffers);
    activity.button("subscribeFirstOffer", () -> subscribe(null));
    activity.button("subscribeRemembered", () -> subscribe(remembered));
    activity.button("querySubscriptions", () -> query(false, "billing.subscriptions"));
    activity.button("querySuspended", () -> query(true, "billing.suspended"));
    activity.button("listActions", this::listActions);
    for (SubscriptionManagementAction action : List.of(SubscriptionManagementAction.CANCEL,
        SubscriptionManagementAction.RESTORE, SubscriptionManagementAction.PAUSE, SubscriptionManagementAction.RESUME,
        SubscriptionManagementAction.FIX_PAYMENT)) {
      activity.button("flow" + action.name(), () -> manage(action));
    }
    try {
      client = BillingClient.newBuilder(activity)
          .setListener((result, purchases) -> Report.line("billing.updated",
              "code=" + result.getResponseCode() + " purchases=" + BillingScreen.describe(purchases)))
          .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
          .build();
      client.startConnection(new BillingClientStateListener() {
        @Override
        public void onBillingSetupFinished(BillingResult result) {
          Report.line("billing.connect", "code=" + result.getResponseCode());
        }

        @Override
        public void onBillingServiceDisconnected() {}
      });
    } catch (RuntimeException e) {
      Report.failure("billing.connect", e);
    }
  }

  private void withSubscription(Consumer<ProductDetails> then) {
    client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder()
        .setProductList(List.of(QueryProductDetailsParams.Product.newBuilder()
            .setProductId(SUB_BASIC).setProductType(BillingClient.ProductType.SUBS).build()))
        .build(), (result, details) -> activity.runOnUiThread(() -> {
          if (details.getProductDetailsList().isEmpty()) Report.line("billing.flow", "skipped no-product-details");
          else then.accept(details.getProductDetailsList().get(0));
        }));
  }

  /** Each offer as plan[/offer][#tags]{price period recurrence cycles, ...}. */
  private void queryOffers() {
    withSubscription(product -> {
      List<String> offers = new ArrayList<>();
      for (ProductDetails.SubscriptionOfferDetails each : product.getSubscriptionOfferDetails()) {
        List<String> phases = new ArrayList<>();
        for (ProductDetails.PricingPhase phase : each.getPricingPhases().getPricingPhaseList()) {
          phases.add(phase.getPriceAmountMicros() + " " + phase.getBillingPeriod() + " " + phase.getRecurrenceMode()
              + " " + phase.getBillingCycleCount());
        }
        offers.add(each.getBasePlanId() + (each.getOfferId() == null ? "" : "/" + each.getOfferId())
            + (each.getOfferTags().isEmpty() ? "" : "#" + String.join("#", each.getOfferTags()))
            + "{" + String.join(", ", phases) + "}");
      }
      remembered = product.getSubscriptionOfferDetails().get(0).getOfferToken();
      Report.line("billing.offers", String.join("; ", offers));
    });
  }

  private void subscribe(String token) {
    withSubscription(product -> {
      String offer = token != null ? token : product.getSubscriptionOfferDetails().get(0).getOfferToken();
      BillingResult result = client.launchBillingFlow(activity, BillingFlowParams.newBuilder()
          .setProductDetailsParamsList(List.of(BillingFlowParams.ProductDetailsParams.newBuilder()
              .setProductDetails(product).setOfferToken(offer).build()))
          .build());
      Report.line("billing.flow", "code=" + result.getResponseCode());
    });
  }

  private void query(boolean suspended, String item) {
    withPurchases(suspended, purchases -> Report.line(item, BillingScreen.describe(purchases)));
  }

  private void withPurchases(boolean suspended, Consumer<List<Purchase>> then) {
    client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS)
        .includeSuspendedSubscriptions(suspended).build(),
        (result, purchases) -> activity.runOnUiThread(() -> then.accept(purchases)));
  }

  private void listActions() {
    withPurchases(true, purchases -> {
      List<String> all = new ArrayList<>();
      for (Purchase each : purchases) {
        List<String> names = new ArrayList<>();
        for (SubscriptionManagementAction action : each.getAvailableSubscriptionManagementActions()) {
          names.add(action.name());
        }
        names.sort(null);
        all.add(String.join("+", each.getProducts()) + ":" + String.join(",", names));
      }
      Report.line("billing.actions", String.join(" ", all));
    });
  }

  private String lastToken;

  /** The action's flow on the first subscription, or on the last one seen (which may have expired meanwhile). */
  private void manage(SubscriptionManagementAction action) {
    withPurchases(true, purchases -> {
      if (!purchases.isEmpty()) lastToken = purchases.get(0).getPurchaseToken();
      if (lastToken == null) {
        Report.line("billing.manage", action + " skipped no-purchase");
        return;
      }
      try {
        client.launchSubscriptionManagementActionFlow(activity, SubscriptionManagementActionFlowParams.newBuilder()
            .setSubscriptionManagementAction(action).setProductId(SUB_BASIC).setPurchaseToken(lastToken).build(),
            response -> Report.line("billing.manage",
                action + " code=" + response.getBillingResult().getResponseCode()));
      } catch (RuntimeException e) {
        Report.failure("billing.manage", e);
      }
    });
  }

  @Override
  void close() {
    if (client != null) client.endConnection();
  }
}
