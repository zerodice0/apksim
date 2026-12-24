package dev.apksim;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Period;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the simulated Play Store sells ({@code --billing}, {@code gms billing product add}), with no Android types:
 * {@code apksim serve} and the beam agent run on a plain JVM without the framework and refuse a bad value as the app is
 * added. JSON arrives as maps, lists, strings and numbers; an IllegalArgumentException says what is wrong.
 *
 * <p>A product is {@code {"id", "type", "price", "currency", "title", "description", "period"}}. A subscription may name
 * its base plans instead of one price and period: {@code "basePlans": [{"id", "type", "price", "period", "tags",
 * "gracePeriod", "offers": [{"id", "tags", "eligibility", "phases": [{"price", "period", "cycles"}]}]}]}. A plan's type
 * is auto-renewing (default), prepaid (no offers, no grace period) or installments (monthly, with "commitmentPayments"
 * and "subsequentCommitmentPayments": 0, a month at a time after it, or the same number again).
 */
public final class BillingSpec {
  private BillingSpec() {}

  /** A one-time product has a price; a subscription has base plans (one, "base", in the short form). */
  public record Product(String id, String type, String currency, String title, String description, BigDecimal price,
      List<Plan> plans) {}

  /**
   * A base plan; {@code token} is the offer token of a purchase without an offer. {@code commitment} and
   * {@code subsequent} are an installment plan's payments, else 0.
   */
  public record Plan(String id, String token, String type, BigDecimal price, String period, List<String> tags,
      int graceDays, int commitment, int subsequent, List<Offer> offers) {}

  /** {@code eligibility}: developer, new-subscription, new-app or upgrade:PRODUCT_ID. */
  public record Offer(String id, String token, List<String> tags, String eligibility, List<Phase> phases) {}

  /** A price for {@code cycles} periods before the base plan's own; a price of 0 is a free trial. */
  public record Phase(BigDecimal price, String period, int cycles) {}

  /** {@code --billing}'s whole value: the billing country ("country", or null) and the products. */
  public record Options(String country, List<Product> products) {}

  /** The default grace period: Play Console's own default is per account; its help's examples use 7 days. */
  private static final int GRACE_DAYS = 7;

  /** An array of products, or {@code {"country": "FR", "products": [...]}}. */
  public static Options read(Object json) {
    Object list = json instanceof Map<?, ?> m ? m.get("products") : json;
    if (!(list instanceof List<?> products)) throw bad("an array of products, or {\"products\": [...]}");
    String country = null;
    if (json instanceof Map<?, ?> m && m.containsKey("country")) country = country(text(m.get("country")));
    List<Product> read = new ArrayList<>();
    for (int i = 0; i < products.size(); i++) {
      try {
        read.add(product(object(products.get(i), "a product")));
      } catch (IllegalArgumentException e) {
        throw bad("product " + (i + 1) + ": " + e.getMessage());
      }
    }
    return new Options(country, read);
  }

  /** A price as Play takes one: a number with up to six decimals. */
  public static BigDecimal price(String value) {
    // Play's prices are whole millionths.
    if (!value.matches("[0-9]{1,9}(\\.[0-9]{1,6})?")) throw bad("price is a number like 0.99: " + value);
    return new BigDecimal(value);
  }

  /** A billing country: two capital letters, as ISO 3166-1 alpha-2. */
  public static String country(String code) {
    if (!code.matches("[A-Z]{2}")) throw bad("a country is two capital letters like FR: " + code);
    return code;
  }

  public static Product product(Map<?, ?> p) {
    // (mcp's `device` tool takes the same IDs.)
    String id = required(p, "id");
    if (!id.matches("[A-Za-z0-9_.]{1,150}")) throw bad("a product ID is letters, digits, _ and . (150 at most): " + id);
    String type = optional(p, "type", "inapp");
    if (!type.equals("inapp") && !type.equals("subs")) throw bad("type is inapp or subs: " + type);
    String title = optional(p, "title", id);
    String description = optional(p, "description", "");
    String currency = required(p, "currency");
    if (!currency.matches("[A-Z]{3}")) throw bad("currency is an ISO 4217 code: " + currency);
    Object plans = p.get("basePlans");
    if (type.equals("inapp")) {
      if (plans != null) throw bad("basePlans are a subscription's");
      return new Product(id, type, currency, title, description, price(required(p, "price")), List.of());
    }
    if (plans == null) {
      BigDecimal price = price(required(p, "price"));
      String period = period(optional(p, "period", "P1M"));
      return new Product(id, type, currency, title, description, null, List.of(new Plan("base", "apksim.offer." + id,
          "auto-renewing", price, period, List.of(), GRACE_DAYS, 0, 0, List.of())));
    }
    if (p.containsKey("price") || p.containsKey("period")) throw bad("with basePlans, price and period are each plan's");
    List<Plan> read = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (Object each : list(plans, "basePlans")) {
      Plan plan = plan(id, object(each, "a base plan"));
      if (!ids.add(plan.id())) throw bad("two base plans " + plan.id());
      read.add(plan);
    }
    if (read.isEmpty()) throw bad("basePlans is empty");
    return new Product(id, type, currency, title, description, null, List.copyOf(read));
  }

