package dev.apksim.gmsfixture;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import com.google.android.gms.auth.api.identity.SaveAccountLinkingTokenRequest;

/** The app's own consent screen of account linking: agreeing returns its code as EXTRA_TOKEN. */
public final class LinkConsentActivity extends Activity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setFitsSystemWindows(true);
    column.addView(button("Allow linking", () -> {
      setResult(RESULT_OK, new Intent().putExtra(SaveAccountLinkingTokenRequest.EXTRA_TOKEN, "fixture-auth-code"));
      finish();
    }));
    column.addView(button("Refuse linking", () -> {
      setResult(RESULT_CANCELED);
      finish();
    }));
    setContentView(column);
  }

  private Button button(String text, Runnable pressed) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    return button;
  }
}
