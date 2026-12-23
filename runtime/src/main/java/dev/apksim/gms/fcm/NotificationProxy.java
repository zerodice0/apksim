package dev.apksim.gms.fcm;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Notification delegation, "proxied notifications" (docs/internals/play-services.md "FCM"): an app lets Play services
 * post its FCM notification messages ({@code NotificationManager.setNotificationDelegate}, which firebase-messaging does
 * by default), and Play services then posts one itself and gives the app nothing: no broadcast, no
 * {@code onMessageReceived}. It does so for a message the sender asked to have proxied ({@code proxy: ALLOW}), or, the
 * default, one whose high priority was lowered on the way to the device. An app that asked for it
 * ({@code setRetainProxiedNotifications}) reads the messages posted for it later (what 5).
 *
 * <p>Kept in the data slot, as a device keeps them past the app's process: the delegate and the retention in
 * {@code <slot>.device/gms/fcm-proxy.properties}, the messages still to be read in {@code gms/private} (recordings leave
 * them out: a message may hold anything). In memory in a test run.
 */
public final class NotificationProxy {
  private static final int MAX_RETAINED = 100;
  /** For a message without an ID. */
  private static final AtomicInteger POSTED = new AtomicInteger();
  private static final String FALLBACK_CHANNEL = "fcm_fallback_notification_channel";

  private final Gms gms;
  private Path settingsFile; // null in a test run
  private Path retainedFile;
  private Properties settings; // null until first used
  private final ArrayDeque<Intent> retained = new ArrayDeque<>();

  private NotificationProxy(Gms gms) {
    this.gms = gms;
  }

  private static NotificationProxy of(Gms gms) {
    return gms.state(NotificationProxy.class, () -> new NotificationProxy(gms));
  }

  /** {@code NotificationManager.getNotificationDelegate()} with the stand-in on: {@code otherwise} without it. */
  public static String delegate(String otherwise) {
    Gms gms = Gms.current();
    if (gms == null) return otherwise;
    NotificationProxy proxy = of(gms);
    synchronized (proxy) {
      return proxy.settings().getProperty("delegate");
    }
  }

  /** {@code NotificationManager.setNotificationDelegate}: kept for the slot's later launches. */
  public static void delegateSet(String pkg) {
    Gms gms = Gms.current();
    if (gms != null) of(gms).set("delegate", pkg);
  }

  /** {@code Rpc.setRetainProxiedNotifications} (what 4). */
  static void retain(Gms gms, boolean retain) {
    NotificationProxy proxy = of(gms);
    synchronized (proxy) {
      proxy.set("retention", retain ? "true" : null);
      if (!retain && !proxy.retained.isEmpty()) {
        proxy.retained.clear();
        proxy.save();
      }
    }
  }

  /** The answer to what 5: the oldest proxied message the app has not read, as {@code notification_data}, or nothing. */
  static Bundle next(Gms gms) {
    NotificationProxy proxy = of(gms);
    Bundle data = new Bundle();
    synchronized (proxy) {
      proxy.settings();
      Intent message = proxy.retained.poll();
      if (message != null) {
        data.putParcelable("notification_data", message);
        proxy.save();
      }
    }
    return data;
  }

