package dev.apksim.gms.analytics;

import android.os.Bundle;
import android.os.Parcelable;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import java.io.Flushable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the app's Firebase Analytics library has handed Play services: its events, user properties, consent and whether
 * collection is on, as DebugView would show them. Kept in {@code <slot>.device/gms/analytics.json} (a test run keeps
 * nothing), as Play services keeps a user's properties across the app's processes. Nothing is sent anywhere.
 */
public final class Analytics implements Flushable {
  /** An event as the library handed it over. */
  record Event(String name, String origin, Bundle params, long time) {}

  /** A user property; a null value removes it. */
  record Property(String name, Object value, String origin) {}

  /** What each call says of the app: measurement on, and the storage and DMA consent strings. */
  record Metadata(boolean enabled, String consent, String dma) {}

  /** The newest events kept. */
  private static final int KEPT = 1000;
  /** DebugView's names of the reserved ones an app sees most. */
  private static final Map<String, String> EVENTS = Map.of("_f", "first_open", "_v", "first_visit", "_s",
      "session_start", "_e", "user_engagement", "_vs", "screen_view", "_ab", "app_background", "_au", "app_update",
      "_ou", "os_update", "_cmp", "firebase_campaign", "_err", "error");
  private static final Map<String, String> PARAMS = Map.ofEntries(Map.entry("_o", "firebase_event_origin"),
      Map.entry("_sc", "firebase_screen_class"), Map.entry("_si", "firebase_screen_id"),
      Map.entry("_sn", "firebase_screen"), Map.entry("_pc", "firebase_previous_class"),
      Map.entry("_pi", "firebase_previous_id"), Map.entry("_pn", "firebase_previous_screen"),
      Map.entry("_et", "engagement_time_msec"), Map.entry("_sid", "ga_session_id"),
      Map.entry("_sno", "ga_session_number"), Map.entry("_dbg", "ga_debug"), Map.entry("_r", "ga_realtime"),
      Map.entry("_se", "session_engaged"), Map.entry("_err", "firebase_error"),
      Map.entry("_ev", "firebase_error_value"));
  private static final Map<String, String> PROPERTIES = Map.of("_id", "user_id", "_sid", "ga_session_id", "_sno",
      "ga_session_number", "_fot", "first_open_time", "_npa", "non_personalized_ads", "_lte",
      "lifetime_engagement_msec", "_se", "session_engaged", "_fi", "first_open_after_install");

  private final Gms gms;
  private Path file;
  private boolean loaded;
  private boolean dirty;
  private String instance;
  private boolean enabled = true;
  private String consent;
  private String dma;
  /** By the library's name, in name order. */
  private final Map<String, Property> properties = new TreeMap<>();
  private final List<JSONObject> events = new ArrayList<>();
  private Bundle defaults;

  private Analytics(Gms gms) {
    this.gms = gms;
  }

  /**
   * A flight recording's copy of the file at {@code file}: the app instance ID, consent and collection stay, so that a
   * replay has them; the events and the user's ID and properties, which the recording's window says nothing of, go.
   */
  public static void forRecording(Path file) throws IOException {
    try {
      JSONObject kept = new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
      JSONArray users = kept.getJSONArray("properties");
      for (int i = users.length() - 1; i >= 0; i--) {
        if (!users.getJSONObject(i).getString("name").equals("_npa")) users.remove(i);
      }
      kept.put("events", new JSONArray());
      Files.writeString(file, kept.toString(), StandardCharsets.UTF_8);
    } catch (JSONException e) {
      Files.delete(file);  // damaged: nothing of it goes out
    }
  }

  static Analytics of(Gms gms) {
    Analytics analytics = gms.state(Analytics.class, () -> new Analytics(gms));
    analytics.load();
    return analytics;
  }

  synchronized String instanceId() {
    if (instance == null) {
      instance = newInstance();
      dirty = true;
    }
    return instance;
  }

