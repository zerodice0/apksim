package dev.apksim.gmsfixture;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * The Firebase project: fake values unless given. Later sources win: the values saved from an earlier launch,
 * gms-fixture.properties (/sdcard, the app's external files folder, its files folder), the gmsfixture:// link's query,
 * the intent's string extras.
 */
final class Config {
  static final String[] KEYS = {"projectId", "appId", "apiKey", "senderId"};
  /**
   * Well formed (FirebaseInstallations checks the shape of the key and app ID) and fake: Google refuses them, so a token
   * comes only from apksim's --fcm local.
   */
  private static final String[] FAKE = {
    "gms-fixture-fake", "1:000000000000:android:0000000000000000", "AFAKE-gms-fixture-key-not-a-real-000000",
    "000000000000"
  };

  /** intent is null in Application.onCreate. */
  private static Properties load(Context context, Intent intent) {
    Properties values = new Properties();
    SharedPreferences saved = context.getSharedPreferences("firebase-config", Context.MODE_PRIVATE);
    for (String key : KEYS) {
      String value = saved.getString(key, null);
      if (value != null) values.setProperty(key, value);
    }
    boolean given = false;
    for (File dir : new File[] {
        Environment.getExternalStorageDirectory(), context.getExternalFilesDir(null), context.getFilesDir()}) {
      if (dir == null) continue;
      File file = new File(dir, "gms-fixture.properties");
      try (InputStream in = new FileInputStream(file)) {
        values.load(in);
        given = true;
        Report.line("fcm.config", "file " + file);
      } catch (IOException e) {
        // Absent, or (on a device) a file of /sdcard that scoped storage hides from the app.
        if (file.exists()) Report.failure("fcm.config", e);
      }
    }
    if (intent != null) {
      Uri uri = intent.getData();
      for (String key : KEYS) {
        String value = intent.getStringExtra(key);
        if (value == null && uri != null && uri.isHierarchical()) value = uri.getQueryParameter(key);
        if (value != null) {
          values.setProperty(key, value);
          given = true;
        }
      }
    }
    if (given) {
      SharedPreferences.Editor edit = saved.edit();
      for (String key : KEYS) {
        String value = values.getProperty(key);
        if (value != null) edit.putString(key, value);
      }
      edit.apply();
    }
    return values;
  }

  /** Initializes the default FirebaseApp with what load() finds; in Application.onCreate only when it found anything. */
  static void initFirebase(Context context, Intent intent) {
    Properties values = load(context, intent);
    if (intent == null && values.isEmpty()) return;
    for (int i = 0; i < KEYS.length; i++) {
      if (!values.containsKey(KEYS[i])) values.setProperty(KEYS[i], FAKE[i]);
    }
    try {
      FirebaseOptions options = new FirebaseOptions.Builder()
          .setProjectId(values.getProperty("projectId"))
          .setApplicationId(values.getProperty("appId"))
          .setApiKey(values.getProperty("apiKey"))
          .setGcmSenderId(values.getProperty("senderId"))
          .build();
      for (FirebaseApp app : FirebaseApp.getApps(context)) {
        if (!app.getName().equals(FirebaseApp.DEFAULT_APP_NAME)) continue;
        if (app.getOptions().equals(options)) return;
        app.delete();
      }
      FirebaseApp.initializeApp(context, options);
      Report.line("fcm.init", "ok projectId=" + options.getProjectId() + " senderId=" + options.getGcmSenderId());
    } catch (RuntimeException e) {
      Report.failure("fcm.init", e);
    }
  }
}
