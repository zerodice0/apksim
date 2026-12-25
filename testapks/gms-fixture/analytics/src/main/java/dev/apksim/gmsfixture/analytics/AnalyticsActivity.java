package dev.apksim.gmsfixture.analytics;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import com.google.firebase.analytics.FirebaseAnalytics;
import com.google.firebase.analytics.FirebaseAnalytics.ConsentStatus;
import com.google.firebase.analytics.FirebaseAnalytics.ConsentType;
import com.google.android.gms.measurement.api.AppMeasurementSdk;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Map;

/** One button for each FirebaseAnalytics call an app makes. Each press is one "gms-fixture: ITEM RESULT" log line. */
public class AnalyticsActivity extends Activity {
  private FirebaseAnalytics analytics;
  private LinearLayout buttons;

  static void line(String item, String result) {
    Log.i("gms-fixture", item + " " + result.replace('\n', ' '));
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    analytics = FirebaseAnalytics.getInstance(this);
    buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.VERTICAL);
    buttons.setFitsSystemWindows(true);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(buttons);
    setContentView(scroll);
    button("log event", () -> {
      Bundle item = new Bundle();
      item.putString(FirebaseAnalytics.Param.ITEM_ID, "sku-1");
      item.putLong(FirebaseAnalytics.Param.QUANTITY, 2);
      ArrayList<Bundle> items = new ArrayList<>();
      items.add(item);
      Bundle params = new Bundle();
      params.putString("flavor", "vanilla bean");
      params.putLong("count", 3);
      params.putDouble("value", 1.5);
      params.putParcelableArrayList(FirebaseAnalytics.Param.ITEMS, items);
      analytics.logEvent(FirebaseAnalytics.Event.VIEW_ITEM, params);  // items: ecommerce events only
      line("analytics.event", "logged");
    });
    button("user property", () -> {
      analytics.setUserProperty("favorite_food", "pizza");
      analytics.setUserId("fixture-user-1");
      line("analytics.property", "set");
    });
    button("default parameters", () -> {
      Bundle params = new Bundle();
      params.putString("level_name", "one");
      analytics.setDefaultEventParameters(params);
      line("analytics.defaults", "set");
    });
    button("second default", () -> {
      Bundle params = new Bundle();
      params.putString("tier", "gold");
      analytics.setDefaultEventParameters(params);
      line("analytics.defaults", "second");
    });
    button("remove default", () -> {
      Bundle params = new Bundle();
      params.putString("level_name", null);
      analytics.setDefaultEventParameters(params);
      line("analytics.defaults", "removed");
    });
    button("user properties", () -> new Thread(() -> line("analytics.all",
        AppMeasurementSdk.getInstance(this).getUserProperties(null, null, false).keySet().toString())).start());
    button("consent denied", () -> consent(ConsentStatus.DENIED));
    button("consent granted", () -> consent(ConsentStatus.GRANTED));
    button("collection off", () -> {
      analytics.setAnalyticsCollectionEnabled(false);
      line("analytics.collection", "off");
    });
    button("collection on", () -> {
      analytics.setAnalyticsCollectionEnabled(true);
      line("analytics.collection", "on");
    });
    button("reset data", () -> {
      analytics.resetAnalyticsData();
      line("analytics.reset", "done");
    });
    button("instance id", () -> analytics.getAppInstanceId().addOnCompleteListener(task -> line("analytics.instance",
        task.isSuccessful() ? "ok " + task.getResult() : "failure " + task.getException())));
    button("session id", () -> analytics.getSessionId().addOnCompleteListener(task -> line("analytics.session",
        task.isSuccessful() ? "ok " + task.getResult() : "failure " + task.getException())));
    button("custom event", () -> {
      Bundle params = new Bundle();
      params.putString("flavor", "vanilla bean");
      analytics.logEvent("fixture_event", params);
      line("analytics.event", "logged");
    });
    line("analytics.ready", "ok");
  }

  private void consent(ConsentStatus status) {
    Map<ConsentType, ConsentStatus> consent = new EnumMap<>(ConsentType.class);
    for (ConsentType type : ConsentType.values()) consent.put(type, status);
    analytics.setConsent(consent);
    line("analytics.consent", status.name());
  }

  private void button(String text, Runnable pressed) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    buttons.addView(button);
  }
}