  private static String newInstance() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  synchronized void seen(Metadata metadata) {
    if (metadata == null) return;
    if (enabled != metadata.enabled()) {
      enabled = metadata.enabled();
      dirty = true;
      note("collection " + (enabled ? "on" : "off"));
    }
    boolean changed = false;
    if (metadata.consent() != null && !metadata.consent().equals(consent)) {
      consent = metadata.consent();
      changed = true;
    }
    if (metadata.dma() != null && !metadata.dma().equals(dma)) {
      dma = metadata.dma();
      changed = true;
    }
    if (changed) {
      dirty = true;
      note("consent " + consentStatus());
    }
  }

  synchronized void log(Event event) {
    if (event == null || event.name() == null) return;
    try {
      JSONObject kept = new JSONObject();
      kept.put("event", EVENTS.getOrDefault(event.name(), event.name()));
      kept.put("time", Instant.ofEpochMilli(event.time() > 0 ? event.time() : SimClock.currentTimeMillis())
          .truncatedTo(ChronoUnit.MILLIS).toString());
      Bundle params = event.params() == null ? new Bundle() : new Bundle(event.params());
      // setDefaultEventParameters: an event's own parameter of the name wins.
      if (defaults != null) {
        for (String key : defaults.keySet()) if (!params.containsKey(key)) put(params, key, defaults.get(key));
      }
      if (event.origin() != null) params.putString("_o", event.origin());
      kept.put("params", json(params));
      events.add(kept);
      if (events.size() > KEPT) events.remove(0);
      dirty = true;
      note("event " + kept.getString("event") + " " + kept.getJSONObject("params"));
    } catch (JSONException e) {
      note("an event is not kept: " + e);
    }
  }

  private static void put(Bundle into, String key, Object value) {
    if (value instanceof Long number) into.putLong(key, number);
    else if (value instanceof Integer number) into.putLong(key, number);
    else if (value instanceof Double number) into.putDouble(key, number);
    else if (value != null) into.putString(key, value.toString());
  }

  private static JSONObject json(Bundle params) throws JSONException {
    Map<String, Object> sorted = new TreeMap<>();
    for (String key : params.keySet()) sorted.put(PARAMS.getOrDefault(key, key), params.get(key));
    JSONObject out = new JSONObject();
    for (Map.Entry<String, Object> each : sorted.entrySet()) out.put(each.getKey(), value(each.getValue()));
    return out;
  }

  /** A parameter's value: a String or number, or items' Bundles. */
  private static Object value(Object value) throws JSONException {
    if (value instanceof Bundle bundle) return json(bundle);
    if (value instanceof Parcelable[] || value instanceof Collection<?>) {
      JSONArray array = new JSONArray();
      for (Object each : value instanceof Parcelable[] items ? List.of(items) : (Collection<?>) value) {
        array.put(value(each));
      }
      return array;
    }
    return value;
  }

  synchronized void set(Property property) {
    if (property == null || property.name() == null) return;
    String name = PROPERTIES.getOrDefault(property.name(), property.name());
    if (property.value() == null) properties.remove(property.name());
    else properties.put(property.name(), property);
    dirty = true;
    note("user property " + name + "=" + (property.value() == null ? "removed" : property.value()));
  }

  /** The user properties whose library name starts with {@code prefix}. */
  synchronized List<Property> properties(String prefix, boolean internal) {
    return properties.values().stream().filter(p -> (internal || !p.name().startsWith("_"))
        && (prefix == null || p.name().startsWith(prefix))).toList();
  }

  /** The whole set: the library merges what the app gives and leaves out what it removed. */
  synchronized void defaults(Bundle params) {
    defaults = null;
    if (params != null && !params.isEmpty()) {
      defaults = new Bundle();
      for (String key : params.keySet()) put(defaults, key, params.get(key));
    }
    note("default event parameters " + (defaults == null ? "cleared" : "set"));
  }

  /**
   * resetAnalyticsData: the user's ID, properties, instance ID and default event parameters go; what was already logged
   * stays in the list, and so does _npa, which follows from the consent.
   */
  synchronized void reset() {
    properties.keySet().retainAll(List.of("_npa"));
    defaults = null;
    instance = newInstance();
    dirty = true;
    note("analytics data reset");
  }

