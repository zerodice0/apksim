package dev.apksim.gms.billing;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.json.JSONException;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;

/**
 * `gms billing ...`: the simulated Play Store's products, the next purchase's outcome, what is owned, the alternative
 * billing and offer programs the app is in, and subscriptions' payment problems.
 */
public final class BillingCommand implements GmsCommand {
  private static final String PLAY_BROADCAST = "com.google.android.finsky.permission.PLAY_BILLING_LIBRARY_BROADCAST";
  private static final String USAGE = "error: usage: gms billing [product add ID inapp|subs PRICE CURRENCY [TITLE]"
      + " | product remove ID | product clear | next ok|cancel|pending|error CODE | purchases | complete TOKEN"
      + " | refund TOKEN | payment TOKEN ok|grace|hold | enroll " + String.join("|", Purchases.PROGRAMS)
      + " on|off | clear]";

  @Override
  public String run(Gms gms, String[] a) {
    if (a.length == 1) return status(gms);
    Purchases owned = Purchases.of(gms);
    switch (a[1]) {
      case "product" -> {
        return product(gms, a);
      }
      case "next" -> {
        String outcome = String.join(" ", Arrays.copyOfRange(a, 2, a.length));
        // (Code 0 is `ok`: an error with it would have no purchase to show.)
        if (!outcome.matches("ok|cancel|pending|error -?[1-9][0-9]{0,2}")) return USAGE;
        owned.next(outcome);
        return "ok: the next purchase is " + outcome;
      }
      case "purchases" -> {
        List<Purchases.Purchase> all = owned.all();
        return all.isEmpty() ? "no purchases" : all.stream()
            .map(p -> p.token() + " " + String.join("+", p.products()) + " " + p.type() + " "
                + (p.pending() ? "pending" : p.acknowledged() ? "acknowledged" : "unacknowledged")
                + (p.payment() == null ? "" : " payment-" + p.payment()) + (p.canceled() ? " canceled" : ""))
            .collect(Collectors.joining("; "));
      }
      case "complete" -> {
        return a.length == 3 ? complete(gms, owned, a[2]) : USAGE;
      }
      case "refund" -> {
        if (a.length != 3) return USAGE;
        return owned.remove(a[2]) ? "ok: refunded " + a[2] : "error: no purchase " + a[2];
      }
      case "payment" -> {
        if (a.length != 4 || !a[3].matches("ok|grace|hold")) return USAGE;
        return owned.payment(a[2], a[3].equals("ok") ? null : a[3])
            ? "ok: the payment of " + a[2] + " is " + a[3] : "error: no paid subscription " + a[2];
      }
      case "enroll" -> {
        if (a.length != 4 || !Purchases.PROGRAMS.contains(a[2]) || !a[3].matches("on|off")) return USAGE;
        owned.enroll(a[2], a[3].equals("on"));
        return "ok: " + (a[3].equals("on") ? "enrolled in " : "not enrolled in ") + a[2];
      }
      case "clear" -> {
        return a.length == 2 ? "ok: cleared " + owned.clear() + " purchases" : USAGE;
      }
      default -> {
        return USAGE;
      }
    }
  }

  private static String status(Gms gms) {
    String products = Catalog.of(gms).all().stream()
        .map(p -> p.id() + " " + p.type() + " " + p.price().toPlainString() + " " + p.currency())
        .collect(Collectors.joining(", "));
    Purchases owned = Purchases.of(gms);
    String signatures = PurchaseKey.of(gms).signs()
        ? "purchases are signed with --billing-key, not Play's key, so only a check against its public key passes"
        : "purchase signatures are empty, so a server's check fails";
    return "simulated Play Store (no money moves; " + signatures + "); products: "
        + (products.isEmpty() ? "none" : products)
        + (owned.programs().isEmpty() ? "" : "; enrolled in " + String.join(", ", owned.programs()))
        + "; next purchase: " + owned.next() + "; purchases: " + owned.all().size();
  }

  private static String product(Gms gms, String[] a) {
    Catalog catalog = Catalog.of(gms);
    if (a.length == 4 && a[2].equals("remove")) {
      return catalog.remove(a[3]) ? "ok: removed " + a[3] : "error: no product " + a[3];
    }
    if (a.length == 3 && a[2].equals("clear")) return "ok: cleared " + catalog.clear() + " products";
    if (a.length < 7 || !a[2].equals("add")) return USAGE;
    String title = a.length > 7 ? String.join(" ", Arrays.copyOfRange(a, 7, a.length)) : a[3];
    try {
      catalog.add(Catalog.product(a[3], a[4], a[5], a[6], title, "", "P1M"));
    } catch (IllegalArgumentException e) {
      return "error: " + e.getMessage();
    }
    return "ok: added " + a[3];
  }

  /** A pending purchase is paid: the Play Store tells the app with a PURCHASES_UPDATED broadcast. */
  private static String complete(Gms gms, Purchases owned, String token) {
    Purchases.Purchase paid = owned.complete(token);
    if (paid == null) return "error: no pending purchase " + token;
    String packageName = gms.app().getPackageName();
    Bundle extras = BillingService.result(BillingService.OK);
    try {
      String data = paid.data(packageName, null);
      extras.putStringArrayList("INAPP_PURCHASE_DATA_LIST", new ArrayList<>(List.of(data)));
      extras.putStringArrayList("INAPP_DATA_SIGNATURE_LIST",
          new ArrayList<>(List.of(PurchaseKey.of(gms).sign(data))));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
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
    return "ok: completed " + token;
  }
}
