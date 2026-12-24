package dev.apksim.gms.billing;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A subscription's billing: its base plan, the period paid for and its price, the offer phases still to come, a
 * scheduled pause or the time a paused one resumes, a price change on the way, the payments left of an installment
 * commitment. Prices are in millionths, times in milliseconds of the app's clock. One held by a purchase is not changed:
 * a change is made to a {@link #copy}.
 */
final class Term {
  static final String AUTO = "auto-renewing";
  static final String PREPAID = "prepaid";
  static final String INSTALLMENTS = "installments";

  /** Price step-up consent is asked in South Korea, up to this long before the price goes up. */
  private static final Duration CONSENT = Duration.ofDays(30);

  /** A period of an offer phase and what it costs. */
  record Cycle(String period, long price) {}

  /**
   * A base plan price the subscriber moves to with the first renewal on or after {@code from}. {@code unconfirmed}: an
   * opt-in increase not accepted yet, which ends the subscription at that renewal instead.
   */
  record Change(long price, long from, boolean unconfirmed) {}

  /** The base plan's ID, its kind (auto-renewing, prepaid or installments), period and currency. */
  String plan;
  String kind = AUTO;
  String period;
  String currency;
  /** The period paid for ends here; 0 before the purchase is paid. */
  long end;
  /** What the period paid for costs, and what the plan's periods cost this subscriber. */
  long price;
  long recurring;
  /** The period paid for is one of the offer's phases. */
  boolean offer;
  /** The periods of the offer's phases still to come. */
  List<Cycle> intro = new ArrayList<>();
  /** The grace period in days. */
  int grace = 7;
  /** The length of a pause scheduled for {@link #end}, or null; while paused, when it resumes (else 0). */
  String pause;
  long resumes;
  /**
   * Installments: the payments left of the commitment, this period's included (0: none, a month at a time), and of each
   * commitment after it.
   */
  int commitment;
  int subsequent;
  /** A step up in price between offer phases needs consent (South Korea), and whether the next one has it. */
  boolean stepUp;
  boolean consented;
  Change change;
  /** Prepaid: a top-up is taken from this time on (the last one's time has begun). */
  long extendable;

  Term copy() {
    Term t = new Term();
    t.plan = plan;
    t.kind = kind;
    t.period = period;
    t.currency = currency;
    t.end = end;
    t.price = price;
    t.recurring = recurring;
    t.offer = offer;
    t.intro = new ArrayList<>(intro);
    t.grace = grace;
    t.pause = pause;
    t.resumes = resumes;
    t.commitment = commitment;
    t.subsequent = subsequent;
    t.stepUp = stepUp;
    t.consented = consented;
    t.change = change;
    t.extendable = extendable;
    return t;
  }

  boolean prepaid() {
    return kind.equals(PREPAID);
  }

  /** The first period, bought at {@code from}: the offer's first phase, else the plan's. */
  Term start(long from) {
    Term t = copy();
    String length = t.period;
    t.price = t.recurring;
    t.offer = !t.intro.isEmpty();
    if (t.offer) {
      Cycle cycle = t.intro.remove(0);
      length = cycle.period();
      t.price = cycle.price();
    }
    t.end = plus(from, length);
    return t;
  }

  /**
   * The next period, started at {@code from}; null if the subscription ends there instead, a price increase it needs
   * consent for not accepted.
   */
  Term next(long from) {
    Term t = copy();
    t.resumes = 0;
    String length = t.period;
    long cost = t.recurring;
    boolean changed = false;
    t.offer = !t.intro.isEmpty();
    if (t.offer) {
      Cycle cycle = t.intro.remove(0);
      length = cycle.period();
      cost = cycle.price();
    } else if (t.change != null && from >= t.change.from() && t.commitment <= 1) {
      // (Not within an installment commitment: its price is firm.)
      if (t.change.unconfirmed()) return null;
      cost = t.change.price();
      t.recurring = cost;
      t.change = null;
      changed = true;
    }
    // A step up from an offer's price needs the consent, whether or not the plan's price changed meanwhile; a price
    // change alone has its own (opt-in) or none.
    if (cost > t.price && (offer || !changed)) {
      if (t.stepUp && !t.consented) return null;
      t.consented = false;
    }
    t.price = cost;
    if (t.commitment > 0) t.commitment = t.commitment == 1 ? t.subsequent : t.commitment - 1;
    t.end = plus(from, length);
    return t;
  }

  /** The price the next step up in price asks consent for, and when; null if no consent is due at {@code now}. */
  Change stepUpDue(long now) {
    if (!stepUp || consented) return null;
    long at = end;
    long last = price;
    for (Cycle cycle : intro) {
      if (cycle.price() > last) return due(cycle.price(), at, now);
      at = plus(at, cycle.period());
      last = cycle.price();
    }
    // The plan's price as the renewal after the offer will charge it.
    boolean changes = change != null && at >= change.from() && commitment - intro.size() <= 1;
    long plan = changes ? change.price() : recurring;
    return plan > last ? due(plan, at, now) : null;
  }

  private static Change due(long price, long at, long now) {
    return at - now <= CONSENT.toMillis() ? new Change(price, at, true) : null;
  }

  /** The pause lengths Play offers: weeks for a weekly plan, months for a longer one. */
  List<String> pauses() {
    Period p = Period.parse(period);
    return p.getYears() == 0 && p.getMonths() == 0
        ? List.of("P1W", "P2W", "P3W", "P4W") : List.of("P1M", "P2M", "P3M");
  }

  /** In UTC calendar arithmetic: January 31 and a month is February 28. */
  static long plus(long from, String period) {
    return Instant.ofEpochMilli(from).atZone(ZoneOffset.UTC).plus(Period.parse(period)).toInstant().toEpochMilli();
  }

  /** An amount in millionths as a number: 4.5, 0. */
  static String amount(long micros) {
    return BigDecimal.valueOf(micros, 6).stripTrailingZeros().toPlainString();
  }

  JSONObject json() throws JSONException {
    JSONArray cycles = new JSONArray();
    for (Cycle cycle : intro) cycles.put(new JSONObject().put("period", cycle.period()).put("price", cycle.price()));
    JSONObject json = new JSONObject().put("plan", plan).put("kind", kind).put("period", period)
        .put("currency", currency).put("end", end).put("price", price).put("recurring", recurring).put("offer", offer)
        .put("intro", cycles)
        .put("grace", grace).putOpt("pause", pause).put("resumes", resumes).put("commitment", commitment)
        .put("subsequent", subsequent).put("stepUp", stepUp).put("consented", consented).put("extendable", extendable);
    if (change != null) {
      json.put("change", new JSONObject().put("price", change.price()).put("from", change.from())
          .put("unconfirmed", change.unconfirmed()));
    }
    return json;
  }

  static Term read(JSONObject json) throws JSONException {
    Term t = new Term();
    t.plan = json.getString("plan");
    t.kind = json.getString("kind");
    t.period = json.getString("period");
    t.currency = json.getString("currency");
    t.end = json.getLong("end");
    t.price = json.getLong("price");
    t.recurring = json.getLong("recurring");
    t.offer = json.optBoolean("offer");
    JSONArray cycles = json.getJSONArray("intro");
    for (int i = 0; i < cycles.length(); i++) {
      JSONObject cycle = cycles.getJSONObject(i);
      t.intro.add(new Cycle(cycle.getString("period"), cycle.getLong("price")));
    }
    t.grace = json.getInt("grace");
    t.pause = json.has("pause") ? json.getString("pause") : null;
    t.resumes = json.getLong("resumes");
    t.commitment = json.getInt("commitment");
    t.subsequent = json.getInt("subsequent");
    t.stepUp = json.getBoolean("stepUp");
    t.consented = json.getBoolean("consented");
    t.extendable = json.getLong("extendable");
    JSONObject change = json.optJSONObject("change");
    if (change != null) {
      t.change = new Change(change.getLong("price"), change.getLong("from"), change.getBoolean("unconfirmed"));
    }
    return t;
  }
}
