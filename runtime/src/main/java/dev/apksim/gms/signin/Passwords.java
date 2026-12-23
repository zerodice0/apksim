package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import java.util.List;
import java.util.StringJoiner;
import org.json.JSONException;
import org.json.JSONObject;

/** The passwords saved for this app, by Credential Manager or `gms signin password add`; one per ID. */
final class Passwords {
  record Password(String id, String password) {}

  private final Gms gms;
  private final PrivateList saved;

  private Passwords(Gms gms) {
    this.gms = gms;
    saved = new PrivateList(gms, "passwords.json");
  }

  static Passwords of(Gms gms) {
    return gms.state(Passwords.class, () -> new Passwords(gms));
  }

  /** Replaces the ID's password, and makes it the last saved. */
  synchronized void add(String id, String password) {
    drop(id);
    try {
      saved.entries().add(new JSONObject().put("id", id).put("password", password));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    saved.save();
  }

  synchronized boolean remove(String id) {
    if (!drop(id)) return false;
    saved.save();
    return true;
  }

  synchronized void clear() {
    saved.entries().clear();
    saved.save();
  }

  /** The last saved of the IDs the app allows (empty: any), or null. */
  synchronized Password find(List<String> allowed) {
    List<JSONObject> entries = saved.entries();
    for (int i = entries.size() - 1; i >= 0; i--) {
      String id = entries.get(i).optString("id");
      if (!allowed.isEmpty() && !allowed.contains(id)) continue;
      String password = entries.get(i).optString("password");
      // The app's library throws on an empty one.
      if (!password.isEmpty()) return new Password(id, password);
      gms.log("signin", "passwords.json: an entry without a password ignored");
    }
    return null;
  }

  /** One line, the passwords masked. */
  synchronized String list() {
    StringJoiner line = new StringJoiner(", ");
    line.setEmptyValue("no saved passwords");
    for (JSONObject entry : saved.entries()) line.add(entry.optString("id").replaceAll("[\\r\\n]+", " ") + " ********");
    return line.toString();
  }

  private boolean drop(String id) {
    return saved.entries().removeIf(entry -> entry.optString("id").equals(id));
  }
}
