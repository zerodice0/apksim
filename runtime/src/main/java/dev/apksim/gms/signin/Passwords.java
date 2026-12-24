package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The saved passwords: the app's own, by Credential Manager, One Tap or `gms signin password add`, and those saved on a
 * website (`... add ID PASSWORD https://SITE`), which the app gets only when it and the site name each other. One per ID
 * and site.
 */
final class Passwords {
  /** site: "https://HOST" for a password saved on a website, or null. */
  record Password(String id, String password, String site) {}

  private final Gms gms;
  private final PrivateList saved;

  private Passwords(Gms gms) {
    this.gms = gms;
    saved = new PrivateList(gms, "passwords.json");
  }

  static Passwords of(Gms gms) {
    return gms.state(Passwords.class, () -> new Passwords(gms));
  }

  /** Replaces the ID's password of that site (null: the app), and makes it the last saved. */
  synchronized void add(String id, String password, String site) {
    saved.entries().removeIf(entry -> entry.optString("id").equals(id)
        && entry.optString("site").equals(site == null ? "" : site));
    try {
      saved.entries().add(new JSONObject().put("id", id).put("password", password).putOpt("site", site));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    saved.save();
  }

  /** Removes the ID's passwords; false when it had none. */
  synchronized boolean remove(String id) {
    if (!saved.entries().removeIf(entry -> entry.optString("id").equals(id))) return false;
    saved.save();
    return true;
  }

  synchronized void clear() {
    saved.entries().clear();
    saved.save();
  }

  /** Whether any was saved on a website, whose association has to be asked. */
  synchronized boolean fromWebsites() {
    return saved.entries().stream().anyMatch(entry -> entry.has("site"));
  }

  /** Those of the IDs the app allows (empty: any), the last saved first. */
  synchronized List<Password> all(List<String> allowed) {
    List<Password> found = new ArrayList<>();
    List<JSONObject> entries = saved.entries();
    for (int i = entries.size() - 1; i >= 0; i--) {
      String id = entries.get(i).optString("id");
      if (!allowed.isEmpty() && !allowed.contains(id)) continue;
      String password = entries.get(i).optString("password");
      String site = entries.get(i).optString("site");
      // The app's library throws on an empty one.
      if (password.isEmpty()) gms.log("signin", "passwords.json: an entry without a password ignored");
      else found.add(new Password(id, password, site.isEmpty() ? null : site));
    }
    return found;
  }

  /** One line, the passwords masked. */
  synchronized String list() {
    StringJoiner line = new StringJoiner(", ");
    line.setEmptyValue("no saved passwords");
    for (JSONObject entry : saved.entries()) {
      String site = entry.optString("site");
      line.add(entry.optString("id").replaceAll("[\\r\\n]+", " ") + " ********"
          + (site.isEmpty() ? "" : " (" + site + ")"));
    }
    return line.toString();
  }
}
