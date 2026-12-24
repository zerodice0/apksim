package dev.apksim;

import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowActivity;

/**
 * Results of activities started for one (startActivityForResult, ActivityResult APIs). The framework leaves
 * delivering them to the system, so without this a requester waits forever. In the app: the started activity's
 * setResult goes back when it finishes. Leaving the app: document and photo pickers open a Mac file panel and return
 * the file as a content:// URI (PickedFiles); anything else is cancelled, as if the user pressed Back.
 *
 * <p>A configuration change (a rotation) recreates the requester and the started activity as other objects with the
 * same controllers, so both are followed by controller, as the system follows them by token.
 */
final class ActivityResults {
  /**
   * A relaunch (a configuration change, recreate()) replaces an activity with a new instance, which is the one a result
   * then goes to, as on a device: the requester and the started activity are known by their controllers, which stay.
   */
  private record Request(ActivityController<?> controller, Activity asked, Intent intent) {
    Request(Activity requester, Intent intent) {
      this(TestActivities.controller(requester), requester, intent);
    }

    /** The requester's instance of now. */
    Activity requester() {
      return controller == null ? asked : (Activity) controller.get();
    }
  }

  private final Map<Object, Request> inApp = new IdentityHashMap<>();
  // Across apps (SystemLink): this app's requests waiting on another app's activity, by id; and this app's activities
  // the system started for another app's request, with the token their result goes back under.
  private final Map<Integer, Request> elsewhere = new java.util.HashMap<>();
  private final Map<Object, Integer> forOther = new IdentityHashMap<>();
  private int nextId = 1;
  private Request picking;
  private int pickTicket = -1;
  private boolean pickingMultiple;

  /** Whether this just-started intent was started for a result; if so it is taken off Robolectric's queue. */
  boolean claim(Activity requester, Intent next) {
    if (requester == null) return false;
    ShadowActivity.IntentForResult r = shadowOf(requester).peekNextStartedActivityForResult();
    if (r == null || !r.intent.filterEquals(next)) return false;
    shadowOf(requester).getNextStartedActivityForResult();
    return r.requestCode >= 0;  // plain startActivity is recorded too, with -1
  }

  /** An in-app activity started for a result: its result goes to the requester when it finishes. */
  void started(ActivityController<? extends Activity> c, Activity requester, Intent intent) {
    inApp.put(c, new Request(requester, intent));
  }

  /**
   * `process-death` rebuilt the activities, each with a new controller: the requests follow them, as the system keeps a
   * result for the record and not for the instance. {@code old} and {@code now} are the same activities in order.
   */
  void rebuilt(List<ActivityController<? extends Activity>> old, List<ActivityController<? extends Activity>> now) {
    Map<Object, ActivityController<?>> next = new IdentityHashMap<>();
    for (int i = 0; i < old.size(); i++) next.put(old.get(i), now.get(i));
    Map<Object, Request> followed = new IdentityHashMap<>();
    inApp.forEach((key, r) -> followed.put(next.containsKey(key) ? next.get(key) : key, follow(r, next)));
    inApp.clear();
    inApp.putAll(followed);
    elsewhere.replaceAll((id, r) -> follow(r, next));
    if (picking != null) picking = follow(picking, next);
  }

  private static Request follow(Request r, Map<Object, ActivityController<?>> next) {
    ActivityController<?> now = r.controller() == null ? null : next.get(r.controller());
    return now == null ? r : new Request(now, (Activity) now.get(), r.intent());
  }

  private static Object key(Activity a) {
    ActivityController<?> c = TestActivities.controller(a);
    return c == null ? a : c;
  }

  /** A for-result intent the system starts in another app: the id its result comes back under. */
  int elsewhere(Activity requester, Intent intent) {
    int id = nextId++;
    elsewhere.put(id, new Request(requester, intent));
    return id;
  }

  /** `system result ID CODE DATA`: another app's answer to request ID. */
  String fromElsewhere(int id, int code, Intent data) {
    Request r = elsewhere.remove(id);
    if (r == null) return "no request " + id;
    deliver(r, code, data);
    return "ok";
  }

  /** Answers other apps' requests RESULT_CANCELED, as when the activities they started go away (restart, rebuild). */
  void cancelForOthers() {
    for (int token : forOther.values()) SystemLink.result(token, Activity.RESULT_CANCELED, null);
    forOther.clear();
  }

  /** An activity started here for another app's request: its result goes back to the system under {@code token}. */
  void startedFor(Activity a, int token) {
    forOther.put(key(a), token);
  }

  void finished(Activity done) {
    Object key = key(done);
    Integer token = forOther.remove(key);
    if (token != null) {
      ShadowActivity s = shadowOf(done);
      SystemLink.result(token, s.getResultCode(), s.getResultIntent());
    }
    Request r = inApp.remove(key);
    if (r == null) return;
    ShadowActivity s = shadowOf(done);
    deliver(r, s.getResultCode(), s.getResultIntent());
  }

