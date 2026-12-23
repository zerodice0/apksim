package dev.apksim.gms.billing;

import android.icu.text.NumberFormat;
import android.icu.util.Currency;
import dev.apksim.gms.Gms;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * add`. Held in memory only: what a run sells is what that launch was given.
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

  private final Map<String, Product> products = new LinkedHashMap<>();

  private Catalog() {}

  /**
   * Reads --billing at launch (InstallState). An IllegalArgumentException says which one does not load and why: a bad
   * launch option, so nothing of it is sold.
   */
  public static void readOptions(Gms gms) {
    of(gms);
  }

  static Catalog of(Gms gms) {
    return gms.state(Catalog.class, Catalog::load);
  }

  private static Catalog load() {
    Catalog catalog = new Catalog();
    String option;
    for (int i = 0; (option = System.getProperty("apksim.billing." + i)) != null; i++) {
      try {
        String json = option.startsWith("{") || option.startsWith("[") ? option : Files.readString(Path.of(option));
        JSONArray list = json.trim().startsWith("[") ? new JSONArray(json) : new JSONObject(json).getJSONArray("products");
        for (int p = 0; p < list.length(); p++) catalog.put(product(list.getJSONObject(p)));
      } catch (IOException e) {
        throw new IllegalArgumentException("bad --billing " + option + ": " + e, e);
      } catch (JSONException | IllegalArgumentException e) {
        throw new IllegalArgumentException("bad --billing " + option + ": " + e.getMessage(), e);
      }
    }
    return catalog;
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

  synchronized void put(Product product) {
    products.put(product.id(), product);
  }

  synchronized boolean remove(String id) {
    return products.remove(id) != null;
  }

  /** The product of this ID and type, or null. */
  synchronized Product get(String id, String type) {
    Product product = products.get(id);
    return product != null && product.type().equals(type) ? product : null;
  }

  synchronized List<Product> all() {
    return new ArrayList<>(products.values());
  }
}
