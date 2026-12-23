package dev.apksim.gmsfixture.billing;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchaseHistoryRecord;
import com.android.billingclient.api.SkuDetails;
import com.android.billingclient.api.SkuDetailsParams;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * On launch: connects and asks for the SKU details, the purchase history and the purchases, the way a library before 6
 * did. Buttons buy a one-time product and a subscription from their SkuDetails, consume, and run the old AIDL's calls
 * (versions 3 to 6) that no current library sends. Each result is one "gms-fixture: ITEM RESULT" log line.
 */
@SuppressWarnings("deprecation")
public class LegacyBillingActivity extends Activity {
  private static final String PRODUCT = "gms_fixture_fake_product";
  private static final String SUB_BASIC = "gms_fixture_fake_sub_basic";
  private static final String SUB_PRO = "gms_fixture_fake_sub_pro";
  private static final String DESCRIPTOR = "com.android.vending.billing.IInAppBillingService";

  private BillingClient client;
  /** Filled by two queries' callbacks, each on a thread of the library's. */
  private final List<SkuDetails> details = new CopyOnWriteArrayList<>();
  private IBinder service;

  private static void line(String item, String result) {
    Log.i("gms-fixture", item + " " + result.replace('\n', ' '));
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.VERTICAL);
    buttons.setFitsSystemWindows(true);
    setContentView(buttons);
    button(buttons, "buy", () -> buy(PRODUCT));
    button(buttons, "subscribe", () -> buy(SUB_BASIC));
    button(buttons, "purchases", this::purchases);
    button(buttons, "history", this::history);
    button(buttons, "consume", this::consume);
    button(buttons, "aidlQuery", this::aidlQuery);
    button(buttons, "aidlBuy", () -> aidlBuy(3, PRODUCT, "inapp"));
    button(buttons, "aidlReplace", () -> aidlBuy(7, SUB_PRO, "subs"));
    button(buttons, "aidlConsume", this::aidlConsume);
    client = BillingClient.newBuilder(this)
        .setListener((result, purchases) ->
            line("legacy.updated", describe(result) + " purchases=" + describe(purchases)))
        .enablePendingPurchases()
        .build();
    client.startConnection(new BillingClientStateListener() {
      @Override
      public void onBillingSetupFinished(BillingResult result) {
        line("legacy.connect", describe(result));
        skus(BillingClient.SkuType.INAPP, List.of(PRODUCT));
        skus(BillingClient.SkuType.SUBS, List.of(SUB_BASIC));
        history();
        purchases();
      }

      @Override
      public void onBillingServiceDisconnected() {
        line("legacy.disconnected", "");
      }
    });
    bindService(new Intent("com.android.vending.billing.InAppBillingService.BIND").setPackage("com.android.vending"),
        new ServiceConnection() {
          @Override
          public void onServiceConnected(ComponentName name, IBinder binder) {
            service = binder;
            line("legacy.aidl", "bound");
          }

          @Override
          public void onServiceDisconnected(ComponentName name) {}
        }, Context.BIND_AUTO_CREATE);
  }

  private void button(LinearLayout into, String text, Runnable pressed) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    into.addView(button);
  }

  private void skus(String type, List<String> ids) {
    client.querySkuDetailsAsync(SkuDetailsParams.newBuilder().setSkusList(ids).setType(type).build(),
        (result, found) -> {
          StringBuilder s = new StringBuilder(describe(result)).append(" found=");
          if (found != null) {
            for (SkuDetails each : found) {
              details.add(each);
              s.append(each.getSku()).append(':').append(each.getType()).append(':')
                  .append(each.getPriceAmountMicros()).append(':').append(each.getPriceCurrencyCode()).append(' ');
            }
          }
          line("legacy.skus." + type, s.toString().trim());
        });
  }

  private void buy(String id) {
    for (SkuDetails each : details) {
      if (each.getSku().equals(id)) {
        line("legacy.flow", describe(client.launchBillingFlow(this,
            BillingFlowParams.newBuilder().setSkuDetails(each).build())));
        return;
      }
    }
    line("legacy.flow", "skipped no-sku-details");
  }

  private void purchases() {
    client.queryPurchasesAsync(BillingClient.SkuType.INAPP,
        (result, purchases) -> line("legacy.purchases", describe(result) + " purchases=" + describe(purchases)));
  }

  private void history() {
    client.queryPurchaseHistoryAsync(BillingClient.SkuType.INAPP, (result, records) -> {
      StringBuilder s = new StringBuilder("[");
      if (records != null) {
        for (PurchaseHistoryRecord each : records) {
          if (s.length() > 1) s.append(',');
          s.append(String.join("+", each.getSkus()));
        }
      }
      line("legacy.history", describe(result) + " records=" + s + "]");
    });
  }

  private void consume() {
    client.queryPurchasesAsync(BillingClient.SkuType.INAPP, (result, purchases) -> client.consumeAsync(
        ConsumeParams.newBuilder()
            .setPurchaseToken(purchases.isEmpty() ? "no-such-token" : purchases.get(0).getPurchaseToken())
            .build(),
        (consumed, token) -> line("legacy.consume", describe(consumed))));
  }

  /** One transaction of the old AIDL: the arguments after the interface token, and the reply past its exception. */
  private interface Call {
    void write(Parcel data);
  }

  private Parcel transact(int code, Call arguments) throws RemoteException {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    data.writeInterfaceToken(DESCRIPTOR);
    data.writeInt(3);
    data.writeString(getPackageName());
    arguments.write(data);
    service.transact(code, data, reply, 0);
    data.recycle();
    reply.readException();
    return reply;
  }

  private static Bundle bundle(Parcel reply) {
    return reply.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(reply);
  }

  private static String list(Bundle bundle) {
    return bundle.getInt("RESPONSE_CODE") + " " + bundle.getStringArrayList("INAPP_PURCHASE_ITEM_LIST");
  }

  /** getSkuDetails (2), getPurchases (4) and getPurchaseHistory (9). */
  private void aidlQuery() {
    try {
      Parcel reply = transact(2, data -> {
        data.writeString("inapp");
        data.writeInt(1);
        Bundle query = new Bundle();
        query.putStringArrayList("ITEM_ID_LIST", new ArrayList<>(List.of(PRODUCT)));
        query.writeToParcel(data, 0);
      });
      Bundle skus = bundle(reply);
      List<String> found = skus.getStringArrayList("DETAILS_LIST");
      line("legacy.aidl.skus", skus.getInt("RESPONSE_CODE") + " " + found.size());
      reply = transact(4, data -> {
        data.writeString("inapp");
        data.writeString(null);
      });
      line("legacy.aidl.purchases", list(bundle(reply)));
      reply = transact(9, data -> {
        data.writeString("inapp");
        data.writeString(null);
        data.writeInt(0);
      });
      line("legacy.aidl.history", list(bundle(reply)));
    } catch (RemoteException | RuntimeException e) {
      line("legacy.aidl.failure", e.toString());
    }
  }

  /** getBuyIntent (3), or getBuyIntentToReplaceSkus (7) of the basic subscription. */
  private void aidlBuy(int code, String sku, String type) {
    try {
      Parcel reply = transact(code, data -> {
        if (code == 7) data.writeStringList(List.of(SUB_BASIC));
        data.writeString(sku);
        data.writeString(type);
        data.writeString("payload");
      });
      Bundle answer = bundle(reply);
      line("legacy.aidl.intent", String.valueOf(answer.getInt("RESPONSE_CODE")));
      PendingIntent buy = answer.getParcelable("BUY_INTENT");
      if (buy != null) startIntentSenderForResult(buy.getIntentSender(), 1, null, 0, 0, 0);
    } catch (RemoteException | IntentSender.SendIntentException | RuntimeException e) {
      line("legacy.aidl.failure", e.toString());
    }
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode != 1) return;
    String purchase = data == null ? null : data.getStringExtra("INAPP_PURCHASE_DATA");
    line("legacy.aidl.result", (data == null ? "null" : String.valueOf(data.getIntExtra("RESPONSE_CODE", -100)))
        + " " + (purchase == null ? "none" : purchase.replaceAll(".*\"productId\":\"([^\"]*)\".*", "$1")));
  }

  /** getPurchases (4), then consumePurchase (5) of its first token. */
  private void aidlConsume() {
    try {
      Bundle owned = bundle(transact(4, data -> {
        data.writeString("inapp");
        data.writeString(null);
      }));
      List<String> purchases = owned.getStringArrayList("INAPP_PURCHASE_DATA_LIST");
      String token = purchases.isEmpty() ? "no-such-token"
          : purchases.get(0).replaceAll(".*\"purchaseToken\":\"([^\"]*)\".*", "$1");
      Parcel reply = transact(5, data -> data.writeString(token));
      line("legacy.aidl.consume", String.valueOf(reply.readInt()));
    } catch (RemoteException | RuntimeException e) {
      line("legacy.aidl.failure", e.toString());
    }
  }

  private static String describe(BillingResult result) {
    return "code=" + result.getResponseCode();
  }

  private static String describe(List<Purchase> purchases) {
    if (purchases == null) return "null";
    StringBuilder s = new StringBuilder("[");
    for (Purchase each : purchases) {
      if (s.length() > 1) s.append(',');
      s.append(String.join("+", each.getSkus())).append(":state=").append(each.getPurchaseState());
    }
    return s.append(']').toString();
  }
}
