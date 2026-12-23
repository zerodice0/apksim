package dev.apksim.gmsfixture;

import android.net.Uri;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingProgramReportingDetailsParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.LaunchExternalLinkParams;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.UserChoiceDetails;
import java.util.List;

/**
 * A client set up for alternative billing and external offers: each availability, dialog and reporting call, the billing
 * programs' forms of them with a launch of an external link, and a purchase whose user choice billing listener reports
 * the alternative choice (the link's choice=1).
 */
@SuppressWarnings("deprecation")
final class ProgramsScreen extends Screen {
  private static final String PRODUCT = "gms_fixture_fake_product";
  private static final int CONTENT_LINK = BillingClient.BillingProgram.EXTERNAL_CONTENT_LINK;
  private static final int EXTERNAL_OFFER = BillingClient.BillingProgram.EXTERNAL_OFFER;

  private BillingClient client;

  ProgramsScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    Uri uri = activity.getIntent().getData();
    boolean choice = uri != null && uri.isHierarchical() && "1".equals(uri.getQueryParameter("choice"));
    activity.columns = 2;
    activity.button("altAvailable", () -> client.isAlternativeBillingOnlyAvailableAsync(
        result -> line("alternativeAvailable", result, null)));
    activity.button("altDialog", () -> started("alternativeDialog",
        client.showAlternativeBillingOnlyInformationDialog(activity, result -> line("alternativeDialogClosed", result, null))));
    activity.button("altDetails", () -> client.createAlternativeBillingOnlyReportingDetailsAsync((result, details) ->
        line("alternativeDetails", result, details == null ? null : details.getExternalTransactionToken())));
    activity.button("offerAvailable", () -> client.isExternalOfferAvailableAsync(
        result -> line("offerAvailable", result, null)));
    activity.button("offerDialog", () -> started("offerDialog",
        client.showExternalOfferInformationDialog(activity, result -> line("offerDialogClosed", result, null))));
    activity.button("offerDetails", () -> client.createExternalOfferReportingDetailsAsync((result, details) ->
        line("offerDetails", result, details == null ? null : details.getExternalTransactionToken())));
    activity.button("linkAvailable", () -> available("linkAvailable", CONTENT_LINK));
    activity.button("linkDetails", () -> details("linkDetails", CONTENT_LINK));
    activity.button("programAvailable", () -> available("programAvailable", EXTERNAL_OFFER));
    activity.button("programDetails", () -> details("programDetails", EXTERNAL_OFFER));
    activity.button("launchLink", this::launchLink);
    activity.button("buyWithChoice", this::buy);
    BillingClient.Builder builder = BillingClient.newBuilder(activity)
        .setListener((result, purchases) -> line("updated", result,
            purchases == null ? null : "purchases=" + purchases.size()))
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAlternativeBillingOnly()
        .enableExternalOffer()
        .enableBillingProgram(CONTENT_LINK)
        .enableBillingProgram(EXTERNAL_OFFER);
    if (choice) builder.enableUserChoiceBilling(this::chose);
    client = builder.build();
    client.startConnection(new BillingClientStateListener() {
      @Override
      public void onBillingSetupFinished(BillingResult result) {
        line("connect", result, null);
      }

      @Override
      public void onBillingServiceDisconnected() {
        Report.line("programs.disconnected", "");
      }
    });
  }

  private static void line(String item, BillingResult result, String more) {
    Report.line("programs." + item, "code=" + result.getResponseCode() + (more == null ? "" : " " + more));
  }

  private static void started(String item, BillingResult result) {
    line(item, result, null);
  }

  private void available(String item, int program) {
    client.isBillingProgramAvailableAsync(program,
        (result, availability) -> line(item, result, "program=" + availability.getBillingProgram()));
  }

  private void details(String item, int program) {
    client.createBillingProgramReportingDetailsAsync(
        BillingProgramReportingDetailsParams.newBuilder().setBillingProgram(program).build(),
        (result, details) -> line(item, result, details == null ? null : details.getExternalTransactionToken()));
  }

  private void launchLink() {
    client.launchExternalLink(activity, LaunchExternalLinkParams.newBuilder()
        .setBillingProgram(CONTENT_LINK)
        .setLinkType(LaunchExternalLinkParams.LinkType.LINK_TO_DIGITAL_CONTENT_OFFER)
        .setLaunchMode(LaunchExternalLinkParams.LaunchMode.LAUNCH_IN_EXTERNAL_BROWSER_OR_APP)
        .setLinkUri(Uri.parse("https://example.com/offer"))
        .build(), result -> line("link", result, null));
  }

  private void buy() {
    client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder()
        .setProductList(List.of(QueryProductDetailsParams.Product.newBuilder()
            .setProductId(PRODUCT)
            .setProductType(BillingClient.ProductType.INAPP)
            .build()))
        .build(), (result, found) -> activity.runOnUiThread(() -> {
          if (found.getProductDetailsList().isEmpty()) {
            Report.line("programs.flow", "skipped no-product-details");
            return;
          }
          ProductDetails product = found.getProductDetailsList().get(0);
          started("flow", client.launchBillingFlow(activity, BillingFlowParams.newBuilder()
              .setProductDetailsParamsList(List.of(
                  BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product).build()))
              .build()));
        }));
  }

  private void chose(UserChoiceDetails details) {
    StringBuilder products = new StringBuilder();
    for (UserChoiceDetails.Product product : details.getProducts()) {
      products.append(product.getId()).append(':').append(product.getType());
    }
    Report.line("programs.choice", details.getExternalTransactionToken() + " " + products);
  }

  @Override
  void close() {
    if (client != null) client.endConnection();
  }
}
