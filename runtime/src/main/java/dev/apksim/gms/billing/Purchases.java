package dev.apksim.gms.billing;

import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the simulated account owns and has bought, the alternative billing and offer programs its app is in, and the
 * outcome the next purchase has. All but the outcome is kept in {@code <slot>.device/gms/billing.json} (written at each
 * change; in memory only in a test run), so a later launch restores it and --fresh has none. Numbers are counted in that
 * file, so the same purchases made in the same order have the same order IDs and tokens.
 */
final class Purchases implements RestartState.Holder {
  /** purchaseState in a purchase's JSON: what Play writes, and what Purchase.getPurchaseState reads as PENDING. */
  private static final int PURCHASED = 0;
  private static final int PENDING = 4;

  /** The programs' names in `gms billing enroll`. */
  static final String ALTERNATIVE_ONLY = "alternative-billing-only";
  static final String USER_CHOICE = "user-choice-billing";
  static final String EXTERNAL_OFFER = "external-offer";
  static final String CONTENT_LINK = "external-content-link";
  static final List<String> PROGRAMS = List.of(ALTERNATIVE_ONLY, USER_CHOICE, EXTERNAL_OFFER, CONTENT_LINK);

  /** A subscription whose renewal payment was declined: still served (grace period), or withheld (account hold). */
  static final String GRACE = "grace";
  static final String HOLD = "hold";

  /**
   * One purchase; {@code number} is its place in the slot's count. {@code replaces}: of a pending subscription change,
   * the token of the subscription it takes the place of once paid; else null. {@code payment}: {@link #GRACE} or
   * {@link #HOLD} while a subscription's payment is declined; else null.
   */
  record Purchase(int number, String productId, String type, String token, long time, boolean pending,
      boolean acknowledged, String accountId, String profileId, String replaces, String payment) {
    Purchase withState(boolean pending, boolean acknowledged) {
      return new Purchase(number, productId, type, token, time, pending, acknowledged, accountId, profileId,
          pending ? replaces : null, payment);
    }

    Purchase withPayment(String payment) {
      return new Purchase(number, productId, type, token, time, pending, acknowledged, accountId, profileId, replaces,
          payment);
    }

    /** A PurchaseHistoryRecord's JSON, as old libraries' purchase history answers it. */
    String history() throws JSONException {
      return new JSONObject().put("productId", productId).put("purchaseTime", time).put("purchaseToken", token)
          .put("quantity", 1).toString();
    }

    /**
     * The INAPP_PURCHASE_DATA a Purchase is made from. A pending one has no order ID yet, as on a device.
     * {@code update}: the pending change of this subscription, or null.
     */
    String data(String packageName, Purchase update) throws JSONException {
      JSONObject json = new JSONObject();
      if (!pending) json.put("orderId", String.format(java.util.Locale.ROOT, "GPA.3300-0000-0000-%05d", number));
      json.put("packageName", packageName).put("productId", productId).put("purchaseTime", time)
          .put("purchaseState", pending ? PENDING : PURCHASED).put("purchaseToken", token).put("quantity", 1)
          .put("acknowledged", acknowledged);
      if (type.equals("subs")) json.put("autoRenewing", true);
      if (HOLD.equals(payment)) json.put("suspended", true);
      if (accountId != null) json.put("obfuscatedAccountId", accountId);
      if (profileId != null) json.put("obfuscatedProfileId", profileId);
      if (update != null) {
        json.put("pendingPurchaseUpdate",
            new JSONObject().put("productIds", new JSONArray().put(update.productId)).put("purchaseToken", update.token));
      }
      return json.toString();
    }
  }

  private final Gms gms;
  private final Path file;
  private final List<Purchase> owned = new ArrayList<>();
  /** The last paid purchase of each product, kept when it is consumed or refunded. */
  private final Map<String, Purchase> history = new LinkedHashMap<>();
  /** The programs of `gms billing enroll`: none is the default, so every program's calls are refused. */
  private final Set<String> enrolled = new LinkedHashSet<>();
  /** The alternative billing only information dialog was accepted: it is not shown again. */
  private boolean informed;
  private int count;
  /** How many external transaction tokens were made. */
  private int external;
  private String next = "ok";
  /** The saved file did not read: the next save keeps it under another name rather than writing over it. */
  private boolean unread;

