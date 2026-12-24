package dev.apksim.gms.safetynet;

import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import java.util.ArrayList;
import java.util.List;

/** Verify Apps as `gms safetynet` sets it, Safe Browsing's session and the last call, for this Application. */
final class SafetyNetState implements RestartState.Holder {
  record Harmful(String packageName, int category) {}

  private boolean verifyApps = true;
  /** initSafeBrowsing was called, and no shutdownSafeBrowsing since. */
  private boolean browsing;
  private final List<Harmful> harmful = new ArrayList<>();
  private String last = "none";

  static SafetyNetState of(Gms gms) {
    return gms.state(SafetyNetState.class, SafetyNetState::new);
  }

  synchronized boolean verifyApps() {
    return verifyApps;
  }

  synchronized void verifyApps(boolean on) {
    verifyApps = on;
  }

  synchronized boolean browsing() {
    return browsing;
  }

  synchronized void browsing(boolean on) {
    browsing = on;
  }

  synchronized List<Harmful> harmful() {
    return List.copyOf(harmful);
  }

  synchronized void addHarmful(String packageName, int category) {
    harmful.removeIf(app -> app.packageName().equals(packageName));
    harmful.add(new Harmful(packageName, category));
  }

  synchronized void clearHarmful() {
    harmful.clear();
  }

  /** Safe Browsing's session is the app's to start again, as its client library's is. */
  @Override
  public synchronized List<String> restartCommands() {
    List<String> commands = new ArrayList<>();
    if (!verifyApps) commands.add("gms safetynet verifyapps off");
    for (Harmful app : harmful) commands.add("gms safetynet harmful add " + app.packageName() + " " + app.category());
    return commands;
  }

  synchronized void asked(String call, int status) {
    last = call + " -> " + (status == 0 ? "ok" : "error " + status);
  }

  synchronized String status() {
    StringBuilder apps = new StringBuilder();
    for (Harmful app : harmful) {
      apps.append(apps.isEmpty() ? "" : ", ").append(app.packageName()).append(" (").append(app.category()).append(')');
    }
    return "simulated SafetyNet (attestation and reCAPTCHA are turned down); verify apps " + (verifyApps ? "on" : "off")
        + "; harmful apps: " + (apps.isEmpty() ? "none" : apps) + "; last request: " + last;
  }
}
