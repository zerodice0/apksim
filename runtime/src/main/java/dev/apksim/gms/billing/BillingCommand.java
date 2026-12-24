package dev.apksim.gms.billing;

import dev.apksim.BillingSpec;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * `gms billing ...`: the simulated Play Store's products and billing country, the next purchase's outcome, what is owned,
 * the alternative billing and offer programs the app is in, and subscriptions' payment problems and pauses.
 */
public final class BillingCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms billing [product add ID inapp|subs PRICE CURRENCY [TITLE]"
      + " | product remove ID | product clear | next ok|cancel|pending|error CODE | purchases | complete TOKEN"
      + " | refund TOKEN | payment TOKEN ok|grace|hold | pause TOKEN P1W..P4W|P1M..P3M | resume TOKEN"
      + " | country CC|default | enroll " + String.join("|", Purchases.PROGRAMS) + " on|off | clear]";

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
                + (p.payment() == null ? "" : " payment-" + p.payment()) + (p.canceled() ? " canceled" : "")
                + (p.paused() ? " paused" : "") + due(p))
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
        String why = owned.payment(a[2], a[3].equals("ok") ? null : a[3]);
        return why == null ? "ok: the payment of " + a[2] + " is " + a[3] : "error: " + why;
      }
      case "pause" -> {
        if (a.length != 4) return USAGE;
        String why = owned.pause(a[2], a[3]);
        return why == null ? "ok: " + a[2] + " pauses for " + a[3] + " when its period ends" : "error: " + why;
      }
      case "resume" -> {
        if (a.length != 3) return USAGE;
        return owned.resume(a[2]) ? "ok: resumed " + a[2] : "error: no paused subscription " + a[2];
      }
      case "country" -> {
        if (a.length != 3) return USAGE;
        try {
          owned.country(a[2].equals("default") ? null : BillingSpec.country(a[2]));
        } catch (IllegalArgumentException e) {
          return "error: " + e.getMessage();
        }
        return "ok: the billing country is " + BillingService.country(gms);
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
        .map(p -> p.id() + " " + p.type() + " "
            + (p.price() != null ? p.price().toPlainString()
                : p.plans().stream().map(plan -> plan.price().toPlainString()).collect(Collectors.joining("/")))
            + " " + p.currency())
        .collect(Collectors.joining(", "));
    Purchases owned = Purchases.of(gms);
    String signatures = PurchaseKey.of(gms).signs()
        ? "purchases are signed with --billing-key, not Play's key, so only a check against its public key passes"
        : "purchase signatures are empty, so a server's check fails";
    return "simulated Play Store (no money moves; " + signatures + "); products: "
        + (products.isEmpty() ? "none" : products)
        + "; country: " + BillingService.country(gms)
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
      catalog.add(Catalog.product(a[3], a[4], a[5], a[6], title));
    } catch (IllegalArgumentException e) {
      return "error: " + e.getMessage();
    }
    return "ok: added " + a[3];
  }

  /** A pending purchase is paid: the Play Store tells the app with a PURCHASES_UPDATED broadcast. */
  private static String complete(Gms gms, Purchases owned, String token) {
    Purchases.Purchase paid = owned.complete(token);
    if (paid == null) return "error: no pending purchase " + token;
    BillingService.updated(gms, List.of(paid));
    return "ok: completed " + token;
  }

  /** A subscription's state in `gms billing purchases`, with the date its next change is due by the app's clock. */
  private static String due(Purchases.Purchase p) {
    Purchases.Term term = p.term();
    if (term == null || p.pending()) return "";
    if (p.paused()) return " resumes=" + date(term.resumes());
    return " period-end=" + date(term.end()) + (term.pause() == null ? "" : " pause=" + term.pause());
  }

  private static String date(long at) {
    return Instant.ofEpochMilli(at).truncatedTo(ChronoUnit.SECONDS).toString();
  }
}
