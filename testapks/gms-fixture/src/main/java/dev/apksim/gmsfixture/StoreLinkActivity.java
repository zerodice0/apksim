package dev.apksim.gmsfixture;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** Opens the link it was given and finishes at once, as an app's link redirector does. */
public class StoreLinkActivity extends Activity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(getIntent().getStringExtra("link"))));
    finish();
  }
}
