package dev.apksim.gmsfixture;

import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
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
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Connects, then asks for a one-time product (a fake ID) and the purchases; the flow, acknowledging or consuming what
 * it bought, two subscriptions and a change between them, the billing config, the features the library reports, the
 * alternative billing query and in-app messages start from buttons. With a public key (billingKey, the base64 X.509 form Play
 * Console shows; the link's query or a string extra), purchase signatures are checked against it.
 */
final class BillingScreen extends Screen {
  private static final String PRODUCT = "gms_fixture_fake_product";
  private static final String SUB_BASIC = "gms_fixture_fake_sub_basic";
  private static final String SUB_PRO = "gms_fixture_fake_sub_pro";
  private static final String EXTRA = "gms_fixture_fake_extra";

  private BillingClient client;
  private ProductDetails product;
  private String publicKey;
  private boolean leftForStore;

  BillingScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    Intent intent = activity.getIntent();
    publicKey = intent.getStringExtra("billingKey");
    Uri uri = intent.getData();
    if (publicKey == null && uri != null && uri.isHierarchical()) publicKey = uri.getQueryParameter("billingKey");
    activity.columns = 2;
    activity.button("startConnection", this::connect);
    activity.button("queryProductDetails", this::queryProducts);
    activity.button("launchBillingFlow", this::launchFlow);
    activity.button("queryPurchases", this::queryPurchases);
    activity.button("acknowledgePurchase", this::acknowledge);
    activity.button("consumeAsync", this::consume);
    activity.button("subscribeBasic", () -> subscribe(SUB_BASIC, null));
    activity.button("upgradeToPro", this::upgrade);
    activity.button("querySubscriptions", this::querySubscriptions);
    activity.button("querySuspended", this::querySuspended);
    activity.button("verifySignature", this::verifySignature);
    activity.button("getBillingConfig", this::billingConfig);
    activity.button("listFeatures", this::listFeatures);
    activity.button("alternativeAndMessages", this::alternativeAndMessages);
    activity.button("buyTwo", () -> buyTogether(BillingClient.ProductType.INAPP, null, PRODUCT, EXTRA));
    activity.button("subscribeAddOn", () -> buyTogether(BillingClient.ProductType.SUBS, null, SUB_BASIC, SUB_PRO));
    activity.button("dropAddOn", this::dropAddOn);
    activity.button("buyMixed", this::buyMixed);
    activity.button("subscriptionCenter", () -> openStore("https://play.google.com/store/account/subscriptions", null));
    activity.button("manageSubscription", () -> openStore("https://play.google.com/store/account/subscriptions?sku="
        + SUB_BASIC + "&package=" + activity.getPackageName(), "com.android.vending"));
    try {
      client = BillingClient.newBuilder(activity)
          .setListener((result, purchases) -> {
            // (Before billing.updated, so a check that waits for that line finds this one logged.)
            if (publicKey != null && purchases != null) Report.line("billing.signature.updated", verify(purchases));
            Report.line("billing.updated", describe(result) + " purchases=" + describe(purchases));
          })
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

  /**
   * One flow of several products, one-time ones or a subscription with an add-on, in place of the purchase with
   * {@code replacedToken} if any.
   */
  private void buyTogether(String type, String replacedToken, String... ids) {
    List<QueryProductDetailsParams.Product> wanted = new ArrayList<>();
    for (String id : ids) {
      wanted.add(QueryProductDetailsParams.Product.newBuilder().setProductId(id).setProductType(type).build());
    }
    client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(wanted).build(),
        (result, details) -> activity.runOnUiThread(() -> flow(details.getProductDetailsList(), replacedToken)));
  }

  private void flow(List<ProductDetails> products, String replacedToken) {
    if (products.isEmpty()) {
      Report.line("billing.flow", "skipped no-product-details");
      return;
    }
    List<BillingFlowParams.ProductDetailsParams> items = new ArrayList<>();
    for (ProductDetails each : products) {
      BillingFlowParams.ProductDetailsParams.Builder item =
          BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(each);
      if (each.getSubscriptionOfferDetails() != null) {
        item.setOfferToken(each.getSubscriptionOfferDetails().get(0).getOfferToken());
      }
      items.add(item.build());
    }
    try {
      BillingFlowParams.Builder flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(items);
      if (replacedToken != null) {
        flow.setSubscriptionUpdateParams(
            BillingFlowParams.SubscriptionUpdateParams.newBuilder().setOldPurchaseToken(replacedToken).build());
      }
      Report.line("billing.flow", describe(client.launchBillingFlow(activity, flow.build())));
    } catch (RuntimeException e) {
      Report.failure("billing.flow", e);
    }
  }

  /** A subscription change that keeps only the basic subscription. */
  private void dropAddOn() {
    client.queryPurchasesAsync(
        QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
        (result, purchases) -> activity.runOnUiThread(() -> buyTogether(BillingClient.ProductType.SUBS,
            purchases.isEmpty() ? "no-such-token" : purchases.get(0).getPurchaseToken(), SUB_BASIC)));
  }

  /** A one-time product and a subscription in one flow, which the store does not sell together. */
  private void buyMixed() {
    client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder()
        .setProductList(List.of(QueryProductDetailsParams.Product.newBuilder()
            .setProductId(SUB_BASIC).setProductType(BillingClient.ProductType.SUBS).build()))
        .build(), (result, details) -> activity.runOnUiThread(() -> {
          List<ProductDetails> both = new ArrayList<>(details.getProductDetailsList());
          if (product != null) both.add(0, product);
          flow(both, null);
        }));
  }

  /** The Play Store's subscription center, as an app links to it. */
  private void openStore(String url, String store) {
    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(store);
    Report.line("billing.store", "resolves=" + (intent.resolveActivity(activity.getPackageManager()) != null));
    leftForStore = true;
    activity.startActivity(intent);
  }

  @Override
  void resumed() {
    if (!leftForStore) return;
    leftForStore = false;
    client.queryPurchasesAsync(
        QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
        (result, purchases) ->
            Report.line("billing.resumed", describe(result) + " purchases=" + describe(purchases)));
  }

  private void querySuspended() {
    client.queryPurchasesAsync(
        QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS)
            .includeSuspendedSubscriptions(true).build(),
        (result, purchases) ->
            Report.line("billing.suspended", describe(result) + " purchases=" + describe(purchases)));
  }

  private void verifySignature() {
    try {
      client.queryPurchasesAsync(
          QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build(),
          (result, purchases) -> Report.line("billing.signature", verify(purchases)));
    } catch (RuntimeException e) {
      Report.failure("billing.signature", e);
    }
  }

  /** Each purchase's signature as an app's Security.verifyPurchase checks it: valid, invalid or unsigned. */
  private String verify(List<Purchase> purchases) {
    if (publicKey == null) return "no-key";
    if (purchases.isEmpty()) return "no-purchases";
    try {
      PublicKey key = KeyFactory.getInstance("RSA")
          .generatePublic(new X509EncodedKeySpec(Base64.decode(publicKey, Base64.DEFAULT)));
      StringBuilder s = new StringBuilder();
      for (Purchase each : purchases) {
        if (s.length() > 0) s.append(',');
        s.append(String.join("+", each.getProducts())).append(':');
        if (each.getSignature().isEmpty()) {
          s.append("unsigned");
          continue;
        }
        Signature signature = Signature.getInstance("SHA1withRSA");
        signature.initVerify(key);
        signature.update(each.getOriginalJson().getBytes(StandardCharsets.UTF_8));
        s.append(signature.verify(Base64.decode(each.getSignature(), Base64.DEFAULT)) ? "valid" : "invalid");
      }
      return s.toString();
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      return "failed " + e;
    }
  }

  private void billingConfig() {
    try {
      client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build(),
          (result, config) -> Report.line("billing.config",
              describe(result) + " country=" + (config == null ? "null" : config.getCountryCode())));
    } catch (RuntimeException e) {
      Report.failure("billing.config", e);
    }
  }

  /** Every BillingClient.FeatureType with isFeatureSupported's response code. */
  private void listFeatures() {
    try {
      StringBuilder features = new StringBuilder();
      for (String feature : List.of(BillingClient.FeatureType.SUBSCRIPTIONS,
          BillingClient.FeatureType.SUBSCRIPTIONS_UPDATE, BillingClient.FeatureType.PRICE_CHANGE_CONFIRMATION,
          BillingClient.FeatureType.CROSS_SELL, BillingClient.FeatureType.IN_APP_MESSAGING,
          BillingClient.FeatureType.PRODUCT_DETAILS, BillingClient.FeatureType.BILLING_CONFIG,
          BillingClient.FeatureType.ALTERNATIVE_BILLING_ONLY, BillingClient.FeatureType.EXTERNAL_OFFER,
          BillingClient.FeatureType.INCLUDE_SUSPENDED_SUBSCRIPTIONS,
          // Not published: the library names them MULTI_ITEM, PER_TRANSACTION_OFFER,
          // PBL_FOR_PAYMENTS_GATEWAY_BUYFLOW, QUERY_PRODUCT_DETAILS_WITH_SERIALIZED_DOCID,
          // QUERY_PRODUCT_DETAILS_WITH_DEVELOPER_SPECIFIED_ACCOUNT, MULTI_ITEM_WITH_SEASON_PASS, AUTO_PAY,
          // GIFT_CODES_PURCHASE and SUBSCRIPTION_MULTI_QUANTITY. "qqq" is none of the library's.
          "ccc", "ddd", "eee", "hhh", "iii", "lll", "mmm", "ooo", "ppp", "qqq")) {
        features.append(feature).append('=').append(client.isFeatureSupported(feature).getResponseCode()).append(' ');
      }
      Report.line("billing.features", features.toString().trim());
    } catch (RuntimeException e) {
      Report.failure("billing.features", e);
    }
  }

  private void alternativeAndMessages() {
    try {
      client.isAlternativeBillingOnlyAvailableAsync(result -> Report.line("billing.alternative", describe(result)));
      client.showInAppMessages(activity,
          InAppMessageParams.newBuilder().addAllInAppMessageCategoriesToShow().build(),
          result -> Report.line("billing.message",
              "code=" + result.getResponseCode() + " token="
                  + Report.secret(activity, "billing.message.token", result.getPurchaseToken())));
    } catch (RuntimeException e) {
      Report.failure("billing.message", e);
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

  static String describe(List<Purchase> purchases) {
    if (purchases == null) return "null";
    StringBuilder s = new StringBuilder("[");
    for (Purchase each : purchases) {
      if (s.length() > 1) s.append(',');
      s.append(String.join("+", each.getProducts())).append(":state=").append(each.getPurchaseState());
      Purchase.PendingPurchaseUpdate update = each.getPendingPurchaseUpdate();
      if (update != null) s.append(" update=").append(String.join("+", update.getProducts()));
      if (each.isSuspended()) s.append(" suspended");
      // Only a subscription renews: a cancelled one no longer does.
      if (each.getOriginalJson().contains("\"autoRenewing\":false")) s.append(" cancelled");
    }
    return s.append(']').toString();
  }

  @Override
  void close() {
    if (client != null) client.endConnection();
  }
}
