package dev.apksim.gms.billing;

import dev.apksim.BillingSpec;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * `gms billing ...`: the simulated Play Store's products, prices and billing country, the next purchase's outcome, what is
 * owned, the alternative billing and offer programs the app is in, and subscriptions' payment problems and pauses.
 */
public final class BillingCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms billing [product add ID inapp|subs PRICE CURRENCY [TITLE]"
      + " | product remove ID | product clear | next ok|cancel|pending|error CODE | purchases | complete TOKEN"
      + " | refund TOKEN | payment TOKEN ok|grace|hold | pause TOKEN P1W..P4W|P1M..P3M | resume TOKEN"
      + " | price ID[/PLAN] PRICE [opt-in|opt-out] | country CC|default | published on|off | enroll " + String.join("|", Purchases.PROGRAMS) + " on|off | clear]";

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
      case "price" -> {
        return a.length == 4 || a.length == 5 && a[4].matches("opt-in|opt-out") ? price(gms, a) : USAGE;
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
      case "published" -> {
        if (a.length != 3 || !a[2].matches("on|off")) return USAGE;
        owned.published(a[2].equals("on"));
        return "ok: the app is " + (a[2].equals("on") ? "published" : "not published") + " on Google Play";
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
    return "simulated Play Store (no money moves; " + signatures + ")"
        + (owned.published() ? "" : "; the app is not published") + "; products: "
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

  /**
   * `gms billing price`: a new base plan price for new purchases; with opt-in or opt-out, the plan's subscribers move to
   * it too (a decrease needs neither consent).
   */
  private static String price(Gms gms, String[] a) {
    int slash = a[2].indexOf('/');
    String id = slash < 0 ? a[2] : a[2].substring(0, slash);
    Catalog catalog = Catalog.of(gms);
    BillingSpec.Product product = catalog.all().stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
    if (product == null) return "error: no product " + id;
    BillingSpec.Plan plan = null;
    if (product.price() == null) {
      List<BillingSpec.Plan> plans = product.plans();
      if (slash < 0 && plans.size() == 1) plan = plans.get(0);
      for (BillingSpec.Plan each : plans) if (slash >= 0 && each.id().equals(a[2].substring(slash + 1))) plan = each;
      if (plan == null) {
        return "error: name one of its base plans: "
            + plans.stream().map(each -> id + "/" + each.id()).collect(Collectors.joining(", "));
      }
    } else if (slash >= 0) {
      return "error: " + id + " has no base plans";
    }
    BigDecimal price;
    try {
      price = BillingSpec.price(a[3]);
    } catch (IllegalArgumentException e) {
      return "error: " + e.getMessage();
    }
    boolean migrate = a.length == 5;
    if (migrate && (plan == null || plan.type().equals(Term.PREPAID))) {
      return "error: " + a[2] + " has no subscribers to move";
    }
    Purchases owned = Purchases.of(gms);
    owned.price(plan == null ? id : id + "/" + plan.id(), price.toPlainString());
    String answer = "ok: new purchases of " + a[2] + " cost " + price.toPlainString() + " " + product.currency();
    if (!migrate) return answer;
    int moved = owned.migrate(id, plan.id(), Catalog.micros(price), a[4].equals("opt-out"));
    return answer + "; " + moved + " subscribers move to it";
  }

  /** A subscription's state in `gms billing purchases`, with the date its next change is due by the app's clock. */
  private static String due(Purchases.Purchase p) {
    Term term = p.term();
    if (term == null || p.pending()) return "";
    String line = p.paused() ? " resumes=" + date(term.resumes)
        : " period-end=" + date(term.end) + (term.pause == null ? "" : " pause=" + term.pause);
    line += " price=" + Term.amount(term.price);
    if (term.prepaid()) return line + " prepaid";
    if (term.commitment > 0) line += " commitment=" + term.commitment;
    if (term.change != null) {
      line += " new-price=" + Term.amount(term.change.price()) + "@" + date(term.change.from())
          + (term.change.unconfirmed() ? " unconfirmed" : "");
    }
    return p.stepUp() == null ? line : line + " step-up-due";
  }

  private static String date(long at) {
    return Instant.ofEpochMilli(at).truncatedTo(ChronoUnit.SECONDS).toString();
  }
}
