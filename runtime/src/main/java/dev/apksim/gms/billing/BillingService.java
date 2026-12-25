package dev.apksim.gms.billing;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.BillingSpec;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.Wire;
import dev.apksim.gms.fcm.Proto;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;

/**
 * The Play Store's InAppBillingService as Play Billing Library 9.2.1's proxy calls it, and older libraries' and the
 * old AIDL's calls (docs/internals/play-services.md has the transaction table). Every argument is an int, a String, a
 * Bundle or a callback binder; answers are Bundles with RESPONSE_CODE. Nothing here is a real purchase: no money moves,
 * and a signature is empty or made with the developer's own --billing-key, never Play's.
 */
public final class BillingService implements GmsService {
  static final int OK = 0;
  static final int USER_CANCELED = 1;
  static final int BILLING_UNAVAILABLE = 3;
  static final int ITEM_UNAVAILABLE = 4;
  static final int DEVELOPER_ERROR = 5;
  static final int ERROR = 6;
  static final int ITEM_ALREADY_OWNED = 7;
  static final int FEATURE_NOT_SUPPORTED = -2;

  /** The action of the PendingIntent a purchase is started with (GmsTable's billing screen). */
  static final String BUY = "dev.apksim.gms.billing.BUY";

  /**
   * The API version of the devices' Play Store, which isBillingSupported and the initialize call answer with. The library
   * turns features on by it: 26 is what QueryPurchasesParams' suspended subscriptions need, 27 the billing programs'
   * calls, 28 the features it names "ooo" and "ppp", and 29 showBillingProgramInformationDialog. isFeatureSupported
   * answers from this number alone, whether or not the app is in a program.
   */
  private static final int API_VERSION = 29;

  private static final String CHOICE_IMAGE = "https://apksim.invalid/play-billing-choice.png";

  private static final String PLAY_BROADCAST = "com.google.android.finsky.permission.PLAY_BILLING_LIBRARY_BROADCAST";

  /** InAppMessageParams' TRANSACTIONAL category: the only one, for payment problems. */
  private static final int TRANSACTIONAL = 2;