  private Purchases(Gms gms) {
    this.gms = gms;
    Path dir = gms.dir();
    file = dir == null ? null : dir.resolve("billing.json");
    if (file == null || !Files.exists(file)) return;
    try {
      JSONObject saved = new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
      int savedCount = saved.getInt("count");
      List<Purchase> read = read(saved.getJSONArray("purchases"));
      // A file of before the history was kept has what is owned as its history.
      JSONArray past = saved.optJSONArray("history");
      List<Purchase> bought = past == null ? read : read(past);
      JSONArray programs = saved.optJSONArray("enrolled");
      for (int i = 0; programs != null && i < programs.length(); i++) enrolled.add(programs.getString(i));
      informed = saved.optBoolean("informed");
      external = saved.optInt("external");
      count = savedCount;
      owned.addAll(read);
      for (Purchase purchase : bought) if (!purchase.pending()) history.put(purchase.productId(), purchase);
    } catch (IOException | JSONException e) {
      unread = true;
      gms.log("billing", file + " not read, so no purchases: " + e.getMessage());
    }
  }

  private static List<Purchase> read(JSONArray list) throws JSONException {
    List<Purchase> read = new ArrayList<>();
    for (int i = 0; i < list.length(); i++) {
      JSONObject o = list.getJSONObject(i);
      read.add(new Purchase(o.getInt("number"), o.getString("productId"), o.getString("type"), o.getString("token"),
          o.getLong("time"), o.getBoolean("pending"), o.getBoolean("acknowledged"), string(o, "accountId"),
          string(o, "profileId"), string(o, "replaces"), string(o, "payment")));
    }
    return read;
  }

  private static String string(JSONObject o, String name) throws JSONException {
    return o.has(name) ? o.getString(name) : null;
  }

  static Purchases of(Gms gms) {
    return gms.state(Purchases.class, () -> new Purchases(gms));
  }

  /** The outcome of the next purchase: "ok", "cancel", "pending" or "error CODE". */
  synchronized String next() {
    return next;
  }

  synchronized void next(String outcome) {
    next = outcome;
  }

  @Override
  public synchronized List<String> restartCommands() {
    return next.equals("ok") ? List.of() : List.of("gms billing next " + next);
  }

  /** The outcome a purchase screen is to have: the one set for it, once; then "ok" again. */
  synchronized String takeNext() {
    String outcome = next;
    next = "ok";
    return outcome;
  }

  synchronized List<Purchase> all() {
    return new ArrayList<>(owned);
  }

  /** The last paid purchase of each product, consumed and refunded ones too. */
  synchronized List<Purchase> history() {
    return new ArrayList<>(history.values());
  }

  /** The first subscription whose payment is declined, or null. */
  synchronized Purchase declined() {
    for (Purchase purchase : owned) if (purchase.payment() != null) return purchase;
    return null;
  }

  /** Sets (or, with null, settles) a paid subscription's payment problem. False if no paid subscription has the token. */
  synchronized boolean payment(String token, String payment) {
    Purchase purchase = byToken(token);
    if (purchase == null || purchase.pending() || !purchase.type().equals("subs")) return false;
    update(purchase.withPayment(payment));
    return true;
  }

  synchronized boolean enrolled(String program) {
    return enrolled.contains(program);
  }

  synchronized List<String> programs() {
    return new ArrayList<>(enrolled);
  }

  synchronized void enroll(String program, boolean on) {
    if (on ? enrolled.add(program) : enrolled.remove(program)) {
      if (!on && program.equals(ALTERNATIVE_ONLY)) informed = false;
      save();
    }
  }

  synchronized boolean informed() {
    return informed;
  }

  synchronized void inform() {
    informed = true;
    save();
  }

