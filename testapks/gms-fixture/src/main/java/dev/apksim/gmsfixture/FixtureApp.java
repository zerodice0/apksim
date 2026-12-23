package dev.apksim.gmsfixture;

import android.app.Application;

public class FixtureApp extends Application {
  @Override
  public void onCreate() {
    super.onCreate();
    // A process started for a message needs Firebase before the messaging service runs.
    Config.initFirebase(this, null);
  }
}
