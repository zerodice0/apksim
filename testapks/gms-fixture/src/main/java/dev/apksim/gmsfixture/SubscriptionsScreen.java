package dev.apksim.gmsfixture;

import android.content.Intent;
import android.net.Uri;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.InAppMessageParams;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.android.billingclient.api.SubscriptionManagementActionFlowParams;
import com.android.billingclient.api.SubscriptionManagementActionFlowParams.SubscriptionManagementAction;
import com.android.billingclient.api.UnfetchedProduct;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A subscription's base plans, offers and lifecycle: the offers of the basic subscription, a purchase of the first one
 * listed (or of the first one listed earlier, which may no longer be offered), pending prepaid purchases included, what
 * is owned, each purchase's management actions, the flow of each action on the first subscription, the in-app messages
 * and the subscription's page in the Play Store.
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
        SubscriptionManagementAction.FIX_PAYMENT, SubscriptionManagementAction.CONFIRM_PRICE_CHANGE,
        SubscriptionManagementAction.CONFIRM_PRICE_STEP_UP)) {
      activity.button("flow" + action.name(), () -> manage(action));
    }
    activity.button("showMessages", this::showMessages);
    String page = "https://play.google.com/store/account/subscriptions?sku=" + SUB_BASIC + "&package="
        + activity.getPackageName();
    activity.button("openSubscription",
        () -> activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page))));
    activity.button("openFromRedirect",
        () -> activity.startActivity(new Intent(activity, StoreLinkActivity.class).putExtra("link", page)));
    try {
      client = BillingClient.newBuilder(activity)
          .setListener((result, purchases) -> Report.line("billing.updated",
              "code=" + result.getResponseCode() + " purchases=" + BillingScreen.describe(purchases)))
          .enablePendingPurchases(
              PendingPurchasesParams.newBuilder().enableOneTimeProducts().enablePrepaidPlans().build())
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
          if (!details.getProductDetailsList().isEmpty()) {
            then.accept(details.getProductDetailsList().get(0));
            return;
          }
          StringBuilder why = new StringBuilder("skipped no-product-details");
          for (UnfetchedProduct each : details.getUnfetchedProductList()) why.append(' ').append(each.getStatusCode());
          Report.line("billing.flow", why.toString());
        }));
  }

  /** Each offer as plan[/offer][#tags][ commit=N,M]{price period recurrence cycles, ...}. */
  private void queryOffers() {
    withSubscription(product -> {
      List<String> offers = new ArrayList<>();
      for (ProductDetails.SubscriptionOfferDetails each : product.getSubscriptionOfferDetails()) {
        List<String> phases = new ArrayList<>();
        for (ProductDetails.PricingPhase phase : each.getPricingPhases().getPricingPhaseList()) {
          phases.add(phase.getPriceAmountMicros() + " " + phase.getBillingPeriod() + " " + phase.getRecurrenceMode()
              + " " + phase.getBillingCycleCount());
        }
        ProductDetails.InstallmentPlanDetails installments = each.getInstallmentPlanDetails();
        offers.add(each.getBasePlanId() + (each.getOfferId() == null ? "" : "/" + each.getOfferId())
            + (each.getOfferTags().isEmpty() ? "" : "#" + String.join("#", each.getOfferTags()))
            + (installments == null ? "" : " commit=" + installments.getInstallmentPlanCommitmentPaymentsCount()
                + "," + installments.getSubsequentInstallmentPlanCommitmentPaymentsCount())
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

  private void showMessages() {
    client.showInAppMessages(activity, InAppMessageParams.newBuilder().addAllInAppMessageCategoriesToShow().build(),
        result -> Report.line("billing.message",
            "code=" + result.getResponseCode() + " token=" + (result.getPurchaseToken() == null ? "null" : "set")));
  }

  @Override
  void close() {
    if (client != null) client.endConnection();
  }
}