  void note(String what) {
    gms.log("analytics", what);
  }

  private String consentStatus() {
    // "G1" then ad_storage and analytics_storage; the DMA string is "SOURCE:" then ad_user_data; ad_personalization is
    // the _npa user property.
    String adUserData = dma == null || dma.indexOf(':') < 0 || dma.length() < dma.indexOf(':') + 2 ? null
        : dma.substring(dma.indexOf(':') + 1, dma.indexOf(':') + 2);
    Property npa = properties.get("_npa");
    return "ad_storage=" + status(consent, 2) + " analytics_storage=" + status(consent, 3) + " ad_user_data="
        + status(adUserData, 0) + " ad_personalization="
        + (npa == null ? "unset" : "1".equals(String.valueOf(npa.value())) ? "denied" : "granted");
  }

  private static String status(String consent, int at) {
    if (consent == null || consent.length() <= at) return "unset";
    return switch (consent.charAt(at)) {
      case '0' -> "denied";
      case '1' -> "granted";
      default -> "unset";
    };
  }

  /** `gms analytics`: one line. */
  synchronized String status() {
    StringBuilder users = new StringBuilder();
    Property id = null;
    for (Property property : properties.values()) {
      if (property.name().equals("_id")) {
        id = property;
        continue;
      }
      if (users.length() > 0) users.append(", ");
      users.append(PROPERTIES.getOrDefault(property.name(), property.name())).append('=')
          .append(String.valueOf(property.value()).replace('\n', ' '));
    }
    return "analytics collection " + (enabled ? "on" : "off") + "; consent " + consentStatus() + "; app instance "
        + (instance == null ? "none" : instance) + "; user id "
        + (id == null ? "none" : String.valueOf(id.value()).replace('\n', ' ')) + "; user properties "
        + (users.length() == 0 ? "none" : users) + "; " + events.size() + " events";
  }

  /** `gms analytics events [N]`: the newest N as one line of JSON, oldest first. */
  synchronized String events(int count) {
    JSONArray out = new JSONArray();
    for (int i = Math.max(0, events.size() - count); i < events.size(); i++) out.put(events.get(i));
    return out.toString();
  }

  synchronized void clear() {
    events.clear();
    dirty = true;
  }

  private synchronized void load() {
    if (loaded) return;
    loaded = true;
    Path dir = gms.dir();
    if (dir == null) return;
    file = dir.resolve("analytics.json");
    try {
      JSONObject kept = new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
      instance = kept.optString("instance", null);
      enabled = kept.optBoolean("enabled", true);
      consent = kept.optString("consent", null);
      dma = kept.optString("dma", null);
      JSONArray users = kept.getJSONArray("properties");
      for (int i = 0; i < users.length(); i++) {
        JSONObject user = users.getJSONObject(i);
        Object value = user.get("value");
        if (value instanceof Integer number) value = number.longValue();
        properties.put(user.getString("name"), new Property(user.getString("name"), value, user.optString("origin")));
      }
      JSONArray logged = kept.getJSONArray("events");
      for (int i = 0; i < logged.length(); i++) events.add(logged.getJSONObject(i));
    } catch (NoSuchFileException e) {
      // nothing logged yet
    } catch (IOException | JSONException e) {
      note("cannot read " + file + ": " + e);
    }
  }

  @Override
  public synchronized void flush() throws IOException {
    if (!dirty || file == null) return;
    try {
      JSONObject kept = new JSONObject();
      kept.putOpt("instance", instance);
      kept.put("enabled", enabled);
      kept.putOpt("consent", consent);
      kept.putOpt("dma", dma);
      JSONArray users = new JSONArray();
      for (Property property : properties.values()) {
        users.put(new JSONObject().put("name", property.name()).put("value", property.value())
            .putOpt("origin", property.origin()));
      }
      kept.put("properties", users);
      kept.put("events", new JSONArray(events));
      Path temp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(temp, kept.toString(), StandardCharsets.UTF_8);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      dirty = false;
    } catch (JSONException e) {
      throw new IOException(e);
    }
  }
}