  /** A for-result intent no activity here handles: a picker, or cancelled. */
  void outside(Activity requester, Intent intent) {
    Request r = new Request(requester, intent);
    String action = String.valueOf(intent.getAction());
    if (action.equals("android.content.pm.action.REQUEST_PERMISSIONS")) return;  // Permissions answers these
    // --play-services sim: the screens of Play services and the Play Store (sign-in, a purchase).
    if (GmsGate.on() && dev.apksim.gms.GmsActivities.start(requester, intent, (code, data) -> deliver(r, code, data))) return;
    boolean picker = action.equals(Intent.ACTION_OPEN_DOCUMENT) || action.equals(Intent.ACTION_GET_CONTENT)
        || action.equals(Intent.ACTION_PICK) || action.equals("android.provider.action.PICK_IMAGES");
    if (picker && !SimWindow.isHeadless() && picking == null) {
      picking = r;
      pickingMultiple = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) || intent.hasExtra("android.provider.extra.PICK_IMAGES_MAX");
      String mime = intent.getType() == null ? "*/*" : intent.getType();
      String[] extra = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES);
      pickTicket = SimWindow.pickFiles(mime + (extra == null ? "" : "," + String.join(",", extra)), pickingMultiple);
      System.err.println("[apksim] file picker for " + action + " (" + mime + "); or answer with `pick FILE...` / `pick cancel`");
      return;
    }
    if (picker && SimWindow.isHeadless() && picking == null) {
      picking = r;
      pickingMultiple = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
      System.err.println("[apksim] file picker waiting: answer with `pick FILE...` or `pick cancel`");
      return;
    }
    System.err.println("[apksim] no activity for " + intent + ": answered RESULT_CANCELED");
    deliver(r, Activity.RESULT_CANCELED, null);
  }

  /**
   * Forgets every pending request without answering it, and closes a file panel still open: `restart` destroyed the
   * activities that asked, and the next screen's requests must not queue behind theirs.
   */
  void clear() {
    inApp.clear();
    elsewhere.clear();
    cancelForOthers();
    if (pickTicket >= 0) SimWindow.dismissPick();
    pickTicket = -1;
    picking = null;
  }

  /** Polled each loop turn: the Mac panel's answer. */
  boolean isPending() {
    return picking != null && pickTicket >= 0;
  }

  void tick() {
    if (picking == null || pickTicket < 0) return;
    String paths = SimWindow.pickResult(pickTicket);
    if (paths == null) return;
    pickTicket = -1;
    answerPick(paths.isEmpty() ? List.of() : List.of(paths.split("\n")));
  }

  /** pick FILE... | pick cancel: answers a waiting picker from the control channel. */
  String pick(String[] a) {
    if (picking == null) return "no picker is waiting";
    List<String> files = new ArrayList<>();
    for (int i = 1; i < a.length; i++) if (!a[i].equals("cancel")) files.add(Storage.absolute(a[i]).toString());
    if (pickTicket >= 0) SimWindow.dismissPick();
    pickTicket = -1;
    return answerPick(files);
  }

  private String answerPick(List<String> paths) {
    Request r = picking;
    picking = null;
    if (paths.isEmpty()) {
      deliver(r, Activity.RESULT_CANCELED, null);
      return "cancelled";
    }
    List<Uri> uris = new ArrayList<>();
    for (String p : paths) {
      Path file = Path.of(p);
      if (!Files.isReadable(file)) {
        // The launcher's macOS sandbox keeps the app out of ~/Documents and ~/Desktop, file panel or not.
        System.err.println("[apksim] cannot read " + p + " (the sandbox blocks ~/Documents and ~/Desktop; use Downloads)");
        continue;
      }
      uris.add(PickedFiles.add(file));
      if (!pickingMultiple) break;
    }
    if (uris.isEmpty()) {
      deliver(r, Activity.RESULT_CANCELED, null);
      return "nothing readable picked: cancelled";
    }
    Intent data = new Intent().setData(uris.get(0)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    if (uris.size() > 1 || pickingMultiple) {
      ClipData clip = ClipData.newRawUri("picked", uris.get(0));
      for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
      data.setClipData(clip);
    }
    deliver(r, Activity.RESULT_OK, data);
    return "picked " + uris;
  }

  private static void deliver(Request r, int code, Intent data) {
    Activity requester = r.requester();
    if (requester.isDestroyed()) return;
    shadowOf(requester).receiveResult(r.intent(), code, data);
  }

  /** What {@code a} is now: the instance its controller has, another one after a recreation. */
  static Activity current(Activity a) {
    ActivityController<?> c = TestActivities.controller(a);
    return c == null ? a : c.get();
  }
}