  private static Plan plan(String product, Map<?, ?> p) {
    String id = planId(required(p, "id"), "base plan");
    try {
      String token = "apksim.offer." + product + "." + id;
      String type = optional(p, "type", "auto-renewing");
      if (!type.matches("auto-renewing|prepaid|installments")) {
        throw bad("type is auto-renewing, prepaid or installments: " + type);
      }
      if (type.equals("prepaid") && (p.containsKey("offers") || p.containsKey("gracePeriod"))) {
        // Play Console offers are for auto-renewing plans, and nothing is charged again.
        throw bad("a prepaid plan has no offers and no gracePeriod");
      }
      String period = period(required(p, "period"));
      int commitment = 0;
      int subsequent = 0;
      if (type.equals("installments")) {
        if (!period.equals("P1M")) throw bad("installments are paid monthly: period is P1M");
        commitment = payments(required(p, "commitmentPayments"), "commitmentPayments", 1);
        subsequent = payments(optional(p, "subsequentCommitmentPayments", "0"), "subsequentCommitmentPayments", 0);
        if (subsequent != 0 && subsequent != commitment) {
          throw bad("subsequentCommitmentPayments is 0 or commitmentPayments");
        }
      } else if (p.containsKey("commitmentPayments") || p.containsKey("subsequentCommitmentPayments")) {
        throw bad("commitment payments are an installments plan's");
      }
      List<Offer> offers = new ArrayList<>();
      Set<String> ids = new HashSet<>();
      for (Object each : list(p.get("offers"), "offers")) {
        Offer offer = offer(token, object(each, "an offer"));
        if (!ids.add(offer.id())) throw bad("two offers " + offer.id());
        offers.add(offer);
      }
      return new Plan(id, token, type, price(required(p, "price")), period, tags(p), grace(p), commitment, subsequent,
          List.copyOf(offers));
    } catch (IllegalArgumentException e) {
      throw bad("base plan " + id + ": " + e.getMessage());
    }
  }

  private static int payments(String value, String name, int least) {
    if (!value.matches("[0-9]{1,2}") || Integer.parseInt(value) < least) {
      throw bad(name + " is " + least + " to 99: " + value);
    }
    return Integer.parseInt(value);
  }

  private static Offer offer(String plan, Map<?, ?> o) {
    String id = planId(required(o, "id"), "offer");
    String eligibility = optional(o, "eligibility", "developer");
    if (!eligibility.matches("developer|new-subscription|new-app|upgrade:[A-Za-z0-9_.]{1,150}")) {
      throw bad("offer " + id + ": eligibility is developer, new-subscription, new-app or upgrade:PRODUCT_ID: " + eligibility);
    }
    List<Phase> phases = new ArrayList<>();
    for (Object each : list(o.get("phases"), "phases")) {
      Map<?, ?> phase = object(each, "a phase");
      String cycles = optional(phase, "cycles", "1");
      if (!cycles.matches("[1-9]|[1-4][0-9]|5[0-2]")) throw bad("offer " + id + ": cycles is 1 to 52: " + cycles);
      phases.add(new Phase(price(required(phase, "price")), period(required(phase, "period")), Integer.parseInt(cycles)));
    }
    if (phases.isEmpty()) throw bad("offer " + id + ": no phases");
    return new Offer(id, plan + "." + id, tags(o), eligibility, List.copyOf(phases));
  }

  /** Base plan and offer IDs, as Play Console takes them. */
  private static String planId(String id, String what) {
    if (!id.matches("[a-z0-9][a-z0-9-]{0,62}")) throw bad("a " + what + " ID is a-z, 0-9 and - (63 at most): " + id);
    return id;
  }

  private static List<String> tags(Map<?, ?> from) {
    List<String> tags = new ArrayList<>();
    for (Object each : list(from.get("tags"), "tags")) {
      String tag = text(each);
      if (tag.isEmpty() || tag.length() > 20) throw bad("a tag is 1 to 20 characters: " + tag);
      tags.add(tag);
    }
    return List.copyOf(tags);
  }

  private static int grace(Map<?, ?> plan) {
    String value = optional(plan, "gracePeriod", "P" + GRACE_DAYS + "D");
    try {
      Period period = Period.parse(value);
      if (period.getYears() == 0 && period.getMonths() == 0 && period.getDays() >= 0 && period.getDays() <= 30) {
        // Without one, Play still retries for a day before account hold (a silent grace period).
        return Math.max(1, period.getDays());
      }
    } catch (DateTimeException e) {
      // said below
    }
    throw bad("gracePeriod is P0D to P30D: " + value);
  }

  private static String period(String value) {
    // (Four parts at most, Y M W D: Java's matcher recurses once for each repetition of a group.)
    if (value.matches("P([0-9]{1,3}[YMWD]){1,4}")) {
      try {
        if (!Period.parse(value).isZero()) return value;
      } catch (DateTimeException e) {
        // said below
      }
    }
    throw bad("period is an ISO 8601 period like P1M or P1Y: " + value);
  }

  private static String required(Map<?, ?> from, String name) {
    Object v = from.get(name);
    if (v == null) throw bad("no " + name);
    return text(v);
  }

  private static String optional(Map<?, ?> from, String name, String fallback) {
    return from.containsKey(name) ? text(from.get(name)) : fallback;
  }

  /** A value's text: a number as its digits (0.99, not 9.9E-1). */
  private static String text(Object v) {
    return v instanceof Double d && Double.isFinite(d) ? BigDecimal.valueOf(d).stripTrailingZeros().toPlainString()
        : String.valueOf(v);
  }

  private static Map<?, ?> object(Object v, String what) {
    if (v instanceof Map<?, ?> m) return m;
    throw bad(what + " is not an object");
  }

  private static List<?> list(Object v, String name) {
    if (v == null) return List.of();
    if (v instanceof List<?> l) return l;
    throw bad(name + " is not an array");
  }

  /** The reason, with the value it quotes cut short: an answer and a log line show it. */
  private static IllegalArgumentException bad(String why) {
    return new IllegalArgumentException(why.length() > 200 ? why.substring(0, 200) + "..." : why);
  }
}
