package dev.apksim.gmsfixture.oldfcm;

import android.app.Application;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;

/** A made-up Firebase project: with --fcm local nothing has to know it. */
public class OldFcmApp extends Application {
  static final String SENDER = "000000000000";

  @Override
  public void onCreate() {
    super.onCreate();
    FirebaseApp.initializeApp(this, new FirebaseOptions.Builder()
        .setApplicationId("1:" + SENDER + ":android:0000000000000000")
        .setApiKey("AFAKE-gms-fixture-key-not-a-real-000000")
        .setProjectId("gms-fixture-fake")
        .setGcmSenderId(SENDER)
        .build());
  }
}
