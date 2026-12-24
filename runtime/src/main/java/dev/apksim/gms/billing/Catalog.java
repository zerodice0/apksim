package dev.apksim.gms.billing;

import android.icu.text.NumberFormat;
import android.icu.util.Currency;
import dev.apksim.BillingSpec;
import dev.apksim.BillingSpec.Offer;
import dev.apksim.BillingSpec.Plan;
import dev.apksim.BillingSpec.Product;
import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The products the simulated Play Store sells: those of --billing (-Dapksim.billing.N) and of `gms billing product
 * add`. The added ones are kept in {@code <slot>.device/gms/billing-products.json}, so a later launch sells them too and
 * --fresh has none; where both name an ID, a launch sells --billing's.
 */
public final class Catalog implements RestartState.Holder {
  /** A subscription's base plan and the offer on it a purchase takes; null for none. */
  record Choice(Plan plan, Offer offer) {}

  /** Where Play sells installment plans (Play Console help "Understanding subscriptions"). */
  private static final List<String> INSTALLMENT_COUNTRIES = List.of("BR", "FR", "IT", "ES");

  private final Gms gms;
  /** Where the added products are saved; null in a test run, which keeps them in memory. */
  private final Path file;
  /** What is sold: --billing's and the added ones. */
  private final Map<String, Product> products = new LinkedHashMap<>();
  /** The products of `gms billing product add`: what {@link #file} holds. */
  private final Map<String, Product> added = new LinkedHashMap<>();
  /** The IDs `gms billing product` commands added or removed at this launch: what differs from --billing's. */
  private final Set<String> commanded = new LinkedHashSet<>();
  /** The saved file did not read: the next save keeps it under another name rather than writing over it. */
  private boolean unread;
  /** --billing's JSON as this launch read it, in order. */
  private final List<String> options = new ArrayList<>();
  /** --billing's "country" (the last that names one), or null. */
  private String country;

  private Catalog(Gms gms) {
    this.gms = gms;
    readBillingOptions();
    Path dir = gms.dir();
    file = dir == null ? null : dir.resolve("billing-products.json");
    if (file != null && Files.exists(file)) readSaved();
  }

  /**
   * Reads --billing and --billing-key at launch (InstallState). An IllegalArgumentException says which one does not load
   * and why: a bad launch option, so nothing of it is used.
   */
  public static void readOptions(Gms gms) {
    of(gms);
    PurchaseKey.of(gms);
  }

  /** For a flight recording: what the files held at launch, whatever they hold now. */
  public static List<String> options(Gms gms) {
    return of(gms).options;
  }

  static Catalog of(Gms gms) {
    return gms.state(Catalog.class, () -> new Catalog(gms));
  }

  private void readBillingOptions() {
    String option;
    for (int i = 0; (option = System.getProperty("apksim.billing." + i)) != null; i++) {
      try {
        String json = option.startsWith("{") || option.startsWith("[") ? option : Files.readString(Path.of(option));
        options.add(json);
        Object value = json.trim().startsWith("[") ? plain(new JSONArray(json)) : plain(new JSONObject(json));
        BillingSpec.Options read = BillingSpec.read(value);
        for (Product product : read.products()) products.put(product.id(), product);
        if (read.country() != null) country = read.country();
      } catch (IOException e) {
        throw bad(option, e.toString(), e);
      } catch (JSONException | IllegalArgumentException e) {
        throw bad(option, e.getMessage(), e);
      }
    }
  }

  /** org.json's values as the maps and lists BillingSpec reads. */
  private static Object plain(Object value) throws JSONException {
    if (value instanceof JSONObject object) {
      Map<String, Object> map = new LinkedHashMap<>();
      for (Iterator<String> keys = object.keys(); keys.hasNext();) {
        String key = keys.next();
        map.put(key, plain(object.get(key)));
      }
      return map;
    }
    if (value instanceof JSONArray array) {
      List<Object> list = new ArrayList<>();
      for (int i = 0; i < array.length(); i++) list.add(plain(array.get(i)));
      return list;
    }
    return value;
  }

  /** The products an earlier launch added. One that --billing also has is sold as --billing says. */
  private void readSaved() {
    try {
      Object value = plain(new JSONObject(Files.readString(file, StandardCharsets.UTF_8)));
      for (Product product : BillingSpec.read(value).products()) {
        added.put(product.id(), product);
        products.putIfAbsent(product.id(), product);
      }
    } catch (IOException | JSONException | IllegalArgumentException e) {
      unread = true;
      gms.log("billing", file + " not read, so no added products: " + e.getMessage());
    }
  }

