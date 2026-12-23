package dev.apksim.gms.billing;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play Store's InAppBillingService as Play Billing Library 9.2.1's proxy calls it (docs/internals/play-services.md
 * has the transaction table). Every argument is an int, a String, a Bundle or a callback binder; answers are Bundles
 * with RESPONSE_CODE. Nothing here is a real purchase: no money moves, and a signature is empty or made with the
 * developer's own --billing-key, never Play's.
 */
public final class BillingService implements GmsService {
  static final int OK = 0;
  static final int USER_CANCELED = 1;
  static final int BILLING_UNAVAILABLE = 3;
  static final int ITEM_UNAVAILABLE = 4;
  static final int DEVELOPER_ERROR = 5;
  static final int ITEM_ALREADY_OWNED = 7;
  static final int FEATURE_NOT_SUPPORTED = -2;

  /** The action of the PendingIntent a purchase is started with (GmsTable's billing screen). */
  static final String BUY = "dev.apksim.gms.billing.BUY";

  /**
   * The API version the initialize call is answered with. The library turns features on by it: 26 is what
   * QueryPurchasesParams' suspended subscriptions need. isFeatureSupported answers from this number alone, so it says OK
   * for alternative billing and external offers too, as it does on a device with a Play Store this new; their calls are
   * refused. (27 and 28 add features that are not simulated.)
   */
  private static final int API_VERSION = 26;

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
        reply.writeNoException();
        reply.writeInt(OK);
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
      // getPurchasesExtraParams(version, package, type, continuationToken, extras)
      case 11 -> {
        data.readInt();
        data.readString();
        answer(reply, purchases(gms, data.readString()));
      }
      // consumePurchaseExtraParams(version, package, purchaseToken, extras)
      case 12 -> {
        data.readInt();
        data.readString();
        answer(reply, result(consume(gms, data.readString())));
      }
      // getSkuDetailsExtraParams(version, package, type, {ITEM_ID_LIST}, extras)
      case 901 -> {
        data.readInt();
        data.readString();
        String type = data.readString();
        answer(reply, products(gms, type, bundle(data)));
      }
      // acknowledgePurchase(version, package, purchaseToken, extras)
      case 902 -> {
        data.readInt();
        data.readString();
        answer(reply, result(acknowledge(gms, data.readString())));
      }
      // getSubscriptionManagementIntent
      case 801 -> answer(reply, result(FEATURE_NOT_SUPPORTED));
      // initialize(version, package, extras, IInAppBillingInitializeCallback)
      case 2101 -> {
        data.readInt();
        data.readString();
        bundle(data);
        Bundle setup = result(OK);
        setup.putInt("BILLING_API_VERSION_KEY", API_VERSION);
        callback(gms, data.readStrongBinder(), setup);
      }
      // In-app messages (1201), billing config (1301), alternative billing (1401-1601) and external offers
      // (1701-1901): the same arguments as initialize, each with a callback that takes one Bundle. The first two are
      // two-way calls. Only the config is answered with data; a refused in-app message call reaches the app as "no action
      // needed". The alternative billing availability query (1401) answers what devices answered an app that has no
      // alternative billing.
      case 1201, 1301, 1401, 1501, 1601, 1701, 1801, 1901 -> {
        data.readInt();
        data.readString();
        bundle(data);
        if (!oneway) reply.writeNoException();
        callback(gms, data.readStrongBinder(), switch (code) {
          case 1301 -> config();
          case 1401 -> result(BILLING_UNAVAILABLE);
          default -> result(FEATURE_NOT_SUPPORTED);
        });
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  /**
   * getBillingConfigAsync's answer: the country of the simulated device's locale (--locale and `locale` set it; the
   * app's own Locale.setDefault does not), else of the default Locale, else US.
   */
  private static Bundle config() {
    String country = Resources.getSystem().getConfiguration().getLocales().get(0).getCountry();
    if (country.length() != 2) country = Locale.getDefault().getCountry();
    if (country.length() != 2) country = "US";  // none, or a region of several countries (es-419)
    Bundle out = result(OK);
    try {
      out.putString("BILLING_CONFIG", new JSONObject().put("countryCode", country).toString());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  /** The products asked for that the catalog has, and the others as UnfetchedProducts. */
  private static Bundle products(Gms gms, String type, Bundle query) {
    ArrayList<String> ids = query == null ? null : query.getStringArrayList("ITEM_ID_LIST");
    if (ids == null) return result(DEVELOPER_ERROR);
    Catalog catalog = Catalog.of(gms);
    ArrayList<String> found = new ArrayList<>();
    ArrayList<String> unfetched = new ArrayList<>();
    try {
      for (String id : ids) {
        Catalog.Product product = catalog.get(id, type);
        if (product != null) {
          found.add(product.details());
        } else {
          // statusCode 3: PRODUCT_NOT_FOUND
          unfetched.add(new JSONObject().put("productId", id).put("type", type).put("statusCode", 3).toString());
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

  /** The intent that starts the purchase screen (BuyActivity). */
  private Bundle buy(Gms gms, String productId, String type, Bundle extras) {
    // Several products in one purchase are not simulated: said, rather than selling the first alone.
    if (extras != null && extras.containsKey("additionalSkus")) return result(FEATURE_NOT_SUPPORTED);
    if (Catalog.of(gms).get(productId, type) == null) return result(ITEM_UNAVAILABLE);
    if (Purchases.of(gms).owns(productId)) return result(ITEM_ALREADY_OWNED);
    Intent intent = new Intent(BUY).setPackage(GmsGate.VENDING).putExtra("productId", productId).putExtra("type", type);
    if (extras != null) {
      intent.putExtra("accountId", extras.getString("accountId"))
          .putExtra("profileId", extras.getString("obfuscatedProfileId"))
          .putExtra("replaced", extras.getString("oldSkuPurchaseToken"));
    }
    Bundle out = result(OK);
    out.putParcelable("BUY_INTENT", PendingIntent.getActivity(gms.app(), requests.incrementAndGet(), intent,
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    return out;
  }

  private static Bundle purchases(Gms gms, String type) {
    ArrayList<String> ids = new ArrayList<>();
    ArrayList<String> data = new ArrayList<>();
    ArrayList<String> signatures = new ArrayList<>();
    String packageName = gms.app().getPackageName();
    PurchaseKey key = PurchaseKey.of(gms);
    try {
      Purchases owned = Purchases.of(gms);
      for (Purchases.Purchase purchase : owned.all()) {
        if (!purchase.type().equals(type)) continue;
        ids.add(purchase.productId());
        String json = purchase.data(packageName, owned.updateOf(purchase.token()));
        data.add(json);
        signatures.add(key.sign(json));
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
    Purchases owned = Purchases.of(gms);
    Purchases.Purchase purchase = owned.byToken(token);
    // (Devices answer a token they do not know DEVELOPER_ERROR too.)
    if (purchase == null || purchase.pending()) return DEVELOPER_ERROR;
    owned.update(purchase.withState(false, true));
    return OK;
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
