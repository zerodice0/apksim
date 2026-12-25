package dev.apksim.gmsfixture;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** The screen is the gmsfixture:// link's host, or the "screen" string extra; with neither, a menu of them. */
public class MainActivity extends Activity {
  private LinearLayout buttons;
  private LinearLayout lines;
  private TextView title;
  private Screen screen;
  /** Buttons to a row; a screen with more than fit one under another raises it. */
  int columns = 1;
  private LinearLayout row;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setFitsSystemWindows(true);
    title = new TextView(this);
    title.setTextSize(20);
    root.addView(title);
    buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.VERTICAL);
    root.addView(buttons);
    lines = new LinearLayout(this);
    lines.setOrientation(LinearLayout.VERTICAL);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(lines);
    root.addView(scroll);
    setContentView(root);
    for (String line : Report.LINES) show(line);
    Report.screen = this::show;
    // A recreated activity has its launch's intent again: the link of the screen it was on is kept, for a result that
    // is still on its way.
    Uri link = state == null ? null : state.<Uri>getParcelable("link");
    if (link != null) setIntent(new Intent(getIntent()).setData(link));
    open(getIntent());
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    state.putParcelable("link", getIntent().getData());
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    open(intent);
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (screen != null) screen.resumed();
  }

  @Override
  protected void onDestroy() {
    if (screen != null) screen.close();
    Report.screen = null;
    super.onDestroy();
  }

  private void open(Intent intent) {
    Uri uri = intent.getData();
    String name = uri != null ? uri.getHost() : intent.getStringExtra("screen");
    if (screen != null) screen.close();
    screen = null;
    buttons.removeAllViews();
    columns = 1;
    row = null;
    title.setText(name == null ? "GMS fixture" : name);
    if (uri != null && uri.isHierarchical()) {
      boolean real = uri.getQueryParameter("serverClientId") != null || uri.getQueryParameter("project") != null;
      String secrets = uri.getQueryParameter("secrets");
      if ("file".equals(secrets) || real && !"plain".equals(secrets)) Report.secretsToFiles = true;
    }
    if (name != null) {
      switch (name) {
        case "availability": screen = new AvailabilityScreen(this); break;
        case "location": screen = new LocationScreen(this); break;
        case "fcm": screen = new FcmScreen(this); break;
        case "signin": {
          String path = uri == null ? "" : String.valueOf(uri.getPath());
          screen = path.equals("/auth") ? new AuthScreen(this)
              : path.equals("/webauthn") ? new PasskeyScreen(this) : new SignInScreen(this);
          break;
        }
        case "billing": screen = new BillingScreen(this); break;
        case "subscriptions": screen = new SubscriptionsScreen(this); break;
        case "programs": screen = new ProgramsScreen(this); break;
        case "integrity": screen = new IntegrityScreen(this); break;
        case "adsid": screen = new AdIdScreen(this); break;
        case "safetynet": screen = new SafetyNetScreen(this); break;
        case "wear": screen = new WearScreen(this); break;
        case "accounts": screen = new AccountsScreen(this); break;  // --play-services real's: not on the menu
        case "maps": screen = new MapsScreen(this); break;  // for --play-services real (the map loads, no tiles yet): not on the menu
        default: Report.line("screen", "unknown " + name);
      }
    }
    if (screen != null) {
      screen.open();
      return;
    }
    for (String each : new String[] {"availability", "location", "fcm", "signin", "billing", "subscriptions", "programs",
        "integrity", "adsid", "safetynet", "wear"}) {
      button(each, () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse("gmsfixture://" + each))));
    }
  }

  /** A view of a fixed height among the buttons. */
  void content(View view, int heightDp) {
    int height = Math.round(heightDp * getResources().getDisplayMetrics().density);
    buttons.addView(view, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height));
  }

  void button(String text, Runnable pressed) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    if (columns == 1) {
      buttons.addView(button);
      return;
    }
    if (row == null || row.getChildCount() == columns) {
      row = new LinearLayout(this);
      buttons.addView(row);
    }
    row.addView(button, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
  }

  private void show(String line) {
    TextView view = new TextView(this);
    view.setText(line);
    lines.addView(view);
  }

  @Override
  public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
    if (screen != null) screen.onPermissions(requestCode, grantResults);
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (screen != null) screen.onResult(requestCode, resultCode, data);
  }
}
