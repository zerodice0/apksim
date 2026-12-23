package dev.apksim;

/**
 * What a product of the simulated Play Store ({@code --billing}, {@code gms billing product add}) must be, with no
 * Android types: {@code apksim serve} and the beam agent run on a plain JVM without the framework and refuse a bad one as
 * the app is added.
 */
public final class BillingSpec {
  private BillingSpec() {}

  /** Why a product cannot be sold, or null. {@code period} counts for a subscription alone. */
  public static String refusal(String id, String type, String price, String currency, String period) {
    // (mcp's `device` tool takes the same IDs.)
    if (id == null) return "no id";
    if (!id.matches("[A-Za-z0-9_.]{1,150}")) return "a product ID is letters, digits, _ and . (150 at most): " + id;
    if (!type.equals("inapp") && !type.equals("subs")) return "type is inapp or subs: " + type;
    if (type.equals("subs") && !period.matches("P([0-9]+[YMWD])+")) return "period is an ISO 8601 period like P1M or P1Y: " + period;
    // Play's prices are whole millionths.
    if (price == null) return "no price";
    if (!price.matches("[0-9]{1,9}(\\.[0-9]{1,6})?")) return "price is a number like 0.99: " + price;
    if (currency == null) return "no currency";
    if (!currency.matches("[A-Z]{3}")) return "currency is an ISO 4217 code: " + currency;
    return null;
  }
}