  /** The reason first, the value cut short after it: a tab's log line and its end message show only the start. */
  private static IllegalArgumentException bad(String option, String why, Exception cause) {
    String value = option.length() > 80 ? option.substring(0, 80) + "..." : option;
    return new IllegalArgumentException("bad --billing: " + why + " (in " + value + ")", cause);
  }

  /** `gms billing product add`'s product. Checked: an IllegalArgumentException says what is wrong. */
  static Product product(String id, String type, String price, String currency, String title) {
    return BillingSpec.product(Map.of("id", id, "type", type, "price", price, "currency", currency, "title", title));
  }

  /** --billing's country, or null. */
  String country() {
    return country;
  }

  /** `gms billing product add`: sold from now on, in place of one with the same ID, and saved. */
  synchronized void add(Product product) {
    // Its price is the new one, whatever `gms billing price` set for the ID before.
    Purchases.of(gms).forgetPrices(product.id());
    products.put(product.id(), product);
    added.put(product.id(), product);
    commanded.add(product.id());
    save();
  }

  /** False if no product has the ID. One of --billing's is back at the next launch. */
  synchronized boolean remove(String id) {
    Purchases.of(gms).forgetPrices(id);
    if (products.remove(id) == null) return false;
    commanded.add(id);
    if (added.remove(id) != null) save();
    return true;
  }

  /** Removes every product, as {@link #remove} does one, and says how many there were. */
  synchronized int clear() {
    int n = products.size();
    for (String id : products.keySet()) Purchases.of(gms).forgetPrices(id);
    commanded.addAll(products.keySet());
    products.clear();
    added.clear();
    save();
    return n;
  }

  /**
   * A restart reads --billing again, which would undo a removal or a replacement of one of its products. Adding a product
   * again forgets its `gms billing price` prices, so those are set again after it.
   */
  @Override
  public synchronized List<String> restartCommands() {
    List<String> commands = new ArrayList<>();
    for (String id : commanded) {
      Product p = products.get(id);
      if (p == null) {
        commands.add("gms billing product remove " + id);
        continue;
      }
      // (A subscription the command added has one base plan, with its price.)
      BigDecimal price = p.price() != null ? p.price() : p.plans().get(0).price();
      commands.add("gms billing product add " + id + " " + p.type() + " " + price.toPlainString() + " " + p.currency()
          + " " + p.title());
      Purchases owned = Purchases.of(gms);
      String set = owned.price(id);
      if (set != null) commands.add("gms billing price " + id + " " + set);
      for (Plan plan : p.plans()) {
        set = owned.price(id + "/" + plan.id());
        if (set != null) commands.add("gms billing price " + id + "/" + plan.id() + " " + set);
      }
    }
    return commands;
  }

  /** The product of this ID and type at today's price, or null. */
  synchronized Product get(String id, String type) {
    Product product = products.get(id);
    return product != null && product.type().equals(type) ? priced(product) : null;
  }

  synchronized List<Product> all() {
    List<Product> all = new ArrayList<>();
    for (Product product : products.values()) all.add(priced(product));
    return all;
  }

  /** The product with the prices `gms billing price` set. */
  private Product priced(Product product) {
    Purchases owned = Purchases.of(gms);
    String price = owned.price(product.id());
    List<Plan> plans = new ArrayList<>(product.plans());
    boolean changed = price != null && product.price() != null;
    for (int i = 0; i < plans.size(); i++) {
      Plan plan = plans.get(i);
      String set = owned.price(product.id() + "/" + plan.id());
      if (set == null) continue;
      plans.set(i, new Plan(plan.id(), plan.token(), plan.type(), BillingSpec.price(set), plan.period(), plan.tags(),
          plan.graceDays(), plan.commitment(), plan.subsequent(), plan.offers()));
      changed = true;
    }
    if (!changed) return product;
    return new Product(product.id(), product.type(), product.currency(), product.title(), product.description(),
        product.price() == null ? null : BillingSpec.price(price), plans);
  }

  /** The base plans sold in the billing country: installment plans only where Play sells them. */
  static List<Plan> plans(Product product, String country) {
    return product.plans().stream()
        .filter(plan -> !plan.type().equals("installments") || INSTALLMENT_COUNTRIES.contains(country)).toList();
  }

  /**
   * The plan and offer an offer token names among those sold in {@code country}; with no token (a client before offers),
   * the first base plan. Null for a token no plan or eligible offer has.
   */
  static Choice choose(Product product, String token, Predicate<Offer> eligible, String country) {
    for (Plan plan : plans(product, country)) {
      if (token == null || plan.token().equals(token)) return new Choice(plan, null);
      for (Offer offer : plan.offers()) {
        if (offer.token().equals(token) && eligible.test(offer)) return new Choice(plan, offer);
      }
    }
    return null;
  }

