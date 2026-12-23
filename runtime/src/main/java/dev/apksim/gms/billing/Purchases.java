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
import java.util.HexFormat;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the simulated account owns, and the outcome the next purchase has. Purchases are kept in
 * {@code <slot>.device/gms/billing.json} (written at each change; in memory only in a test run), so a later launch
 * restores them and --fresh has none. Numbers are counted in that file, so the same purchases made in the same order
 * have the same order IDs and tokens.
 */
final class Purchases implements RestartState.Holder {
  /** purchaseState in a purchase's JSON: what Play writes, and what Purchase.getPurchaseState reads as PENDING. */
  private static final int PURCHASED = 0;
  private static final int PENDING = 4;

  /**
   * One purchase; {@code number} is its place in the slot's count. {@code replaces}: of a pending subscription change,
   * the token of the subscription it takes the place of once paid; else null.
   */
  record Purchase(int number, String productId, String type, String token, long time, boolean pending,
      boolean acknowledged, String accountId, String profileId, String replaces) {
    Purchase withState(boolean pending, boolean acknowledged) {
      return new Purchase(number, productId, type, token, time, pending, acknowledged, accountId, profileId,
          pending ? replaces : null);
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
  private int count;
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
      JSONArray list = saved.getJSONArray("purchases");
      List<Purchase> read = new ArrayList<>();
      for (int i = 0; i < list.length(); i++) {
        JSONObject o = list.getJSONObject(i);
        read.add(new Purchase(o.getInt("number"), o.getString("productId"), o.getString("type"), o.getString("token"),
            o.getLong("time"), o.getBoolean("pending"), o.getBoolean("acknowledged"), string(o, "accountId"),
            string(o, "profileId"), string(o, "replaces")));
      }
      count = savedCount;
      owned.addAll(read);
    } catch (IOException | JSONException e) {
      unread = true;
      gms.log("billing", file + " not read, so no purchases: " + e.getMessage());
    }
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
        SimClock.currentTimeMillis(), pending, false, accountId, profileId, pending ? replaced : null);
    owned.add(purchase);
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
    save();
    return paid;
  }

  /** Puts the changed purchase where the one with its token is. */
  synchronized void update(Purchase purchase) {
    owned.replaceAll(p -> p.token().equals(purchase.token()) ? purchase : p);
    save();
  }

  /** Consumed or refunded. False if no purchase has the token. */
  synchronized boolean remove(String token) {
    if (!owned.removeIf(p -> p.token().equals(token))) return false;
    save();
    return true;
  }

  synchronized int clear() {
    int n = owned.size();
    owned.clear();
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

  private void save() {
    if (file == null) return;
    try {
      JSONArray list = new JSONArray();
      for (Purchase p : owned) {
        list.put(new JSONObject().put("number", p.number()).put("productId", p.productId()).put("type", p.type())
            .put("token", p.token()).put("time", p.time()).put("pending", p.pending())
            .put("acknowledged", p.acknowledged()).putOpt("accountId", p.accountId()).putOpt("profileId", p.profileId())
            .putOpt("replaces", p.replaces()));
      }
      if (unread) {
        Path kept = file.resolveSibling(file.getFileName() + ".bad-" + System.currentTimeMillis());
        Files.move(file, kept);
        unread = false;
        gms.log("billing", "the unread purchases file is kept as " + kept);
      }
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(tmp, new JSONObject().put("count", count).put("purchases", list).toString(),
          StandardCharsets.UTF_8);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | JSONException e) {
      gms.log("billing", "purchases not saved: " + e.getMessage());
    }
  }
}
