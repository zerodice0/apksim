package dev.apksim.gmsfixture;

import android.net.Uri;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingProgramAvailabilityDetails;
import com.android.billingclient.api.BillingProgramInformationDialogParams;
import com.android.billingclient.api.BillingProgramReportingDetailsParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.DeveloperBillingOptionParams;
import com.android.billingclient.api.DeveloperProvidedBillingDetails;
import com.android.billingclient.api.EnableBillingProgramParams;
import com.android.billingclient.api.GetBillingChoiceInfoParams;
import com.android.billingclient.api.LaunchExternalLinkParams;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.UserChoiceDetails;
import java.util.List;

/**
 * A client set up for alternative billing and external offers: each availability, dialog and reporting call, the billing
 * programs' forms of them with a launch of an external link, billing choice's information and dialog, and a purchase
 * that offers the app's own billing: to a user choice billing listener (the link's choice=1), or with
 * developerBillingOptionParams of external payments or billing choice (program=4 or 5) to its developer billing
 * listener.
 */
@SuppressWarnings("deprecation")
final class ProgramsScreen extends Screen {
  private static final String PRODUCT = "gms_fixture_fake_product";
  private static final int CONTENT_LINK = BillingClient.BillingProgram.EXTERNAL_CONTENT_LINK;
  private static final int EXTERNAL_OFFER = BillingClient.BillingProgram.EXTERNAL_OFFER;
  private static final int EXTERNAL_PAYMENTS = BillingClient.BillingProgram.EXTERNAL_PAYMENTS;
  private static final int BILLING_CHOICE = BillingClient.BillingProgram.BILLING_CHOICE;

  private BillingClient client;
  /** The developerBillingOptionParams program of a purchase, or 0. */
  private int developerProgram;

  ProgramsScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    Uri uri = activity.getIntent().getData();
    boolean choice = uri != null && uri.isHierarchical() && "1".equals(uri.getQueryParameter("choice"));
    String program = uri != null && uri.isHierarchical() ? uri.getQueryParameter("program") : null;
    developerProgram = program == null ? 0 : Integer.parseInt(program);
    activity.columns = 2;
    activity.button("altAvailable", () -> client.isAlternativeBillingOnlyAvailableAsync(
        result -> line("alternativeAvailable", result, null)));
    activity.button("altDialog", () -> started("alternativeDialog",
        client.showAlternativeBillingOnlyInformationDialog(activity, result -> line("alternativeDialogClosed", result, null))));
    activity.button("altDetails", () -> client.createAlternativeBillingOnlyReportingDetailsAsync((result, details) ->
        line("alternativeDetails", result,
            details == null ? null : Report.secret(activity, "programs.alternativeDetails", details.getExternalTransactionToken()))));
    activity.button("offerAvailable", () -> client.isExternalOfferAvailableAsync(
        result -> line("offerAvailable", result, null)));
    activity.button("offerDialog", () -> started("offerDialog",
        client.showExternalOfferInformationDialog(activity, result -> line("offerDialogClosed", result, null))));
    activity.button("offerDetails", () -> client.createExternalOfferReportingDetailsAsync((result, details) ->
        line("offerDetails", result,
            details == null ? null : Report.secret(activity, "programs.offerDetails", details.getExternalTransactionToken()))));
    activity.button("linkAvailable", () -> available("linkAvailable", CONTENT_LINK));
    activity.button("linkDetails", () -> details("linkDetails", CONTENT_LINK));
    activity.button("programAvailable", () -> available("programAvailable", EXTERNAL_OFFER));
    activity.button("programDetails", () -> details("programDetails", EXTERNAL_OFFER));
    activity.button("launchLink", () -> launchLink("link", CONTENT_LINK, null));
    activity.button("payAvailable", () -> available("payAvailable", EXTERNAL_PAYMENTS));
    activity.button("payDetails", () -> details("payDetails", EXTERNAL_PAYMENTS));
    activity.button("choiceAvailable", () -> available("choiceAvailable", BILLING_CHOICE));
    activity.button("choiceDetails", () -> details("choiceDetails", BILLING_CHOICE));
    activity.button("choiceInfo", this::choiceInfo);
    activity.button("programInfo", this::programInfo);
    activity.button("choiceLink", () -> launchLink("choiceLink", BILLING_CHOICE, "token-from-the-app"));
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
    if (developerProgram != 0) {
      builder.enableBillingProgram(EnableBillingProgramParams.newBuilder()
          .setBillingProgram(developerProgram)
          .setDeveloperProvidedBillingListener(this::choseDeveloper)
          .build());
    }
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
    client.isBillingProgramAvailableAsync(program, (result, availability) -> {
      BillingProgramAvailabilityDetails.BillingChoiceAvailabilityDetails choice =
          availability.getBillingChoiceAvailabilityDetails();
      line(item, result, "program=" + availability.getBillingProgram() + (choice == null ? ""
          : " screen=" + choice.getChoiceScreenType() + " link=" + choice.isExternalLinkAvailable()));
    });
  }

  private void details(String item, int program) {
    BillingProgramReportingDetailsParams.Builder params =
        BillingProgramReportingDetailsParams.newBuilder().setBillingProgram(program);
    if (program == BILLING_CHOICE) {
      params.setDeveloperBillingType(BillingProgramReportingDetailsParams.DeveloperBillingType.IN_APP);
    }
    client.createBillingProgramReportingDetailsAsync(params.build(),
        (result, details) -> line(item, result,
            details == null ? null : Report.secret(activity, "programs." + item, details.getExternalTransactionToken())));
  }

  private void launchLink(String item, int program, String token) {
    LaunchExternalLinkParams.Builder params = LaunchExternalLinkParams.newBuilder()
        .setBillingProgram(program)
        .setLinkType(LaunchExternalLinkParams.LinkType.LINK_TO_DIGITAL_CONTENT_OFFER)
        .setLaunchMode(LaunchExternalLinkParams.LaunchMode.LAUNCH_IN_EXTERNAL_BROWSER_OR_APP)
        .setLinkUri(Uri.parse("https://example.com/offer"));
    if (token != null) params.setExternalTransactionToken(token);
    client.launchExternalLink(activity, params.build(), result -> line(item, result, null));
  }

  private void choiceInfo() {
    client.getBillingChoiceInfoAsync(GetBillingChoiceInfoParams.newBuilder()
        .setBillingProgram(BILLING_CHOICE)
        .setPlayBillingChoiceImageLayout(GetBillingChoiceInfoParams.ImageLayout.RECTANGULAR_FOUR_BY_ONE)
        .build(), (result, info) -> line("choiceInfo", result,
            info == null ? null : info.getPlayBillingChoiceImageUrl()));
  }

  private void programInfo() {
    client.showBillingProgramInformationDialog(activity, BillingProgramInformationDialogParams.newBuilder()
        .setBillingProgram(BILLING_CHOICE)
        .setExternalTransactionToken("token-from-the-app")
        .build(), result -> line("programInfo", result, null));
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
          BillingFlowParams.Builder flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(List.of(
              BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product).build()));
          if (developerProgram != 0) {
            DeveloperBillingOptionParams.Builder option = DeveloperBillingOptionParams.newBuilder()
                .setBillingProgram(developerProgram)
                .setLinkUri(Uri.parse("https://example.com/pay"))
                .setLaunchMode(DeveloperBillingOptionParams.LaunchMode.LAUNCH_IN_EXTERNAL_BROWSER_OR_APP);
            if (developerProgram == BILLING_CHOICE) option.setExternalTransactionToken("token-from-the-app");
            flow.enableDeveloperBillingOption(option.build());
          }
          started("flow", client.launchBillingFlow(activity, flow.build()));
        }));
  }

  private void choseDeveloper(DeveloperProvidedBillingDetails details) {
    StringBuilder products = new StringBuilder();
    for (DeveloperProvidedBillingDetails.Product product : details.getProducts()) {
      products.append(product.getId()).append(':').append(product.getType());
    }
    Report.line("programs.developer",
        Report.secret(activity, "programs.developer", details.getExternalTransactionToken()) + " " + products + " " + details.getLinkUri());
  }

  private void chose(UserChoiceDetails details) {
    StringBuilder products = new StringBuilder();
    for (UserChoiceDetails.Product product : details.getProducts()) {
      products.append(product.getId()).append(':').append(product.getType());
    }
    Report.line("programs.choice",
        Report.secret(activity, "programs.choice", details.getExternalTransactionToken()) + " " + products);
  }

  @Override
  void close() {
    if (client != null) client.endConnection();
  }
}