  /**
   * Posts the message of a RECEIVE broadcast as Play services would instead of giving it to the app, if this one is
   * proxied: a notification message of an app that delegates to Play services, not marked {@code proxy: DENY}
   * ({@code gcm.n.dnp}), whose sender allows it or whose priority was lowered. False leaves it to be delivered. Main
   * thread.
   */
  public static boolean take(Intent receive, boolean allow) {
    Gms gms = Gms.current();
    Bundle extras = receive.getExtras();
    if (gms == null || extras == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
    if (!"1".equals(notificationValue(extras, "e")) || "1".equals(notificationValue(extras, "noui"))
        || "1".equals(notificationValue(extras, "dnp"))) {
      return false;
    }
    boolean lowered = "high".equals(extras.getString("google.original_priority"))
        && "normal".equals(extras.getString("google.delivered_priority"));
    if (!allow && !lowered) return false;
    Application app = gms.app();
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    // Without POST_NOTIFICATIONS nothing can be posted for the app: the message goes to it.
    if (!GmsGate.GMS.equals(manager.getNotificationDelegate()) || !manager.areNotificationsEnabled()) return false;
    NotificationProxy proxy = of(gms);
    try {
      proxy.post(app, manager, extras);
    } catch (RuntimeException e) {
      gms.log("fcm", "cannot proxy a notification, the app gets the message: " + e);
      return false;
    }
    synchronized (proxy) {
      if ("true".equals(proxy.settings().getProperty("retention"))) {
        proxy.retained.add(new Intent(receive));
        while (proxy.retained.size() > MAX_RETAINED) proxy.retained.poll();
        proxy.save();
      }
    }
    gms.log("fcm", "a notification message was proxied: posted for the app, which was not given it");
    return true;
  }

  /** A {@code gcm.n.NAME} extra, or its older spelling {@code gcm.notification.NAME}; null without it. */
  private static String notificationValue(Bundle extras, String name) {
    String value = extras.getString("gcm.n." + name);
    return value != null ? value : extras.getString("gcm.notification." + name);
  }

  // The notification, as firebase-messaging's own CommonNotificationBuilder reads the message and the app's manifest.

  private void post(Application app, NotificationManager manager, Bundle extras) {
    Bundle meta = metaData(app);
    Resources resources = app.getResources();
    Notification.Builder builder = new Notification.Builder(app, channel(app, manager, meta, extras));
    String title = localized(app, extras, "title");
    if (title != null) builder.setContentTitle(title);
    String body = localized(app, extras, "body");
    if (body != null) {
      builder.setContentText(body);
      builder.setStyle(new Notification.BigTextStyle().bigText(body));
    }
    builder.setSmallIcon(icon(app, resources, meta, notificationValue(extras, "icon")));
    int color = color(app, meta, notificationValue(extras, "color"));
    if (color != 0) builder.setColor(color);
    builder.setAutoCancel(!"true".equals(notificationValue(extras, "sticky"))
        && !"1".equals(notificationValue(extras, "sticky")));
    // Its own tag and request code, from the message's ID: the clock the library's come from can stand still while
    // several messages are posted.
    String id = extras.getString("google.message_id");
    String own = id != null ? id : "n" + POSTED.incrementAndGet();
    builder.setContentIntent(contentIntent(app, extras, own.hashCode()));
    String tag = notificationValue(extras, "tag");
    manager.notify(tag != null ? tag : "FCM-Notification:" + own, 0, builder.build());
  }

  private static Bundle metaData(Application app) {
    try {
      ApplicationInfo info = app.getPackageManager().getApplicationInfo(app.getPackageName(), PackageManager.GET_META_DATA);
      return info.metaData != null ? info.metaData : Bundle.EMPTY;
    } catch (PackageManager.NameNotFoundException e) {
      return Bundle.EMPTY;
    }
  }

  private static String channel(Application app, NotificationManager manager, Bundle meta, Bundle extras) {
    for (String id : new String[] {notificationValue(extras, "android_channel_id"),
        meta.getString("com.google.firebase.messaging.default_notification_channel_id")}) {
      if (id != null && manager.getNotificationChannel(id) != null) return id;
    }
    if (manager.getNotificationChannel(FALLBACK_CHANNEL) == null) {
      int label = app.getResources().getIdentifier("fcm_fallback_notification_channel_label", "string",
          app.getPackageName());
      manager.createNotificationChannel(new NotificationChannel(FALLBACK_CHANNEL,
          label != 0 ? app.getString(label) : "Misc", NotificationManager.IMPORTANCE_DEFAULT));
    }
    return FALLBACK_CHANNEL;
  }

  /** {@code gcm.n.NAME}, or the string resource of {@code NAME_loc_key} with {@code NAME_loc_args}; null without. */
  private static String localized(Application app, Bundle extras, String name) {
    String literal = notificationValue(extras, name);
    if (literal != null && !literal.isEmpty()) return literal;
    String key = notificationValue(extras, name + "_loc_key");
    if (key == null) return null;
    int id = app.getResources().getIdentifier(key, "string", app.getPackageName());
    if (id == 0) return null;
    String args = notificationValue(extras, name + "_loc_args");
    try {
      if (args == null) return app.getString(id);
      JSONArray array = new JSONArray(args);
      Object[] values = new Object[array.length()];
      for (int i = 0; i < values.length; i++) values[i] = array.getString(i);
      return app.getString(id, values);
    } catch (JSONException | java.util.IllegalFormatException e) {
      return app.getString(id);
    }
  }

  /** The named drawable or mipmap, else the manifest's default, else the app's icon. */
  private static int icon(Application app, Resources resources, Bundle meta, String name) {
    if (name != null) {
      for (String type : new String[] {"drawable", "mipmap"}) {
        int id = resources.getIdentifier(name, type, app.getPackageName());
        if (id != 0) return id;
      }
    }
    int id = meta.getInt("com.google.firebase.messaging.default_notification_icon", 0);
    if (id != 0) return id;
    id = app.getApplicationInfo().icon;
    return id != 0 ? id : android.R.drawable.sym_def_app_icon;
  }

  private static int color(Application app, Bundle meta, String color) {
    if (color != null) {
      try {
        return Color.parseColor(color);
      } catch (IllegalArgumentException e) {
        // the library logs it and takes the default
      }
    }
    int id = meta.getInt("com.google.firebase.messaging.default_notification_color", 0);
    if (id == 0) return 0;
    try {
      return app.getColor(id);
    } catch (Resources.NotFoundException e) {
      return 0;
    }
  }

  /** What a tap opens: the click action or link, else the launcher activity, with the message's data as extras. */
  private static PendingIntent contentIntent(Application app, Bundle extras, int request) {
    Intent open = null;
    String action = notificationValue(extras, "click_action");
    if (action != null) open = new Intent(action).setPackage(app.getPackageName());
    if (open == null) {
      String link = notificationValue(extras, "link_android");
      if (link == null) link = notificationValue(extras, "link");
      if (link != null) open = new Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(app.getPackageName());
    }
    if (open == null) open = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
    if (open == null) return null;
    open.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
    Bundle data = new Bundle(extras);
    for (String key : extras.keySet()) {
      if (key.startsWith("gcm.n.") || key.startsWith("gcm.notification.")) data.remove(key);
    }
    open.putExtras(data);
    return PendingIntent.getActivity(app, request, open, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
  }

  // The slot's files.

  private Properties settings() {
    if (settings != null) return settings;
    settings = new Properties();
    Path dir = gms.dir();
    if (dir == null) return settings;
    settingsFile = dir.resolve("fcm-proxy.properties");
    retainedFile = dir.resolve("private").resolve("fcm-proxied.json");
    try (Reader in = Files.newBufferedReader(settingsFile, StandardCharsets.UTF_8)) {
      settings.load(in);
    } catch (NoSuchFileException e) {
      // nothing delegated yet
    } catch (IOException | IllegalArgumentException e) {
      gms.log("fcm", "cannot read " + settingsFile + ": " + e);
    }
    try {
      JSONArray messages = new JSONArray(Files.readString(retainedFile));
      for (int i = 0; i < messages.length(); i++) retained.add(message(messages.getJSONArray(i)));
    } catch (NoSuchFileException e) {
      // nothing proxied waits
    } catch (IOException | JSONException | IllegalArgumentException e) {
      gms.log("fcm", "cannot read " + retainedFile + ": " + e.getClass().getName()); // never its text
    }
    return settings;
  }

  private synchronized void set(String key, String value) {
    Object old = value == null ? settings().remove(key) : settings().setProperty(key, value);
    if (java.util.Objects.equals(old, value) || settingsFile == null) return;
    try {
      Path temp = settingsFile.resolveSibling(settingsFile.getFileName() + ".tmp");
      try (Writer out = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
        settings.store(out, null);
      }
      Files.move(temp, settingsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      gms.log("fcm", "cannot save " + settingsFile + ": " + e);
    }
  }

  /** The messages still to be read, for this user alone. */
  private void save() {
    if (retainedFile == null) return;
    try {
      JSONArray messages = new JSONArray();
      for (Intent message : retained) messages.put(json(message.getExtras()));
      Path folder = retainedFile.getParent();
      Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      Path temp = Files.createTempFile(folder, "fcm-proxied", ".tmp");
      Files.writeString(temp, messages.toString());
      Files.move(temp, retainedFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException | JSONException e) {
      gms.log("fcm", "cannot save " + retainedFile + ": " + e.getClass().getName());
    }
  }

  /** A RECEIVE broadcast's extras as [key, type, value] triples, so that each keeps its type. */
  private static JSONArray json(Bundle extras) throws JSONException {
    JSONArray out = new JSONArray();
    for (String key : extras.keySet()) {
      Object value = extras.get(key);
      switch (value) {
        case String s -> out.put(new JSONArray().put(key).put("s").put(s));
        case Long n -> out.put(new JSONArray().put(key).put("l").put(n.longValue()));
        case Integer n -> out.put(new JSONArray().put(key).put("i").put(n.intValue()));
        case byte[] b -> out.put(new JSONArray().put(key).put("b").put(Base64.getEncoder().encodeToString(b)));
        case null, default -> {
          // none of the message's
        }
      }
    }
    return out;
  }

  private Intent message(JSONArray entries) throws JSONException {
    Intent message = new Intent("com.google.android.c2dm.intent.RECEIVE").setPackage(gms.app().getPackageName());
    for (int i = 0; i < entries.length(); i++) {
      JSONArray entry = entries.getJSONArray(i);
      String key = entry.getString(0);
      switch (entry.getString(1)) {
        case "l" -> message.putExtra(key, entry.getLong(2));
        case "i" -> message.putExtra(key, entry.getInt(2));
        case "b" -> message.putExtra(key, Base64.getDecoder().decode(entry.getString(2)));
        default -> message.putExtra(key, entry.getString(2));
      }
    }
    return message;
  }
}
