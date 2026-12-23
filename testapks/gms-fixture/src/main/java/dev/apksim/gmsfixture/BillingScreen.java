package dev.apksim.gmsfixture;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.GetBillingConfigParams;
import com.android.billingclient.api.InAppMessageParams;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.android.billingclient.api.UnfetchedProduct;
import java.util.List;
import java.util.function.Consumer;

/**
 * Connects, then asks for a one-time product (a fake ID) and the purchases; the flow, acknowledging or consuming what
 * it bought, two subscriptions and a change between them, and calls a test store may not support start from buttons.
 */
final class BillingScreen extends Screen {
  private static final String PRODUCT = "gms_fixture_fake_product";
  private static final String SUB_BASIC = "gms_fixture_fake_sub_basic";
  private static final String SUB_PRO = "gms_fixture_fake_sub_pro";

  private BillingClient client;
  private ProductDetails product;

  BillingScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("startConnection", this::connect);
    activity.button("queryProductDetails", this::queryProducts);
    activity.button("launchBillingFlow", this::launchFlow);
    activity.button("queryPurchases", this::queryPurchases);
    activity.button("acknowledgePurchase", this::acknowledge);
    activity.button("consumeAsync", this::consume);
    activity.button("subscribeBasic", () -> subscribe(SUB_BASIC, null));
    activity.button("upgradeToPro", this::upgrade);
    activity.button("querySubscriptions", this::querySubscriptions);
    activity.button("unsupportedCalls", this::unsupportedCalls);
    try {
      client = BillingClient.newBuilder(activity)
          .setListener((result, purchases) ->
              Report.line("billing.updated", describe(result) + " purchases=" + describe(purchases)))
          .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
          .build();
      connect();
    } catch (RuntimeException e) {
      Report.failure("billing.connect", e);
    }
  }

  private void connect() {
    try {
      client.startConnection(new BillingClientStateListener() {
        @Override
        public void onBillingSetupFinished(BillingResult result) {
          Report.line("billing.connect", describe(result));
          if (result.getResponseCode() == BillingClient.BillingResponseCode.OK) {
            queryProducts();
            queryPurchases();
          }
        }

        @Override
        public void onBillingServiceDisconnected() {
          Report.line("billing.disconnected", "");
        }
      });
    } catch (RuntimeException e) {
      Report.failure("billing.connect", e);
    }
  }

  private void queryProducts() {
    try {
      QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
          .setProductList(List.of(QueryProductDetailsParams.Product.newBuilder()
              .setProductId(PRODUCT)
              .setProductType(BillingClient.ProductType.INAPP)
              .build()))
          .build();
      client.queryProductDetailsAsync(params, (result, details) -> {
        StringBuilder s = new StringBuilder(describe(result)).append(" found=");
        String separator = "";
        for (ProductDetails each : details.getProductDetailsList()) {
          s.append(separator).append(each.getProductId());
          separator = ",";
          product = each;
        }
        s.append(" unfetched=");
        separator = "";
        for (UnfetchedProduct each : details.getUnfetchedProductList()) {
          s.append(separator).append(each.getProductId()).append(':').append(each.getStatusCode());
          separator = ",";
        }
        Report.line("billing.products", s.toString());
      });
    } catch (RuntimeException e) {
      Report.failure("billing.products", e);
    }
  }

  private void launchFlow() {
    if (product == null) {
      // The library takes only the ProductDetails a query answered with.
      Report.line("billing.flow", "skipped no-product-details");
      return;
    }
    try {
      BillingFlowParams.ProductDetailsParams.Builder item =
          BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product);
      List<ProductDetails.OneTimePurchaseOfferDetails> offers = product.getOneTimePurchaseOfferDetailsList();
      if (offers != null && !offers.isEmpty() && offers.get(0).getOfferToken() != null) {
        item.setOfferToken(offers.get(0).getOfferToken());
      }
      BillingResult result = client.launchBillingFlow(activity,
          BillingFlowParams.newBuilder().setProductDetailsParamsList(List.of(item.build())).build());
      Report.line("billing.flow", describe(result));
    } catch (RuntimeException e) {
      Report.failure("billing.flow", e);
    }
  }

  private void queryPurchases() {
    try {
      client.queryPurchasesAsync(
          QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build(),
          (result, purchases) ->
              Report.line("billing.purchases", describe(result) + " purchases=" + describe(purchases)));
    } catch (RuntimeException e) {
      Report.failure("billing.purchases", e);
    }
  }

  private void acknowledge() {
    withFirstPurchase("billing.acknowledge", token -> client.acknowledgePurchase(
        AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build(),
        result -> Report.line("billing.acknowledge", describe(result))));
  }

  private void consume() {
    withFirstPurchase("billing.consume", token -> client.consumeAsync(
        ConsumeParams.newBuilder().setPurchaseToken(token).build(),
        (result, consumed) -> Report.line("billing.consume", describe(result))));
  }

  private void subscribe(String id, String replacedToken) {
    try {
      QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
          .setProductList(List.of(QueryProductDetailsParams.Product.newBuilder()
              .setProductId(id)
              .setProductType(BillingClient.ProductType.SUBS)
              .build()))
          .build();
      client.queryProductDetailsAsync(params, (result, details) -> activity.runOnUiThread(() -> {
        if (details.getProductDetailsList().isEmpty()) {
          Report.line("billing.flow", "skipped no-product-details");
          return;
        }
        ProductDetails subscription = details.getProductDetailsList().get(0);
        BillingFlowParams.Builder flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(List.of(
            BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(subscription)
                .setOfferToken(subscription.getSubscriptionOfferDetails().get(0).getOfferToken())
                .build()));
        if (replacedToken != null) {
          flow.setSubscriptionUpdateParams(
              BillingFlowParams.SubscriptionUpdateParams.newBuilder().setOldPurchaseToken(replacedToken).build());
        }
        Report.line("billing.flow", describe(client.launchBillingFlow(activity, flow.build())));
      }));
    } catch (RuntimeException e) {
      Report.failure("billing.flow", e);
    }
  }

  private void upgrade() {
    client.queryPurchasesAsync(
        QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
        (result, purchases) -> activity.runOnUiThread(() -> subscribe(SUB_PRO,
            purchases.isEmpty() ? "no-such-token" : purchases.get(0).getPurchaseToken())));
  }

  private void querySubscriptions() {
    client.queryPurchasesAsync(
        QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
        (result, purchases) ->
            Report.line("billing.subscriptions", describe(result) + " purchases=" + describe(purchases)));
  }

  private void unsupportedCalls() {
    try {
      StringBuilder features = new StringBuilder();
      for (String feature : List.of(BillingClient.FeatureType.SUBSCRIPTIONS, BillingClient.FeatureType.BILLING_CONFIG,
          BillingClient.FeatureType.IN_APP_MESSAGING, BillingClient.FeatureType.ALTERNATIVE_BILLING_ONLY,
          BillingClient.FeatureType.EXTERNAL_OFFER)) {
        features.append(feature).append('=').append(client.isFeatureSupported(feature).getResponseCode()).append(' ');
      }
      Report.line("billing.features", features.toString().trim());
      client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build(),
          (result, config) -> Report.line("billing.config", describe(result)));
      client.isAlternativeBillingOnlyAvailableAsync(result -> Report.line("billing.alternative", describe(result)));
      client.showInAppMessages(activity,
          InAppMessageParams.newBuilder().addAllInAppMessageCategoriesToShow().build(),
          result -> Report.line("billing.message", "code=" + result.getResponseCode()));
    } catch (RuntimeException e) {
      Report.failure("billing.features", e);
    }
  }

  /** The first purchase's token, or one no purchase has when nothing is owned. */
  private void withFirstPurchase(String item, Consumer<String> then) {
    try {
      client.queryPurchasesAsync(
          QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build(),
          (result, purchases) -> then.accept(
              purchases.isEmpty() ? "no-such-token" : purchases.get(0).getPurchaseToken()));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private static String describe(BillingResult result) {
    return "code=" + result.getResponseCode() + " message=\"" + result.getDebugMessage() + "\"";
  }

  private static String describe(List<Purchase> purchases) {
    if (purchases == null) return "null";
    StringBuilder s = new StringBuilder("[");
    for (Purchase each : purchases) {
      if (s.length() > 1) s.append(',');
      s.append(String.join("+", each.getProducts())).append(":state=").append(each.getPurchaseState());
      Purchase.PendingPurchaseUpdate update = each.getPendingPurchaseUpdate();
      if (update != null) s.append(" update=").append(String.join("+", update.getProducts()));
    }
    return s.append(']').toString();
  }

  @Override
  void close() {
    if (client != null) client.endConnection();
  }
}
