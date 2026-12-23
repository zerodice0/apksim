package dev.apksim.gms.billing;

import android.icu.text.NumberFormat;
import android.icu.util.Currency;
import dev.apksim.gms.Gms;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The products the simulated Play Store sells: those of --billing (-Dapksim.billing.N) and of `gms billing product
 * add`. The added ones are kept in {@code <slot>.device/gms/billing-products.json}, so a later launch sells them too and
 * --fresh has none; where both name an ID, a launch sells --billing's.
 */
public final class Catalog {
  /** One product; {@code period} is a subscription's ISO 8601 billing period, null for a one-time product. */
  record Product(String id, String type, BigDecimal price, String currency, String title, String description,
      String period) {
    /** The JSON a ProductDetails (and an older client's SkuDetails) is made from. */
    String details() throws JSONException {
      long micros = price.movePointRight(6).longValueExact();
      NumberFormat format = NumberFormat.getCurrencyInstance(Locale.getDefault());
      format.setCurrency(Currency.getInstance(currency));
      String formatted = format.format(price);
      JSONObject json = new JSONObject().put("productId", id).put("type", type).put("title", title).put("name", title)
          .put("description", description).put("price", formatted).put("price_amount_micros", micros)
          .put("price_currency_code", currency);
      JSONObject offer = new JSONObject().put("offerIdToken", "apksim.offer." + id);
      if (period == null) {
        json.put("oneTimePurchaseOfferDetails",
            offer.put("formattedPrice", formatted).put("priceAmountMicros", micros).put("priceCurrencyCode", currency));
      } else {
        // One base plan with one phase that recurs for ever (recurrenceMode 1: INFINITE_RECURRING).
        JSONObject phase = new JSONObject().put("billingPeriod", period).put("formattedPrice", formatted)
            .put("priceAmountMicros", micros).put("priceCurrencyCode", currency).put("recurrenceMode", 1)
            .put("billingCycleCount", 0);
        offer.put("basePlanId", "base").put("offerTags", new JSONArray()).put("pricingPhases", new JSONArray().put(phase));
        json.put("subscriptionPeriod", period).put("subscriptionOfferDetails", new JSONArray().put(offer));
      }
      return json.toString();
    }
  }

  private final Gms gms;
  /** Where the added products are saved; null in a test run, which keeps them in memory. */
  private final Path file;
  /** What is sold: --billing's and the added ones. */
  private final Map<String, Product> products = new LinkedHashMap<>();
  /** The products of `gms billing product add`: what {@link #file} holds. */
  private final Map<String, Product> added = new LinkedHashMap<>();
  /** The saved file did not read: the next save keeps it under another name rather than writing over it. */
  private boolean unread;
  /** --billing's JSON as this launch read it, in order. */
  private final List<String> options = new ArrayList<>();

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
        JSONArray list = json.trim().startsWith("[") ? new JSONArray(json) : new JSONObject(json).getJSONArray("products");
        for (int p = 0; p < list.length(); p++) {
          Product product = product(list.getJSONObject(p));
          products.put(product.id(), product);
        }
      } catch (IOException e) {
        throw new IllegalArgumentException("bad --billing " + option + ": " + e, e);
      } catch (JSONException | IllegalArgumentException e) {
        throw new IllegalArgumentException("bad --billing " + option + ": " + e.getMessage(), e);
      }
    }
  }

  /** The products an earlier launch added. One that --billing also has is sold as --billing says. */
  private void readSaved() {
    try {
      JSONArray list = new JSONObject(Files.readString(file, StandardCharsets.UTF_8)).getJSONArray("products");
      List<Product> saved = new ArrayList<>();
      for (int i = 0; i < list.length(); i++) saved.add(product(list.getJSONObject(i)));
      for (Product product : saved) {
        added.put(product.id(), product);
        products.putIfAbsent(product.id(), product);
      }
    } catch (IOException | JSONException | IllegalArgumentException e) {
      unread = true;
      gms.log("billing", file + " not read, so no added products: " + e.getMessage());
    }
  }

  private static Product product(JSONObject o) throws JSONException {
    String id = o.getString("id");
    return product(id, o.optString("type", "inapp"), o.getString("price"), o.getString("currency"),
        o.optString("title", id), o.optString("description", ""), o.optString("period", "P1M"));
  }

  /** Checked: an IllegalArgumentException says what is wrong. */
  static Product product(String id, String type, String price, String currency, String title, String description,
      String period) {
    // (mcp's `device` tool takes the same IDs.)
    if (!id.matches("[A-Za-z0-9_.]{1,150}")) {
      throw new IllegalArgumentException("a product ID is letters, digits, _ and . (150 at most): " + id);
    }
    if (!type.equals("inapp") && !type.equals("subs")) throw new IllegalArgumentException("type is inapp or subs: " + type);
    if (type.equals("subs") && !period.matches("P([0-9]+[YMWD])+")) {
      throw new IllegalArgumentException("period is an ISO 8601 period like P1M or P1Y: " + period);
    }
    // Play's prices are whole millionths.
    if (!price.matches("[0-9]{1,9}(\\.[0-9]{1,6})?")) {
      throw new IllegalArgumentException("price is a number like 0.99: " + price);
    }
    if (!currency.matches("[A-Z]{3}")) throw new IllegalArgumentException("currency is an ISO 4217 code: " + currency);
    return new Product(id, type, new BigDecimal(price), currency, title, description, type.equals("subs") ? period : null);
  }

  /** `gms billing product add`: sold from now on, in place of one with the same ID, and saved. */
  synchronized void add(Product product) {
    products.put(product.id(), product);
    added.put(product.id(), product);
    save();
  }

  /** False if no product has the ID. One of --billing's is back at the next launch. */
  synchronized boolean remove(String id) {
    if (products.remove(id) == null) return false;
    if (added.remove(id) != null) save();
    return true;
  }

  /** Removes every product, as {@link #remove} does one, and says how many there were. */
  synchronized int clear() {
    int n = products.size();
    products.clear();
    added.clear();
    save();
    return n;
  }

  /** The product of this ID and type, or null. */
  synchronized Product get(String id, String type) {
    Product product = products.get(id);
    return product != null && product.type().equals(type) ? product : null;
  }

  synchronized List<Product> all() {
    return new ArrayList<>(products.values());
  }

  /** Written as purchases are (Purchases.save): renamed into place, an unread file kept under another name. */
  private void save() {
    if (file == null) return;
    try {
      JSONArray list = new JSONArray();
      for (Product p : added.values()) {
        list.put(new JSONObject().put("id", p.id()).put("type", p.type()).put("price", p.price().toPlainString())
            .put("currency", p.currency()).put("title", p.title()).put("description", p.description())
            .putOpt("period", p.period()));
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