  /**
   * The JSON a ProductDetails (and an older client's SkuDetails) is made from: of a subscription, each base plan's
   * eligible offers and then the plan itself, of the plans sold in {@code country}. The flat price and period, which
   * older clients read, are the first of those plans'. Null for a subscription with no plan sold there.
   */
  static String details(Product product, Predicate<Offer> eligible, String country) throws JSONException {
    List<Plan> plans = plans(product, country);
    if (product.price() == null && plans.isEmpty()) return null;
    BigDecimal price = product.price() != null ? product.price() : plans.get(0).price();
    String currency = product.currency();
    JSONObject json = new JSONObject().put("productId", product.id()).put("type", product.type())
        .put("title", product.title()).put("name", product.title()).put("description", product.description())
        .put("price", formatted(price, currency)).put("price_amount_micros", micros(price))
        .put("price_currency_code", currency);
    if (product.price() != null) {
      json.put("oneTimePurchaseOfferDetails", new JSONObject().put("offerIdToken", "apksim.offer." + product.id())
          .put("formattedPrice", formatted(price, currency)).put("priceAmountMicros", micros(price))
          .put("priceCurrencyCode", currency));
      return json.toString();
    }
    JSONArray offers = new JSONArray();
    for (Plan plan : plans) {
      // The plan's own phase recurs for ever (recurrenceMode 1: INFINITE_RECURRING); a prepaid one is paid once (3).
      JSONObject own = phase(plan.price(), currency, plan.period(), plan.type().equals("prepaid") ? 3 : 1, 0);
      for (Offer offer : plan.offers()) {
        if (!eligible.test(offer)) continue;
        JSONArray phases = new JSONArray();
        // Each phase before it for its number of periods (2: FINITE_RECURRING).
        for (BillingSpec.Phase each : offer.phases()) {
          phases.put(phase(each.price(), currency, each.period(), 2, each.cycles()));
        }
        phases.put(own);
        List<String> tags = new ArrayList<>(plan.tags());
        tags.addAll(offer.tags());
        offers.put(offer(plan, offer.token(), tags, phases).put("offerId", offer.id()));
      }
      offers.put(offer(plan, plan.token(), plan.tags(), new JSONArray().put(own)));
    }
    return json.put("subscriptionPeriod", plans.get(0).period()).put("subscriptionOfferDetails", offers).toString();
  }

  private static JSONObject offer(Plan plan, String token, List<String> tags, JSONArray phases) throws JSONException {
    JSONObject offer = new JSONObject().put("offerIdToken", token).put("basePlanId", plan.id())
        .put("offerTags", new JSONArray(tags)).put("pricingPhases", phases);
    if (plan.type().equals("installments")) {
      offer.put("installmentPlanDetails", new JSONObject().put("commitmentPaymentsCount", plan.commitment())
          .put("subsequentCommitmentPaymentsCount", plan.subsequent()));
    }
    return offer;
  }

  private static JSONObject phase(BigDecimal price, String currency, String period, int recurrence, int cycles)
      throws JSONException {
    return new JSONObject().put("billingPeriod", period)
        .put("formattedPrice", price.signum() == 0 ? "Free" : formatted(price, currency))
        .put("priceAmountMicros", micros(price)).put("priceCurrencyCode", currency).put("recurrenceMode", recurrence)
        .put("billingCycleCount", cycles);
  }

  static long micros(BigDecimal price) {
    return price.movePointRight(6).longValueExact();
  }

  static String formatted(BigDecimal price, String currency) {
    NumberFormat format = NumberFormat.getCurrencyInstance(Locale.getDefault());
    format.setCurrency(Currency.getInstance(currency));
    return format.format(price);
  }

  /** Written as purchases are (Purchases.save): renamed into place, an unread file kept under another name. */
  private void save() {
    if (file == null) return;
    try {
      JSONArray list = new JSONArray();
      // (Added ones have a single price: a subscription's is its one base plan's.)
      for (Product p : added.values()) {
        Plan plan = p.price() == null ? p.plans().get(0) : null;
        list.put(new JSONObject().put("id", p.id()).put("type", p.type())
            .put("price", (plan == null ? p.price() : plan.price()).toPlainString())
            .put("currency", p.currency()).put("title", p.title()).put("description", p.description())
            .putOpt("period", plan == null ? null : plan.period()));
      }
      if (unread) {
        Path kept = file.resolveSibling(file.getFileName() + ".bad-" + System.currentTimeMillis());
        Files.move(file, kept);
        unread = false;
        gms.log("billing", "the unread products file is kept as " + kept);
      }
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(tmp, new JSONObject().put("products", list).toString(), StandardCharsets.UTF_8);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | JSONException e) {
      gms.log("billing", "added products not saved: " + e.getMessage());
    }
  }
}
