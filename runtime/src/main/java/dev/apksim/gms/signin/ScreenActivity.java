package dev.apksim.gms.signin;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Bundle;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import dev.apksim.gms.Gms;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * A screen of the sign-in APIs, as a dialog-themed activity over the app's, which is paused while it is up, as Play
 * services' screens do on a device. What it shows and how far the user is are its {@link Screens.Page}'s, so a
 * recreated instance (a rotation) goes on where the last one was and the answer reaches the app.
 */
public final class ScreenActivity extends Activity {
  private Screens.Page page;

  /**
   * A device's screens are in Play services' process: the app's ActivityLifecycleCallbacks hear nothing of them. Called
   * before this activity's onCreate, which is where the framework starts telling them.
   */
  public static void hide(Activity activity) {
    if (!(activity instanceof ScreenActivity)) return;
    Application nobody = new Application();
    ReflectionHelpers.callInstanceMethod(ContextWrapper.class, nobody, "attachBaseContext",
        ClassParameter.from(Context.class, activity.getBaseContext()));
    ReflectionHelpers.setField(Activity.class, activity, "mApplication", nobody);
  }

  @Override
  protected void onCreate(Bundle state) {
    setTheme(android.R.style.Theme_Material_Light_Dialog_NoActionBar);
    super.onCreate(state);
    Gms gms = Gms.current();
    page = gms == null ? null : Screens.find(gms, getIntent());
    if (page == null || !page.shownBy(this, state == null)) {
      finish();
      return;
    }
    draw();
  }

  void draw() {
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    float density = getResources().getDisplayMetrics().density;
    int pad = Math.round(20 * density);
    column.setPadding(pad, pad, pad, pad / 2);
    page.build(this, column);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(column);
    setContentView(scroll);
    Window window = getWindow();
    window.setLayout(Math.min(Math.round(360 * density), getResources().getDisplayMetrics().widthPixels - pad),
        ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    if (page != null) page.result(resultCode, data);
  }

  @Override
  protected void onDestroy() {
    if (page != null) page.gone(this);
    super.onDestroy();
  }
}
