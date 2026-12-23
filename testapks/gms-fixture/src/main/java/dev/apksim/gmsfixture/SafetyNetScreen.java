package dev.apksim.gmsfixture;

import com.google.android.gms.safetynet.HarmfulAppsData;
import com.google.android.gms.safetynet.SafeBrowsingThreat;
import com.google.android.gms.safetynet.SafetyNet;
import com.google.android.gms.safetynet.SafetyNetClient;
import com.google.android.gms.tasks.Task;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/** Every call of SafetyNetClient, each from a button of its own. The keys are fake. */
final class SafetyNetScreen extends Screen {
  private final SafetyNetClient client;

  SafetyNetScreen(MainActivity activity) {
    super(activity);
    client = SafetyNet.getClient(activity);
  }

  @Override
  void open() {
    activity.columns = 2;
    call("Attest", "safetynet.attest",
        () -> client.attest("gms-fixture-safetynet-nonce".getBytes(StandardCharsets.UTF_8), "fixture-api-key"),
        r -> "jws=" + r.getJwsResult());
    call("Recaptcha", "safetynet.recaptcha", () -> client.verifyWithRecaptcha("fixture-site-key"),
        r -> "token=" + r.getTokenResult());
    call("Verify apps", "safetynet.verifyapps", client::isVerifyAppsEnabled,
        r -> "enabled=" + r.isVerifyAppsEnabled());
    call("Enable verify", "safetynet.enable", client::enableVerifyApps, r -> "enabled=" + r.isVerifyAppsEnabled());
    call("Harmful apps", "safetynet.harmful", client::listHarmfulApps, r -> {
      StringBuilder s = new StringBuilder("scanned=" + (r.getLastScanTimeMs() > 0)
          + " hours=" + r.getHoursSinceLastScanWithHarmfulApp() + " apps=[");
      for (HarmfulAppsData app : r.getHarmfulAppsList()) {
        s.append(app.apkPackageName).append(':').append(app.apkCategory).append(':').append(app.apkSha256.length)
            .append(' ');
      }
      return s.toString().trim() + "]";
    });
    call("Browsing init", "safetynet.browsing.init", client::initSafeBrowsing, r -> "");
    lookup("Lookup URI", "safetynet.browsing.lookup", "fixture-api-key");
    // No key, and the manifest has none either.
    lookup("Lookup no key", "safetynet.browsing.nokey", "");
    call("Browsing stop", "safetynet.browsing.stop", client::shutdownSafeBrowsing, r -> "");
  }

  private void lookup(String button, String item, String apiKey) {
    call(button, item,
        () -> client.lookupUri("https://example.com/", apiKey, SafeBrowsingThreat.TYPE_SOCIAL_ENGINEERING),
        r -> "threats=" + r.getDetectedThreats().size());
  }

  private interface Call<T> {
    Task<T> start();
  }

  /** A button that logs item "ok DESCRIBED" or the failure. */
  private <T> void call(String button, String item, Call<T> call, Function<T, String> describe) {
    activity.button(button, () -> {
      try {
        call.start()
            .addOnSuccessListener(result -> Report.line(item, ("ok " + describe.apply(result)).trim()))
            .addOnFailureListener(e -> Report.failure(item, e));
      } catch (RuntimeException e) {
        Report.failure(item, e);
      }
    });
  }
}
