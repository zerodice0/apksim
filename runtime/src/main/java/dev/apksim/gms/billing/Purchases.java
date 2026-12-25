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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the simulated account owns and has bought, its billing country if `gms billing country` set one, the alternative
 * billing and offer programs its app is in, and the outcome the next purchase has. All but the outcome is kept in
 * {@code <slot>.device/gms/billing.json} (written at each change; in memory only in a test run), so a later launch
 * restores it and --fresh has none. Numbers are counted in that file, so the same purchases made in the same order have
 * the same order IDs and tokens. A subscription's state follows the app's clock (`clock`, SimClock): every read first
 * renews, pauses, resumes, holds or expires what is due. The prices `gms billing price` set are kept there too.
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
  static final String EXTERNAL_PAYMENTS = "external-payments";
  /** Billing choice whose choice screen Google Play draws, and the form whose screen the app draws itself. */
  static final String BILLING_CHOICE = "billing-choice";
  static final String CHOICE_DEVELOPER_SCREEN = "billing-choice-developer-screen";
  static final List<String> PROGRAMS = List.of(ALTERNATIVE_ONLY, USER_CHOICE, EXTERNAL_OFFER, CONTENT_LINK,
      EXTERNAL_PAYMENTS, BILLING_CHOICE, CHOICE_DEVELOPER_SCREEN);

  /** A subscription whose renewal payment was declined: still served (grace period), or withheld (account hold). */
  static final String GRACE = "grace";
  static final String HOLD = "hold";

  /** Grace period and account hold together: Play's default account hold is 60 days less the grace period. */
  private static final Duration RECOVERY = Duration.ofDays(60);

  /** The subscription management actions of Play Billing, by their names. */
  static final List<String> ACTIONS = List.of("CANCEL", "RESTORE", "PAUSE", "RESUME", "FIX_PAYMENT",
      "CONFIRM_PRICE_CHANGE", "CONFIRM_PRICE_STEP_UP");

  /** An opt-in price increase is first charged after this notice; an opt-out one after 30 days (60 in some places). */
  private static final Duration OPT_IN_NOTICE = Duration.ofDays(37);
  private static final Duration OPT_OUT_NOTICE = Duration.ofDays(30);

  /**
   * One purchase; {@code number} is its place in the slot's count. {@code products}: more than one for several one-time
   * products bought at once, or a subscription with add-ons. {@code replaces}: of a pending subscription change, the
   * token of the subscription it takes the place of once paid; else null. {@code payment}: {@link #GRACE} or
   * {@link #HOLD} while a subscription's payment is declined; else null. {@code canceled}: a subscription cancelled in
   * the Play Store, which no longer renews. {@code term}: a subscription's billing, else null.
   */
  record Purchase(int number, List<String> products, String type, String token, long time, boolean pending,
      boolean acknowledged, String accountId, String profileId, String replaces, String payment, boolean canceled,
      Term term) {
    /** The first product: the one a purchase of one has. */
    String productId() {
      return products.get(0);
    }

    Purchase withState(boolean pending, boolean acknowledged) {
      return new Purchase(number, products, type, token, time, pending, acknowledged, accountId, profileId,
          pending ? replaces : null, payment, canceled, term);
    }

    Purchase withPayment(String payment) {
      return new Purchase(number, products, type, token, time, pending, acknowledged, accountId, profileId, replaces,
          payment, canceled, term);
    }

    Purchase withCanceled(boolean canceled) {
      return new Purchase(number, products, type, token, time, pending, acknowledged, accountId, profileId, replaces,
          payment, canceled, term);
    }

    Purchase withTerm(Term term) {
      return new Purchase(number, products, type, token, time, pending, acknowledged, accountId, profileId, replaces,
          payment, canceled, term);
    }

    boolean paused() {
      return term != null && term.resumes != 0;
    }

    /** Not served: on account hold or paused. Listed only to an app that asks for suspended subscriptions. */
    boolean suspended() {
      return HOLD.equals(payment) || paused();
    }

    boolean prepaid() {
      return term != null && term.prepaid();
    }

    /** A renewal that charges an opt-in increase the user has yet to accept, or null. */
    Term.Change unconfirmed() {
      Term.Change change = term == null || canceled ? null : term.change;
      return change != null && change.unconfirmed() ? change : null;
    }

    /** The step up between offer phases that consent is due for now (South Korea), or null. */
    Term.Change stepUp() {
      return term == null || canceled || pending ? null : term.stepUpDue(SimClock.currentTimeMillis());
    }

    /** The management actions this subscription has now (of {@link #ACTIONS}); a prepaid one has none. */
    List<String> actions() {
      if (term == null || pending || term.prepaid()) return List.of();
      if (canceled && !paused()) return List.of("RESTORE");
      List<String> actions = new ArrayList<>(List.of("CANCEL"));
      if (paused()) actions.add("RESUME");
      else if (payment != null) actions.add("FIX_PAYMENT");
      else actions.add(term.pause != null ? "RESUME" : "PAUSE");
      if (unconfirmed() != null) actions.add("CONFIRM_PRICE_CHANGE");
      if (stepUp() != null) actions.add("CONFIRM_PRICE_STEP_UP");
      return actions;
    }

    /** The product IDs as a purchase's JSON names them: productId, and productIds too for more than one. */
    private JSONObject named(JSONObject json) throws JSONException {
      json.put("productId", productId());
      if (products.size() > 1) json.put("productIds", new JSONArray(products));
      return json;
    }

    /** A PurchaseHistoryRecord's JSON, as old libraries' purchase history answers it. */
    String history() throws JSONException {
      return named(new JSONObject()).put("purchaseTime", time).put("purchaseToken", token).put("quantity", 1).toString();
    }

    /**
     * The INAPP_PURCHASE_DATA a Purchase is made from. A pending one has no order ID yet, as on a device.
     * {@code update}: the pending change of this subscription, or null.
     */
    String data(String packageName, Purchase update) throws JSONException {
      JSONObject json = new JSONObject();
      if (!pending) json.put("orderId", String.format(java.util.Locale.ROOT, "GPA.3300-0000-0000-%05d", number));
      named(json.put("packageName", packageName)).put("purchaseTime", time)
          .put("purchaseState", pending ? PENDING : PURCHASED).put("purchaseToken", token).put("quantity", 1)
          .put("acknowledged", acknowledged);
      if (type.equals("subs")) json.put("autoRenewing", !canceled && !prepaid());
      if (suspended()) json.put("suspended", true);
      List<String> actions = actions();
      if (!actions.isEmpty()) json.put("subscriptionClientActions", new JSONArray(actions));
      if (accountId != null) json.put("obfuscatedAccountId", accountId);
      if (profileId != null) json.put("obfuscatedProfileId", profileId);
      if (update != null) {
        json.put("pendingPurchaseUpdate",
            new JSONObject().put("productIds", new JSONArray(update.products)).put("purchaseToken", update.token));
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
  /** The programs whose information dialog was accepted: it is not shown again. */
  private final Set<String> informed = new LinkedHashSet<>();
  private int count;
  /** How many external transaction tokens were made. */
  private int external;
  /** The billing country of `gms billing country`, or null. */
  private String country;
  /** False after `gms billing published off`: Play does not know the app, as before its first release. */
  private boolean published = true;
  /** The prices of `gms billing price`, by "PRODUCT" or "PRODUCT/PLAN": what new purchases cost. */
  private final Map<String, String> prices = new LinkedHashMap<>();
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
      JSONArray accepted = saved.optJSONArray("informed");
      for (int i = 0; accepted != null && i < accepted.length(); i++) informed.add(accepted.getString(i));
      external = saved.optInt("external");
      country = string(saved, "country");
      published = saved.optBoolean("published", true);
      JSONObject priced = saved.optJSONObject("prices");
      for (Iterator<String> keys = priced == null ? null : priced.keys(); keys != null && keys.hasNext();) {
        String key = keys.next();
        prices.put(key, priced.getString(key));
      }
      count = savedCount;
      owned.addAll(read);
      // Oldest first: a product's last purchase is the one with the highest number, whatever order the file has.
      bought.stream().filter(p -> !p.pending()).sorted(Comparator.comparingInt(Purchase::number))
          .forEach(this::remember);
    } catch (IOException | JSONException e) {
      unread = true;
      gms.log("billing", file + " not read, so no purchases: " + e.getMessage());
    }
  }

  private static List<Purchase> read(JSONArray list) throws JSONException {
    List<Purchase> read = new ArrayList<>();
    for (int i = 0; i < list.length(); i++) {
      JSONObject o = list.getJSONObject(i);
      List<String> products = new ArrayList<>();
      JSONArray ids = o.optJSONArray("productIds");
      if (ids == null) products.add(o.getString("productId"));
      else for (int p = 0; p < ids.length(); p++) products.add(ids.getString(p));
      String type = o.getString("type");
      long time = o.getLong("time");
      boolean pending = o.getBoolean("pending");
      read.add(new Purchase(o.getInt("number"), products, type, o.getString("token"), time, pending,
          o.getBoolean("acknowledged"), string(o, "accountId"), string(o, "profileId"), string(o, "replaces"),
          string(o, "payment"), o.optBoolean("canceled"),
          type.equals("subs") ? term(o.optJSONObject("term"), pending ? 0 : time) : null));
    }
    return read;
  }

  /** A saved term; a file of before terms were kept has a monthly one, free of charge, from the purchase's time. */
  private static Term term(JSONObject saved, long time) throws JSONException {
    if (saved != null) return Term.read(saved);
    Term term = new Term();
    term.plan = "base";
    term.period = "P1M";
    term.currency = "USD";
    return time == 0 ? term : term.start(time);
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
    settle();
    return new ArrayList<>(owned);
  }

  /** The last paid purchase of each product, consumed, refunded and expired ones too. */
  synchronized List<Purchase> history() {
    settle();
    return new ArrayList<>(new LinkedHashSet<>(history.values()));
  }

  /** Whether the product was ever bought as a subscription. */
  synchronized boolean subscribed(String productId) {
    Purchase past = history.get(productId);
    return past != null && past.type().equals("subs");
  }

  /** Whether any subscription of the app was ever bought. */
  synchronized boolean subscribed() {
    for (Purchase past : history.values()) if (past.type().equals("subs")) return true;
    return false;
  }

  /** Whether a served subscription has the product. */
  synchronized boolean entitled(String productId) {
    settle();
    for (Purchase purchase : owned) {
      if (purchase.type().equals("subs") && !purchase.pending() && !purchase.suspended()
          && purchase.products().contains(productId)) {
        return true;
      }
    }
    return false;
  }

  /** Brings every subscription to the app's clock: renewed, paused, resumed, held or expired. */
  private void settle() {
    long now = SimClock.currentTimeMillis();
    boolean changed = false;
    for (ListIterator<Purchase> each = owned.listIterator(); each.hasNext();) {
      Purchase before = each.next();
      Purchase after = at(before, now);
      if (after == before) continue;
      changed = true;
      if (after == null) {
        each.remove();
      } else {
        each.set(after);
        history.replaceAll((id, p) -> p.token().equals(after.token()) ? after : p);
      }
    }
    if (changed) save();
  }

  /** The purchase as it stands at {@code now}; null once it has expired. */
  private Purchase at(Purchase p, long now) {
    if (p.term() == null || p.pending()) return p;
    while (true) {
      Term term = p.term();
      if (term.prepaid()) {
        return now < term.end ? p : expired(p, "expired");
      } else if (term.resumes != 0) {
        if (now < term.resumes) return p;
        p = renewed(p, term.resumes);
      } else if (GRACE.equals(p.payment())) {
        if (now < term.end + Duration.ofDays(term.grace).toMillis()) return p;
        if (p.canceled() && term.commitment <= 1) return expired(p, "expired");
        p = p.withPayment(HOLD);
      } else if (HOLD.equals(p.payment())) {
        return now < term.end + RECOVERY.toMillis() ? p : expired(p, "expired on account hold");
      } else if (now < term.end) {
        return p;
      } else if (p.canceled() && term.commitment <= 1) {
        // (An installment commitment is paid to its end.)
        return expired(p, "expired");
      } else if (term.pause != null) {
        Term paused = term.copy();
        paused.resumes = Term.plus(term.end, term.pause);
        paused.pause = null;
        p = p.withTerm(paused);
      } else {
        p = renewed(p, term.end);
      }
      if (p == null) return null;
    }
  }

  /** The subscription's next period from {@code from}; null, and logged, if a price it needs consent for ends it. */
  private Purchase renewed(Purchase p, long from) {
    Term next = p.term().next(from);
    return next == null ? expired(p, "canceled: its price increase was not accepted") : p.withTerm(next);
  }

  private Purchase expired(Purchase p, String how) {
    gms.log("billing", "subscription " + String.join(" + ", p.products()) + " " + how);
    return null;
  }

  private void remember(Purchase purchase) {
    for (String product : purchase.products()) history.put(product, purchase);
  }

  /**
   * The subscription an in-app message is about: the first whose payment is declined, else whose price increase or step
   * up waits for consent; or null.
   */
  synchronized Purchase messaged() {
    settle();
    for (Purchase purchase : owned) if (purchase.payment() != null) return purchase;
    for (Purchase purchase : owned) {
      if (purchase.unconfirmed() != null || purchase.stepUp() != null) return purchase;
    }
    return null;
  }

  /**
   * A paid subscription's renewal payment is declined ({@link #GRACE} or {@link #HOLD}, from now), or, with null, paid:
   * after the grace period the renewal date stands, after account hold the next period starts now. The reason it cannot
   * be, or null.
   */
  synchronized String payment(String token, String payment) {
    Purchase purchase = subscription(token);
    if (purchase == null) return "no paid subscription " + token;
    if (purchase.prepaid()) return token + " is prepaid: nothing is charged again";
    Term term = purchase.term();
    long now = SimClock.currentTimeMillis();
    if (payment == null) {
      if (HOLD.equals(purchase.payment())) {
        Purchase paid = renewed(purchase, now);
        if (paid == null) {
          remove(token);
          return null;
        }
        purchase = paid;
      }
    } else if (purchase.paused() || purchase.canceled()) {
      // No renewal is charged.
      return token + (purchase.paused() ? " is paused" : " is canceled");
    } else {
      // The renewal that was declined was due now (or, set again, when the first decline was). Account hold moved that
      // date back: a grace period after it starts anew.
      Term due = term.copy();
      due.end = HOLD.equals(purchase.payment()) && payment.equals(GRACE) ? now : Math.min(term.end, now);
      // Account hold set directly is as if the grace period had just passed.
      if (payment.equals(HOLD)) due.end = Math.min(due.end, now - Duration.ofDays(term.grace).toMillis());
      purchase = purchase.withTerm(due);
    }
    update(purchase.withPayment(payment));
    return null;
  }

  /**
   * Cancels (or restores) a paid subscription's renewal. A cancelled one is served until its period (or grace period)
   * ends, or an installment commitment does; one paused or on account hold has nothing paid for and expires at once.
   * False if no auto-renewing paid subscription has the token.
   */
  synchronized boolean cancel(String token, boolean canceled) {
    Purchase purchase = subscription(token);
    if (purchase == null || purchase.prepaid()) return false;
    if (canceled && purchase.suspended()) {
      owned.removeIf(p -> p.token().equals(token));
      save();
    } else {
      Term term = purchase.term().copy();
      term.pause = null;
      update(purchase.withCanceled(canceled).withTerm(term));
    }
    return true;
  }

  /** Schedules a pause of {@code length} for the end of the period. The reason it cannot be, or null. */
  synchronized String pause(String token, String length) {
    Purchase purchase = subscription(token);
    if (purchase == null) return "no paid subscription " + token;
    if (!purchase.actions().contains("PAUSE")) return token + " cannot be paused now";
    List<String> lengths = purchase.term().pauses();
    if (!lengths.contains(length)) return "a pause of this plan is " + String.join(", ", lengths);
    Term term = purchase.term().copy();
    term.pause = length;
    update(purchase.withTerm(term));
    return null;
  }

  /**
   * Resumes a paused subscription now (its next period starts now), or drops a scheduled pause. False if there is
   * neither.
   */
  synchronized boolean resume(String token) {
    Purchase purchase = subscription(token);
    if (purchase == null || !purchase.actions().contains("RESUME")) return false;
    Term term = purchase.term().copy();
    term.pause = null;
    purchase = purchase.withTerm(term);
    if (purchase.paused()) {
      Purchase resumed = renewed(purchase, SimClock.currentTimeMillis());
      if (resumed == null) return remove(token);
      purchase = resumed;
    }
    update(purchase);
    return true;
  }

  /** Accepts the price increase or step up (CONFIRM_PRICE_CHANGE, CONFIRM_PRICE_STEP_UP). False if none is due. */
  synchronized boolean confirm(String token, String action) {
    Purchase purchase = subscription(token);
    if (purchase == null || !purchase.actions().contains(action)) return false;
    Term term = purchase.term().copy();
    if (action.equals("CONFIRM_PRICE_CHANGE")) {
      term.change = new Term.Change(term.change.price(), term.change.from(), false);
    } else {
      term.consented = true;
    }
    update(purchase.withTerm(term));
    return true;
  }

  /** The price `gms billing price` set for "PRODUCT" or "PRODUCT/PLAN", or null. */
  synchronized String price(String key) {
    return prices.get(key);
  }

  /** New purchases of "PRODUCT" or "PRODUCT/PLAN" cost {@code price}. */
  synchronized void price(String key, String price) {
    prices.put(key, price);
    save();
  }

  /** Forgets the prices `gms billing price` set for the product and its base plans. */
  synchronized void forgetPrices(String productId) {
    if (prices.keySet().removeIf(key -> key.equals(productId) || key.startsWith(productId + "/"))) save();
  }

  /**
   * The subscribers of the product's base plan move to its price of {@code micros} (the legacy price cohort ends): a
   * decrease with their next renewal, an increase with the first one after the notice, opt-in (accepted, else canceled)
   * unless {@code optOut}. The latest change is the one that applies. Says how many subscribers it moves.
   */
  synchronized int migrate(String productId, String plan, long micros, boolean optOut) {
    settle();
    long now = SimClock.currentTimeMillis();
    int moved = 0;
    for (Purchase purchase : List.copyOf(owned)) {
      Term term = purchase.term();
      if (term == null || term.prepaid() || !purchase.productId().equals(productId) || !term.plan.equals(plan)) continue;
      Term changed = term.copy();
      if (micros == term.recurring) {
        changed.change = null;
      } else {
        boolean increase = micros > term.recurring;
        long from = increase ? now + (optOut ? OPT_OUT_NOTICE : OPT_IN_NOTICE).toMillis() : now;
        changed.change = new Term.Change(micros, from, increase && !optOut);
        moved++;
      }
      update(purchase.withTerm(changed));
    }
    return moved;
  }

  /** The paid subscription with this token, or null. */
  private Purchase subscription(String token) {
    Purchase purchase = byToken(token);
    return purchase == null || purchase.pending() || !purchase.type().equals("subs") ? null : purchase;
  }

  synchronized boolean enrolled(String program) {
    return enrolled.contains(program);
  }

  synchronized List<String> programs() {
    return new ArrayList<>(enrolled);
  }

  synchronized void enroll(String program, boolean on) {
    if (on ? enrolled.add(program) : enrolled.remove(program)) {
      if (!on) informed.remove(program);
      save();
    }
  }

  /** Enrolled in billing choice, in either of its two forms. */
  synchronized boolean billingChoice() {
    return enrolled.contains(BILLING_CHOICE) || enrolled.contains(CHOICE_DEVELOPER_SCREEN);
  }

  synchronized boolean informed(String program) {
    return informed.contains(program);
  }

  synchronized void inform(String program) {
    if (informed.add(program)) save();
  }

  /** The billing country of `gms billing country`, or null. */
  synchronized String country() {
    return country;
  }

  synchronized void country(String code) {
    country = code;
    save();
  }

  synchronized boolean published() {
    return published;
  }

  synchronized void published(boolean on) {
    published = on;
    save();
  }

  /** A new external transaction token: what an app reports a sale outside Play with. Google knows none of them. */
  synchronized String externalToken() {
    int number = ++external;
    save();
    return "apksim-external." + number + "." + hash("external", number);
  }

  synchronized Purchase byToken(String token) {
    settle();
    for (Purchase purchase : owned) if (purchase.token().equals(token)) return purchase;
    return null;
  }

  /**
   * Whether a purchase other than the one with the token {@code except} (or any, with null) keeps the product from being
   * bought. A subscription on account hold does not: it may be bought again. With a prepaid plan, a prepaid purchase of
   * it does not either once its last top-up's time has begun: the purchase tops it up.
   */
  synchronized boolean owns(String productId, String except, boolean prepaid) {
    settle();
    for (Purchase purchase : owned) {
      if (!purchase.token().equals(except) && !HOLD.equals(purchase.payment()) && purchase.products().contains(productId)
          && !(prepaid && !purchase.pending() && purchase.prepaid()
              && SimClock.currentTimeMillis() >= purchase.term().extendable)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A new purchase, in place of {@code replaced} (a subscription's old token, or null): at once if it is paid; while it
   * is pending the old one stays, until {@link #complete}. {@code term}: a subscription's, not begun; else null. A
   * prepaid purchase of a product owned prepaid tops it up: the new time is added to what is left.
   */
  synchronized Purchase buy(List<String> products, String type, boolean pending, String accountId, String profileId,
      String replaced, Term term) {
    settle();
    int number = ++count;
    long now = SimClock.currentTimeMillis();
    if (replaced == null && term != null && term.prepaid()) {
      for (Purchase each : owned) {
        if (each.prepaid() && !each.pending() && each.products().contains(products.get(0))) replaced = each.token();
      }
    }
    Purchase old = byToken(replaced);
    Purchase purchase = new Purchase(number, List.copyOf(products), type,
        "apksim." + number + "." + hash(products.get(0), number), now, pending, false, accountId, profileId,
        pending ? replaced : null, null, false, term == null || pending ? term : started(term, old, products, now));
    if (!pending) replace(replaced, products);
    owned.add(purchase);
    if (!pending) remember(purchase);
    save();
    return purchase;
  }

  /**
   * Makes way for a paid purchase of {@code products}: the one with the token {@code replaced} goes, and a subscription
   * of one of them on account hold, bought again. (The new one, which is on no hold, stays.)
   */
  private void replace(String replaced, List<String> products) {
    owned.removeIf(p -> p.token().equals(replaced)
        || HOLD.equals(p.payment()) && p.products().stream().anyMatch(products::contains));
  }

  /** The first period of a paid subscription; a prepaid top-up of {@code old} adds to the time it has left. */
  private static Term started(Term term, Purchase old, List<String> products, long now) {
    if (!term.prepaid() || old == null || !old.prepaid() || !old.products().contains(products.get(0))) {
      return term.start(now);
    }
    Term topped = term.start(Math.max(now, old.term().end));
    // No other top-up until the added time begins.
    topped.extendable = old.term().end;
    return topped;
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
    if (paid.term() != null) {
      paid = paid.withTerm(started(paid.term(), byToken(pending.replaces()), paid.products(),
          SimClock.currentTimeMillis()));
    }
    Purchase result = paid;
    owned.replaceAll(p -> p == pending ? result : p);
    replace(pending.replaces(), result.products());
    remember(result);
    save();
    return result;
  }

  /** Puts the changed purchase where the one with its token is. */
  synchronized void update(Purchase purchase) {
    owned.replaceAll(p -> p.token().equals(purchase.token()) ? purchase : p);
    history.replaceAll((id, p) -> p.token().equals(purchase.token()) ? purchase : p);
    save();
  }

  /** Acknowledges a paid purchase, as it is now. False if no paid purchase has the token. */
  synchronized boolean acknowledge(String token) {
    Purchase purchase = byToken(token);
    if (purchase == null || purchase.pending()) return false;
    update(purchase.withState(false, true));
    return true;
  }

  /** Consumed, refunded or ended. False if no purchase has the token. */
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
    informed.clear();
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
      Term term = p.term();
      list.put(p.named(new JSONObject()).put("number", p.number()).put("type", p.type())
          .put("token", p.token()).put("time", p.time()).put("pending", p.pending())
          .put("acknowledged", p.acknowledged()).putOpt("accountId", p.accountId()).putOpt("profileId", p.profileId())
          .putOpt("replaces", p.replaces()).putOpt("payment", p.payment()).put("canceled", p.canceled())
          .putOpt("term", term == null ? null : term.json()));
    }
    return list;
  }

  private void save() {
    if (file == null) return;
    try {
      // (history() would settle, and save again from inside this save.)
      JSONObject saved = new JSONObject().put("count", count).put("purchases", write(owned))
          .put("history", write(new ArrayList<>(new LinkedHashSet<>(history.values()))))
          .put("enrolled", new JSONArray(enrolled)).put("informed", new JSONArray(informed))
          .put("external", external).putOpt("country", country).put("prices", new JSONObject(prices))
          .put("published", published);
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