  private final AtomicInteger requests = new AtomicInteger();

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder("com.android.vending.billing.IInAppBillingService") {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) throws RemoteException {
        return transaction(gms, code, data, reply, oneway);
      }
    };
  }

  private boolean transaction(Gms gms, int code, Parcel data, Parcel reply, boolean oneway) {
    switch (code) {
      // isBillingSupported(version, package, type) and its form with extras: an int.
      case 1, 10 -> {
        int version = data.readInt();
        reply.writeNoException();
        reply.writeInt(supported(version));
      }
      // getSkuDetails(version, package, type, {ITEM_ID_LIST}), and getSkuDetailsExtraParams(…, extras)
      case 2, 901 -> {
        data.readInt();
        data.readString();
        String type = data.readString();
        answer(reply, products(gms, type, bundle(data)));
      }
      // getBuyIntent(version, package, sku, type, developerPayload)
      case 3 -> {
        data.readInt();
        data.readString();
        String productId = data.readString();
        answer(reply, buy(gms, productId, data.readString(), null));
      }
      // getPurchases(version, package, type, continuationToken)
      case 4 -> {
        data.readInt();
        data.readString();
        answer(reply, purchases(gms, data.readString(), false));
      }
      // consumePurchase(version, package, purchaseToken): an int.
      case 5 -> {
        data.readInt();
        data.readString();
        int result = consume(gms, data.readString());
        reply.writeNoException();
        reply.writeInt(result);
      }
      // getBuyIntentToReplaceSkus(version, package, oldSkus, newSku, type, developerPayload)
      case 7 -> {
        data.readInt();
        data.readString();
        ArrayList<String> replaced = data.createStringArrayList();
        String productId = data.readString();
        Bundle extras = new Bundle();
        for (Purchases.Purchase purchase : Purchases.of(gms).all()) {
          if (replaced != null && purchase.products().stream().anyMatch(replaced::contains)) {
            extras.putString("oldSkuPurchaseToken", purchase.token());
          }
        }
        answer(reply, buy(gms, productId, data.readString(), extras));
      }
      // getBuyIntentExtraParams(version, package, productId, type, developerPayload, extras)
      case 8 -> {
        data.readInt();
        data.readString();
        String productId = data.readString();
        String type = data.readString();
        data.readString();
        answer(reply, buy(gms, productId, type, bundle(data)));
      }
      // getPurchaseHistory(version, package, type, continuationToken, extras)
      case 9 -> {
        data.readInt();
        data.readString();
        answer(reply, history(gms, data.readString()));
      }
      // getPurchasesExtraParams(version, package, type, continuationToken, extras)
      case 11 -> {
        data.readInt();
        data.readString();
        String type = data.readString();
        data.readString();
        Bundle extras = bundle(data);
        answer(reply, purchases(gms, type, extras != null && extras.getBoolean("includeSuspendedSubscriptions")));
      }
      // consumePurchaseExtraParams(version, package, purchaseToken, extras)
      case 12 -> {
        data.readInt();
        data.readString();
        answer(reply, result(consume(gms, data.readString())));
      }
      // acknowledgePurchase(version, package, purchaseToken, extras)
      case 902 -> {
        data.readInt();
        data.readString();
        answer(reply, result(acknowledge(gms, data.readString())));
      }
      // getSubscriptionManagementIntent(version, package, productId, "subs", extras)
      case 801 -> {
        data.readInt();
        data.readString();
        String productId = data.readString();
        data.readString();
        answer(reply, management(gms, productId, bundle(data)));
      }
      // initialize(version, package, extras, IInAppBillingInitializeCallback)
      case 2101 -> {
        data.readInt();
        data.readString();
        bundle(data);
        Bundle setup = result(OK);
        setup.putInt("BILLING_API_VERSION_KEY", API_VERSION);
        Bundle actions = new Bundle();
        for (String action : Purchases.ACTIONS) actions.putBoolean(action, true);
        setup.putBundle("ENABLED_SUBSCRIPTION_CLIENT_ACTIONS_KEY", actions);
        callback(gms, data.readStrongBinder(), setup);
      }
      // In-app messages (1201), billing config (1301), alternative billing (1401-1601) and external offers and links
      // (1701-1901): the same arguments as initialize, each with a callback that takes one Bundle. The first two are
      // two-way calls.
      case 1201, 1301, 1401, 1501, 1601, 1701, 1801, 1901 -> {
        data.readInt();
        data.readString();
        Bundle extras = bundle(data);
        if (!oneway) reply.writeNoException();
        IBinder callback = data.readStrongBinder();
        callback(gms, callback, switch (code) {
          case 1201 -> message(gms, extras);
          case 1301 -> config(gms);
          default -> program(gms, code, extras);
        });
      }
      // delegateToBackend(extras, IInAppBillingDelegateToBackendCallback): the billing programs' calls, in protobuf.
      case 2001 -> {
        Bundle extras = bundle(data);
        callback(gms, data.readStrongBinder(), backend(gms, extras));
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  /** isBillingSupported's answer for a client's API version, as the devices' Play Store answered each from 1 to 40. */
  private static int supported(int version) {
    if (version >= 3 && version <= API_VERSION) return OK;
    return version == 30 || version == 31 ? BILLING_UNAVAILABLE : ERROR;
  }

  /** The billing country: `gms billing country`'s, else --billing's, else the device locale's. */
  static String country(Gms gms) {
    String country = Purchases.of(gms).country();
    if (country == null) country = Catalog.of(gms).country();
    if (country != null) return country;
    // --locale and `locale` set it; the app's own Locale.setDefault does not.
    country = Resources.getSystem().getConfiguration().getLocales().get(0).getCountry();
    if (country.length() != 2) country = Locale.getDefault().getCountry();
    return country.length() != 2 ? "US" : country;  // none, or a region of several countries (es-419)
  }

  /** getBillingConfigAsync's answer: the billing country. */
  private static Bundle config(Gms gms) {
    String country = country(gms);
    Bundle out = result(OK);
    try {
      out.putString("BILLING_CONFIG", new JSONObject().put("countryCode", country).toString());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  /**
   * The intent of the screen a subscription management action opens. The screen says so when the action is not the
   * subscription's now; a token of no subscription ever owned is a developer's error.
   */
  private Bundle management(Gms gms, String productId, Bundle extras) {
    String action = extras == null ? null : extras.getString("subscription_management_action");
    String token = extras == null ? null : extras.getString("purchase_token");
    if (action == null || !Purchases.ACTIONS.contains(action)) return result(FEATURE_NOT_SUPPORTED);
    // An owned one, or one that has gone (expired, refunded), which the screen says is not available.
    Purchases.Purchase purchase = Purchases.of(gms).byToken(token);
    if (purchase == null) {
      for (Purchases.Purchase each : Purchases.of(gms).history()) if (each.token().equals(token)) purchase = each;
    }
    if (purchase == null || !purchase.type().equals("subs")
        || productId != null && !purchase.products().contains(productId)) {
      return result(DEVELOPER_ERROR);
    }
    Bundle out = result(OK);
    out.putParcelable("SUBSCRIPTION_MANAGEMENT_INTENT",
        screen(gms, StoreScreens.intent("manage").putExtra("token", token).putExtra("action", action)));
    return out;
  }

  /**
   * The Play Store's PURCHASES_UPDATED broadcast, which the library's receiver hands to the app's purchases listener:
   * {@code purchases} as they are now (none for one that is gone).
   */
  static void updated(Gms gms, List<Purchases.Purchase> purchases) {
    String packageName = gms.app().getPackageName();
    Bundle extras = result(OK);
    ArrayList<String> data = new ArrayList<>();
    ArrayList<String> signatures = new ArrayList<>();
    try {
      for (Purchases.Purchase purchase : purchases) {
        String each = purchase.data(packageName, Purchases.of(gms).updateOf(purchase.token()));
        data.add(each);
        signatures.add(PurchaseKey.of(gms).sign(each));
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    extras.putStringArrayList("INAPP_PURCHASE_DATA_LIST", data);
    extras.putStringArrayList("INAPP_DATA_SIGNATURE_LIST", signatures);
    // From API 21 the library's receiver asks its sender for the Play Store's permission. The sender here is the app's
    // own process, so it holds the permission for this one send (receivers are chosen as it is sent), and keeps it only
    // if it had it already.
    ShadowApplication app = Shadows.shadowOf(gms.app());
    boolean held = gms.app().checkSelfPermission(PLAY_BROADCAST) == PackageManager.PERMISSION_GRANTED;
    if (!held) app.grantPermissions(PLAY_BROADCAST);
    try {
      gms.app().sendBroadcast(new Intent("com.android.vending.billing.PURCHASES_UPDATED")
          .setPackage(packageName).putExtras(extras));
    } finally {
      if (!held) app.denyPermissions(PLAY_BROADCAST);
    }
  }

  /**
   * A message screen if the app asks for such messages and a subscription's payment is declined, or a price increase or
   * step up waits for consent; else none.
   */
  private Bundle message(Gms gms, Bundle extras) {
    Bundle out = result(OK);
    ArrayList<Integer> categories = extras == null ? null : extras.getIntegerArrayList("KEY_CATEGORY_IDS");
    Purchases.Purchase due = Purchases.of(gms).messaged();
    if (due != null && categories != null && categories.contains(TRANSACTIONAL)) {
      out.putParcelable("KEY_LAUNCH_INTENT", screen(gms, StoreScreens.intent("message").putExtra("token", due.token())));
    }
    return out;
  }

  /**
   * The alternative billing only (1401-1601) and external offer (1701-1901) calls. An app that is not enrolled (`gms
   * billing enroll`) is answered as devices answered one: BILLING_UNAVAILABLE, and of the two information dialogs a
   * screen of the Play Store's that ends in USER_CANCELED (alternative billing) or ERROR (external offers).
   */
  private Bundle program(Gms gms, int code, Bundle extras) {
    Purchases owned = Purchases.of(gms);
    // launchExternalLink and showBillingProgramInformationDialog: the two dialogs' calls with parameters.
    if (extras != null && extras.containsKey("REQUEST_PARAMS")) {
      if (code == 1901) return link(gms, extras);
      if (code == 1601) return information(gms, extras);
    }
    boolean alternative = code < 1700;
    if (!owned.enrolled(alternative ? Purchases.ALTERNATIVE_ONLY : Purchases.EXTERNAL_OFFER)) {
      if (code == 1601) return dialog(gms, "ALTERNATIVE_BILLING_ONLY_DIALOG_INTENT", "alternative-billing-unavailable");
      if (code == 1901) return dialog(gms, "EXTERNAL_PAYMENT_DIALOG_INTENT", "server-error");
      return result(BILLING_UNAVAILABLE);
    }
    Bundle out = result(OK);
    switch (code) {
      case 1501 -> out.putString("CREATE_ALTERNATIVE_BILLING_ONLY_REPORTING_DETAILS", reportingDetails(owned));
      case 1801 -> out.putString("CREATE_EXTERNAL_PAYMENT_REPORTING_DETAILS", reportingDetails(owned));
      // Shown until accepted once, then answered OK without it, as the library expects of a Play Store.
      case 1601 -> {
        if (!owned.informed(Purchases.ALTERNATIVE_ONLY)) {
          out.putParcelable("ALTERNATIVE_BILLING_ONLY_DIALOG_INTENT",
              screen(gms, StoreScreens.intent("alternative-billing")));
        }
      }
      case 1901 -> out.putParcelable("EXTERNAL_PAYMENT_DIALOG_INTENT",
          screen(gms, StoreScreens.intent("external-offer")));
      default -> {}  // the availability queries (1401, 1701)
    }
    return out;
  }

  /** OK with the intent of a screen under {@code key}: the library shows it and answers with the screen's code. */
  private Bundle dialog(Gms gms, String key, String screen) {
    Bundle out = result(OK);
    out.putParcelable(key, screen(gms, StoreScreens.intent(screen)));
    return out;
  }

  private static String reportingDetails(Purchases owned) {
    try {
      return new JSONObject().put("externalTransactionToken", owned.externalToken()).toString();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * showBillingProgramInformationDialog, which only billing choice has: shown until accepted once. An app not enrolled
   * gets a screen that says something went wrong, as devices did (USER_CANCELED).
   */
  private Bundle information(Gms gms, Bundle extras) {
    Purchases owned = Purchases.of(gms);
    if (!"5".equals(struct(extras.getByteArray("REQUEST_PARAMS")).get("developerBillingProgram"))) {
      return result(BILLING_UNAVAILABLE);
    }
    if (!owned.billingChoice()) return dialog(gms, "ALTERNATIVE_BILLING_ONLY_DIALOG_INTENT", "program-unavailable");
    Bundle out = result(OK);
    if (!owned.informed(Purchases.BILLING_CHOICE)) {
      out.putParcelable("ALTERNATIVE_BILLING_ONLY_DIALOG_INTENT",
          screen(gms, StoreScreens.intent("program-information")));
    }
    return out;
  }

  /** Whether the app is in the BillingProgram of this number (`gms billing enroll`). */
  private static boolean in(Purchases owned, String number) {
    return switch (String.valueOf(number)) {
      case "1" -> owned.enrolled(Purchases.CONTENT_LINK);
      case "3" -> owned.enrolled(Purchases.EXTERNAL_OFFER);
      case "4" -> owned.enrolled(Purchases.EXTERNAL_PAYMENTS);
      case "5" -> owned.billingChoice();
      default -> false;
    };
  }

  private Bundle link(Gms gms, Bundle extras) {
    Map<String, String> params = struct(extras.getByteArray("REQUEST_PARAMS"));
    if (!in(Purchases.of(gms), params.get("externalOfferBillingProgram"))) return result(BILLING_UNAVAILABLE);
    Bundle out = result(OK);
    // LaunchMode 1: the Play Store opens the link; apksim says so and opens nothing.
    out.putParcelable("EXTERNAL_PAYMENT_DIALOG_INTENT", screen(gms, StoreScreens.intent("external-link")
        .putExtra("uri", params.get("externalOfferUri"))
        .putExtra("open", "1".equals(params.get("externalOfferLaunchMode")))));
    return out;
  }

  /**
   * delegateToBackend: the metadata names the library's method and the parameters are a protobuf Struct of strings; the
   * answer is a BillingResult message and the method's response message.
   */
  private static Bundle backend(Gms gms, Bundle extras) {
    String method = "";
    Map<String, String> params = Map.of();
    if (extras != null) {
      try {
        byte[] metadata = extras.getByteArray("REQUEST_METADATA");
        for (Proto.Reader r = new Proto.Reader(metadata == null ? new byte[0] : metadata); r.next();) {
          if (r.field() == 6) method = r.string();
          else r.skip();
        }
      } catch (IOException e) {
        gms.log("billing", "unreadable request metadata: " + e.getMessage());
      }
      params = struct(extras.getByteArray("REQUEST_PARAMS"));
    }
    Purchases owned = Purchases.of(gms);
    String program = params.get("BILLING_PROGRAM");
    int code = BILLING_UNAVAILABLE;
    Proto.Writer response = new Proto.Writer();
    // As devices answered an app not in billing choice: ERROR, not BILLING_UNAVAILABLE as for the other programs. The
    // library reads a billing choice availability's details whatever the code, and reports an error of its own without
    // them.
    if (method.equals("isIndirectBillingProgramAvailable") && "5".equals(program) && !in(owned, program)) {
      code = ERROR;
      response.message(2, new Proto.Writer());
    }
    if (in(owned, program)) {
      switch (method) {
        case "isIndirectBillingProgramAvailable" -> {
          code = OK;
          // Read for billing choice only: field 2, the choice screen's type (1 the app draws it, 2 Google Play does)
          // and whether an external link may be offered.
          if (program.equals("5")) {
            response.message(2, new Proto.Writer()
                .varint(1, owned.enrolled(Purchases.CHOICE_DEVELOPER_SCREEN) ? 1 : 2).varint(2, 1));
          }
        }
        case "createIndirectBillingReportingDetails" -> {
          code = OK;
          // The reporting details' oneof 2 is the proto form, whose field 2 is the token.
          response.message(2, new Proto.Writer().string(2, owned.externalToken()));
        }
        case "getBillingChoiceInfo" -> {
          code = OK;
          // The image of Google Play's choice (an address that never resolves) and no loyalty text.
          response.string(1, CHOICE_IMAGE);
        }
        default -> code = FEATURE_NOT_SUPPORTED;
      }
    }
    Bundle out = new Bundle();
    out.putByteArray("BILLING_RESULT", new Proto.Writer().varint(1, code)
        .string(2, code == OK ? "" : "apksim's simulated Play Store answered " + code).toByteArray());
    out.putByteArray("RESPONSE_DATA", response.toByteArray());
    return out;
  }

  /** A google.protobuf.Struct's string values; empty if unreadable. */
  private static Map<String, String> struct(byte[] bytes) {
    Map<String, String> values = new HashMap<>();
    if (bytes == null) return values;
    try {
      for (Proto.Reader struct = new Proto.Reader(bytes); struct.next();) {
        if (struct.field() != 1) {
          struct.skip();
          continue;
        }
        String key = null;
        String value = null;
        for (Proto.Reader entry = struct.message(); entry.next();) {
          if (entry.field() == 1) {
            key = entry.string();
          } else if (entry.field() == 2) {
            for (Proto.Reader v = entry.message(); v.next();) {
              if (v.field() == 3) value = v.string();  // Value's string_value
              else v.skip();
            }
          } else {
            entry.skip();
          }
        }
        values.put(key, value);
      }
    } catch (IOException e) {
      values.clear();
    }
    return values;
  }

  private PendingIntent screen(Gms gms, Intent intent) {
    return PendingIntent.getActivity(gms.app(), requests.incrementAndGet(), intent,
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  /** The products asked for that the catalog has, and the others as UnfetchedProducts. */
  private static Bundle products(Gms gms, String type, Bundle query) {
    ArrayList<String> ids = query == null ? null : query.getStringArrayList("ITEM_ID_LIST");
    if (ids == null) return result(DEVELOPER_ERROR);
    Catalog catalog = Catalog.of(gms);
    ArrayList<String> found = new ArrayList<>();
    ArrayList<String> unfetched = new ArrayList<>();
    try {
      Purchases owned = Purchases.of(gms);
      String country = country(gms);
      for (String id : ids) {
        BillingSpec.Product product = catalog.get(id, type);
        String details = product == null ? null
            : Catalog.details(product, offer -> eligible(owned, id, offer), country);
        if (details != null) {
          found.add(details);
        } else {
          // statusCode 3: PRODUCT_NOT_FOUND; 4: NO_ELIGIBLE_OFFER (no plan is sold in this country).
          unfetched.add(new JSONObject().put("productId", id).put("type", type)
              .put("statusCode", product == null ? 3 : 4).toString());
        }
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);  // only strings and whole numbers
    }
    Bundle out = result(OK);
    out.putStringArrayList("DETAILS_LIST", found);
    out.putStringArrayList("UNFETCHED_PRODUCT_LIST", unfetched);
    return out;
  }

  /** Whether the account may take the offer of the product now. */
  static boolean eligible(Purchases owned, String productId, BillingSpec.Offer offer) {
    String eligibility = offer.eligibility();
    return switch (eligibility) {
      case "developer" -> true;
      case "new-subscription" -> !owned.subscribed(productId);
      case "new-app" -> !owned.subscribed();
      default -> owned.entitled(eligibility.substring("upgrade:".length()));
    };
  }

  /**
   * Whether the account already owns one of the products, so that it cannot buy them: a purchase other than the one with
   * the token {@code replaced} has it (a change of a subscription may keep a product of the one it replaces). A prepaid
   * plan's purchase may top up a prepaid one.
   */
  static boolean owned(Gms gms, List<String> products, String type, List<String> offers, String replaced) {
    Purchases owned = Purchases.of(gms);
    for (int i = 0; i < products.size(); i++) {
      BillingSpec.Product product = Catalog.of(gms).get(products.get(i), type);
      if (product == null) continue;
      String token = offers == null || i >= offers.size() ? null : offers.get(i);
      boolean prepaid = product.price() == null && product.plans().stream()
          .anyMatch(plan -> plan.type().equals(Term.PREPAID) && (token == null || plan.token().equals(token)));
      if (owned.owns(product.id(), replaced, prepaid)) return true;
    }
    return false;
  }

  /**
   * The intent that starts the purchase screen (BuyActivity). A product the store does not have gets one too: the screen
   * says so and the purchases listener is told ERROR, as measured on a device. Several products (one-time ones, or a
   * subscription and its add-ons) come with additionalSkus, and make one purchase.
   */
  private Bundle buy(Gms gms, String productId, String type, Bundle extras) {
    ArrayList<String> products = new ArrayList<>(List.of(productId));
    ArrayList<String> more = extras == null ? null : extras.getStringArrayList("additionalSkus");
    if (more != null) {
      ArrayList<String> types = extras.getStringArrayList("additionalSkuTypes");
      // One-time products and subscriptions are not sold in one purchase.
      if (types != null && types.stream().anyMatch(each -> !each.equals(type))) return result(DEVELOPER_ERROR);
      products.addAll(more);
    }
    Purchases owned = Purchases.of(gms);
    String replaced = extras == null ? null : extras.getString("oldSkuPurchaseToken");
    ArrayList<String> offers = extras == null ? null : extras.getStringArrayList("SKU_OFFER_ID_TOKEN_LIST");
    if (owned(gms, products, type, offers, replaced)) return result(ITEM_ALREADY_OWNED);
    Intent intent = new Intent(BUY).setPackage(GmsGate.VENDING).putStringArrayListExtra("products", products)
        .putExtra("type", type);
    if (extras != null) {
      intent.putExtra("accountId", extras.getString("accountId"))
          .putExtra("profileId", extras.getString("obfuscatedProfileId"))
          .putExtra("replaced", replaced)
          .putStringArrayListExtra("offerTokens", extras.getStringArrayList("SKU_OFFER_ID_TOKEN_LIST"))
          .putExtra("originalExternalTransactionId", extras.getString("originalExternalTransactionId"));
      choice(owned, extras, intent);
    }
    Bundle out = result(OK);
    out.putParcelable("BUY_INTENT", screen(gms, intent));
    return out;
  }

  /**
   * Whether the purchase screen offers the app's own billing beside Google Play: developerBillingOptionParams of the
   * external payments or billing choice program (the app draws the latter's choice screen itself in one form), else a
   * user choice billing app's listener. Both once the app is enrolled.
   */
  private static void choice(Purchases owned, Bundle extras, Intent intent) {
    if (extras.containsKey("developerBillingProgram")) {
      int program = extras.getInt("developerBillingProgram");
      if (program == 4 ? owned.enrolled(Purchases.EXTERNAL_PAYMENTS)
          : program == 5 && owned.enrolled(Purchases.BILLING_CHOICE)
              && !owned.enrolled(Purchases.CHOICE_DEVELOPER_SCREEN)) {
        intent.putExtra("choice", "developer")
            .putExtra("linkUri", extras.getString("developerBillingLinkUri"))
            .putExtra("open", extras.getInt("developerBillingLaunchMode") == 1)
            .putExtra("externalTransactionToken", extras.getString("externalTransactionToken"));
      }
    } else if (extras.getBoolean("enableAlternativeBilling") && owned.enrolled(Purchases.USER_CHOICE)) {
      intent.putExtra("choice", "user");
    }
  }

  private static Bundle purchases(Gms gms, String type, boolean suspended) {
    Purchases owned = Purchases.of(gms);
    ArrayList<Purchases.Purchase> listed = new ArrayList<>();
    for (Purchases.Purchase purchase : owned.all()) {
      // A subscription on account hold or paused is listed only to an app that asks for suspended ones.
      if (purchase.type().equals(type) && (suspended || !purchase.suspended())) {
        listed.add(purchase);
      }
    }
    String packageName = gms.app().getPackageName();
    return list(gms, listed, p -> p.data(packageName, owned.updateOf(p.token())));
  }

  /** The last purchase of each product of the type, whatever became of it. */
  private static Bundle history(Gms gms, String type) {
    Purchases owned = Purchases.of(gms);
    // Both phones compared answered ERROR for an app Play does not know, though its other queries succeeded.
    if (!owned.published()) return result(ERROR);
    List<Purchases.Purchase> past = owned.history();
    past.removeIf(p -> !p.type().equals(type));
    return list(gms, past, Purchases.Purchase::history);
  }

  private interface Json {
    String of(Purchases.Purchase purchase) throws JSONException;
  }

  private static Bundle list(Gms gms, List<Purchases.Purchase> purchases, Json json) {
    ArrayList<String> ids = new ArrayList<>();
    ArrayList<String> data = new ArrayList<>();
    ArrayList<String> signatures = new ArrayList<>();
    PurchaseKey key = PurchaseKey.of(gms);
    try {
      for (Purchases.Purchase purchase : purchases) {
        ids.add(purchase.productId());
        String each = json.of(purchase);
        data.add(each);
        signatures.add(key.sign(each));
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    Bundle out = result(OK);
    out.putStringArrayList("INAPP_PURCHASE_ITEM_LIST", ids);
    out.putStringArrayList("INAPP_PURCHASE_DATA_LIST", data);
    out.putStringArrayList("INAPP_DATA_SIGNATURE_LIST", signatures);
    return out;
  }

  private static int acknowledge(Gms gms, String token) {
    // (Devices answer a token they do not know DEVELOPER_ERROR too.)
    return Purchases.of(gms).acknowledge(token) ? OK : DEVELOPER_ERROR;
  }

  /** A one-time product's purchase goes away, so the product can be bought again. */
  private static int consume(Gms gms, String token) {
    Purchases owned = Purchases.of(gms);
    Purchases.Purchase purchase = owned.byToken(token);
    if (purchase == null || purchase.pending() || purchase.type().equals("subs")) return DEVELOPER_ERROR;
    // (The library runs calls on a pool: of two at once for one token, one consumes it.)
    return owned.remove(token) ? OK : DEVELOPER_ERROR;
  }

  static Bundle result(int code) {
    Bundle bundle = new Bundle();
    bundle.putInt("RESPONSE_CODE", code);
    bundle.putString("DEBUG_MESSAGE", code == OK ? "" : "apksim's simulated Play Store answered " + code);
    return bundle;
  }

  private static Bundle bundle(Parcel data) {
    return data.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(data);
  }

  private static void answer(Parcel reply, Bundle bundle) {
    reply.writeNoException();
    reply.writeInt(1);
    bundle.writeToParcel(reply, 0);
  }

  /** Each of the service's callback interfaces has one method, code 1, that takes a Bundle. */
  private static void callback(Gms gms, IBinder callback, Bundle bundle) {
    gms.reply(() -> {
      Parcel reply = Parcel.obtain();
      try {
        Parcel data = Wire.call(callback.getInterfaceDescriptor());
        try {
          data.writeInt(1);
          bundle.writeToParcel(data, 0);
          // Not one-way: IInAppBillingServiceCallback writes to the reply.
          if (!callback.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)) {
            gms.log("billing", "a callback was not taken: " + callback.getInterfaceDescriptor());
          }
          reply.readException();  // what the callback threw is in the reply (Gms.reply logs it)
        } finally {
          data.recycle();
        }
      } catch (RemoteException e) {
        gms.log("billing", "a callback failed: " + e);
      } finally {
        reply.recycle();
      }
    });
  }
}
