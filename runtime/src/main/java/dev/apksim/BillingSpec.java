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
 * its base plans instead of one price and period: {@code "basePlans": [{"id", "price", "period", "tags",
 * "gracePeriod", "offers": [{"id", "tags", "eligibility", "phases": [{"price", "period", "cycles"}]}]}]}.
 */
public final class BillingSpec {
  private BillingSpec() {}

  /** A one-time product has a price; a subscription has base plans (one, "base", in the short form). */
  public record Product(String id, String type, String currency, String title, String description, BigDecimal price,
      List<Plan> plans) {}

  /** A base plan; {@code token} is the offer token of a purchase without an offer. */
  public record Plan(String id, String token, BigDecimal price, String period, List<String> tags, int graceDays,
      List<Offer> offers) {}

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
      return new Product(id, type, currency, title, description, null,
          List.of(new Plan("base", "apksim.offer." + id, price, period, List.of(), GRACE_DAYS, List.of())));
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
      List<Offer> offers = new ArrayList<>();
      Set<String> ids = new HashSet<>();
      for (Object each : list(p.get("offers"), "offers")) {
        Offer offer = offer(token, object(each, "an offer"));
        if (!ids.add(offer.id())) throw bad("two offers " + offer.id());
        offers.add(offer);
      }
      return new Plan(id, token, price(required(p, "price")), period(required(p, "period")), tags(p), grace(p),
          List.copyOf(offers));
    } catch (IllegalArgumentException e) {
      throw bad("base plan " + id + ": " + e.getMessage());
    }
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
    if (value.matches("P([0-9]{1,3}[YMWD])+")) {
      try {
        if (!Period.parse(value).isZero()) return value;
      } catch (DateTimeException e) {
        // said below
      }
    }
    throw bad("period is an ISO 8601 period like P1M or P1Y: " + value);
  }

  private static BigDecimal price(String value) {
    // Play's prices are whole millionths.
    if (!value.matches("[0-9]{1,9}(\\.[0-9]{1,6})?")) throw bad("price is a number like 0.99: " + value);
    return new BigDecimal(value);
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

  private static IllegalArgumentException bad(String why) {
    return new IllegalArgumentException(why);
  }
}