  /** A new external transaction token: what an app reports a sale outside Play with. Google knows none of them. */
  synchronized String externalToken() {
    int number = ++external;
    save();
    return "apksim-external." + number + "." + hash("external", number);
  }

  synchronized Purchase byToken(String token) {
    for (Purchase purchase : owned) if (purchase.token().equals(token)) return purchase;
    return null;
  }

  synchronized boolean owns(String productId) {
    for (Purchase purchase : owned) if (purchase.productId().equals(productId)) return true;
    return false;
  }

  /**
   * A new purchase, in place of {@code replaced} (a subscription's old token, or null): at once if it is paid; while it
   * is pending the old one stays, until {@link #complete}.
   */
  synchronized Purchase buy(String productId, String type, boolean pending, String accountId, String profileId,
      String replaced) {
    int number = ++count;
    if (!pending) owned.removeIf(p -> p.token().equals(replaced));
    Purchase purchase = new Purchase(number, productId, type, "apksim." + number + "." + hash(productId, number),
        SimClock.currentTimeMillis(), pending, false, accountId, profileId, pending ? replaced : null, null);
    owned.add(purchase);
    if (!pending) history.put(productId, purchase);
    save();
    return purchase;
  }

  /** The pending change of the subscription with this token, or null. */
  synchronized Purchase updateOf(String token) {
    for (Purchase purchase : owned) if (token.equals(purchase.replaces())) return purchase;
    return null;
  }

  /** A pending purchase is paid, and the subscription it replaces goes. Null if no pending purchase has the token. */
  synchronized Purchase complete(String token) {
    Purchase pending = byToken(token);
    if (pending == null || !pending.pending()) return null;
    Purchase paid = pending.withState(false, false);
    owned.replaceAll(p -> p == pending ? paid : p);
    owned.removeIf(p -> p.token().equals(pending.replaces()));
    history.put(paid.productId(), paid);
    save();
    return paid;
  }

  /** Puts the changed purchase where the one with its token is. */
  synchronized void update(Purchase purchase) {
    owned.replaceAll(p -> p.token().equals(purchase.token()) ? purchase : p);
    history.replaceAll((id, p) -> p.token().equals(purchase.token()) ? purchase : p);
    save();
  }

  /** Consumed or refunded. False if no purchase has the token. */
  synchronized boolean remove(String token) {
    if (!owned.removeIf(p -> p.token().equals(token))) return false;
    save();
    return true;
  }

  /** Purchases, their history and the next outcome; the programs stay. */
  synchronized int clear() {
    int n = owned.size();
    owned.clear();
    history.clear();
    informed = false;
    next = "ok";
    save();
    return n;
  }

  private String hash(String productId, int number) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest((gms.app().getPackageName() + "\n" + productId + "\n" + number).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 12);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static JSONArray write(Collection<Purchase> purchases) throws JSONException {
    JSONArray list = new JSONArray();
    for (Purchase p : purchases) {
      list.put(new JSONObject().put("number", p.number()).put("productId", p.productId()).put("type", p.type())
          .put("token", p.token()).put("time", p.time()).put("pending", p.pending())
          .put("acknowledged", p.acknowledged()).putOpt("accountId", p.accountId()).putOpt("profileId", p.profileId())
          .putOpt("replaces", p.replaces()).putOpt("payment", p.payment()));
    }
    return list;
  }

  private void save() {
    if (file == null) return;
    try {
      JSONObject saved = new JSONObject().put("count", count).put("purchases", write(owned))
          .put("history", write(history.values())).put("enrolled", new JSONArray(enrolled)).put("informed", informed)
          .put("external", external);
      if (unread) {
        Path kept = file.resolveSibling(file.getFileName() + ".bad-" + System.currentTimeMillis());
        Files.move(file, kept);
        unread = false;
        gms.log("billing", "the unread purchases file is kept as " + kept);
      }
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(tmp, saved.toString(), StandardCharsets.UTF_8);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | JSONException e) {
      gms.log("billing", "purchases not saved: " + e.getMessage());
    }
  }
}
