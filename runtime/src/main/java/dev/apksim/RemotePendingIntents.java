package dev.apksim;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.fakes.RoboIntentSender;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPendingIntent;
import org.robolectric.util.ReflectionHelpers;

/**
 * PendingIntents across apps (docs/multi-app.md): on a device a PendingIntent is a token the system holds, so another
 * app that gets one can have it sent as the app that made it. Robolectric writes into a Parcel only its number in a list
 * of this process, which in another instance names some other PendingIntent, or none.
 *
 * <p>A running instance's PendingIntent (the shadow below) marks the Parcel item it writes. When {@link RemoteBinders}
 * sends a marked item, the PendingIntent goes as {creator package and uid, a random id, kind, flags}, and the creator
 * keeps the original under the id. The receiving app gets a PendingIntent of its own that stands for it. Sending that,
 * or starting its IntentSender for a result, hands a request (a made-up intent for the creator's package, with the id,
 * the fill-in intent and the flags) to the system, as any intent for another app: `start` for an activity, so that app
 * comes forward and a result comes back the usual way, `broadcast` for a broadcast or a service, which shows nothing.
 * The creator looks the id up and sends its own original, so the intent runs with the creator's permissions (an activity
 * that is not exported starts), with the fill-in merged only into a mutable one.
 *
 * <p>Not done: a creator that was restarted has forgotten its ids (the send does nothing, a result comes back cancelled);
 * the sender's URI grants in a fill-in intent are not passed on; cancel() by the receiving app does nothing, as a device
 * refuses it.
 */
final class RemotePendingIntents {
  /** The action of a request to send, and the scheme of its data, which holds the id. */
  private static final String ACTION = "dev.apksim.system.SEND", SCHEME = "apksim-send";
  private static final String FILL_IN = "dev.apksim.system.fillIn", MASK = "dev.apksim.system.flagsMask",
      VALUES = "dev.apksim.system.flagsValues";
  private static final int ACTIVITY = 0, BROADCAST = 1, SERVICE = 2, FOREGROUND_SERVICE = 3;

  /** A PendingIntent as another app knows it. */
  private record Ref(String pkg, int uid, long id, int kind, int flags) {}

  /** Marked Parcel items (ShadowParcel's FakeEncodedItem, which compares by identity) and their PendingIntents. */
  private static final Map<Object, PendingIntent> marked = Collections.synchronizedMap(new WeakHashMap<>());
  /** The PendingIntents of this app another app holds, by id (random: only a holder can have one sent), and back. */
  private static final Map<Long, PendingIntent> originals = new ConcurrentHashMap<>();
  private static final Map<PendingIntent, Long> ids = new IdentityHashMap<>();
  /** Another app's PendingIntents received here: their number in Robolectric's list of parcelled ones. */
  private static final Map<Ref, Integer> received = new ConcurrentHashMap<>();
  private static final SecureRandom random = new SecureRandom();

  private RemotePendingIntents() {}

  // ---------------------------------------------------------------- in a Parcel

  static PendingIntent marked(Object item) {
    return marked.get(item);
  }

  static void mark(Object item, PendingIntent pi) {
    marked.put(item, pi);
  }

  /** A marked item's PendingIntent, as it goes to another app. */
  static void write(DataOutputStream o, PendingIntent pi) throws IOException {
    Ref ref = ref(pi);
    o.writeUTF(ref.pkg());
    o.writeInt(ref.uid());
    o.writeLong(ref.id());
    o.writeByte(ref.kind());
    o.writeInt(ref.flags());
  }

  /** What {@link #write} wrote: this app's own original again, or one that stands for the other app's. */
  static PendingIntent read(DataInputStream in) throws IOException {
    Ref ref = new Ref(in.readUTF(), in.readInt(), in.readLong(), in.readByte(), in.readInt());
    if (ref.pkg().equals(own())) {
      PendingIntent mine = originals.get(ref.id());
      if (mine != null) return mine;
    }
    Integer at = received.get(ref);
    if (at != null) return ShadowSharedPendingIntent.parcelled(at);
    PendingIntent pi = standIn(ref);
    received.put(ref, number(pi));
    return pi;
  }

  /** The number Robolectric's Parcel holds for a PendingIntent of this process. */
  static int number(PendingIntent pi) {
    Parcel p = Parcel.obtain();
    try {
      ShadowPendingIntent.writePendingIntentOrNullToParcel(pi, p);
      p.setDataPosition(0);
      return p.readInt();
    } finally {
      p.recycle();
    }
  }

  private static Ref ref(PendingIntent pi) {
    ShadowSharedPendingIntent s = Shadow.extract(pi);
    if (s.remote != null) return s.remote;
    long id;
    synchronized (ids) {
      id = ids.computeIfAbsent(pi, k -> random.nextLong());
    }
    originals.put(id, pi);
    int kind = s.isBroadcast() ? BROADCAST : s.isService() ? SERVICE : s.isForegroundService() ? FOREGROUND_SERVICE : ACTIVITY;
    return new Ref(own(), android.os.Process.myUid(), id, kind, s.getFlags());
  }

  private static PendingIntent standIn(Ref ref) {
    PendingIntent pi = ReflectionHelpers.callConstructor(PendingIntent.class);
    try {
      ReflectionHelpers.setField(pi, "mTarget", ReflectionHelpers.createNullProxy(Class.forName("android.content.IIntentSender")));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
    ShadowSharedPendingIntent s = Shadow.extract(pi);
    s.remote = ref;
    // What Robolectric's getters read.
    ReflectionHelpers.setField(ShadowPendingIntent.class, s, "savedIntents", new Intent[] {request(ref, null, 0, 0)});
    ReflectionHelpers.setField(ShadowPendingIntent.class, s, "savedContext", RuntimeEnvironment.getApplication());
    ReflectionHelpers.setField(ShadowPendingIntent.class, s, "flags", ref.flags());
    s.setCreatorPackage(ref.pkg());
    s.setCreatorUid(ref.uid());
    return pi;
  }

  private static String own() {
    return RuntimeEnvironment.getApplication().getPackageName();
  }

  // ---------------------------------------------------------------- the app that holds one

  /** The IntentSender's PendingIntent when another app made it, or null. */
  static ShadowSharedPendingIntent others(android.content.IntentSender sender) {
    return sender instanceof RoboIntentSender r && Shadow.extract(r.getPendingIntent()) instanceof ShadowSharedPendingIntent s
        && s.remote != null ? s : null;
  }

  private static Intent request(Ref ref, Intent fillIn, int flagsMask, int flagsValues) {
    Intent out = new Intent(ACTION, Uri.fromParts(SCHEME, Long.toHexString(ref.id()), null))
        .setComponent(new ComponentName(ref.pkg(), "dev.apksim.system.PendingIntent"))
        .putExtra(MASK, flagsMask).putExtra(VALUES, flagsValues);
    if (fillIn != null) out.putExtra(FILL_IN, new Intent(fillIn));
    return out;
  }

  static boolean isRequest(Intent intent) {
    return ACTION.equals(intent.getAction()) && SCHEME.equals(intent.getScheme());
  }

  /** Has the creator send it, with no result: PendingIntent.send, Context.startIntentSender. */
  private static void send(Ref ref, Intent fillIn, int flagsMask, int flagsValues) throws PendingIntent.CanceledException {
    SystemLink.Peer peer = SystemLink.peer(ref.pkg());
    if (peer == null) throw new PendingIntent.CanceledException("no app " + ref.pkg() + " runs beside this one");
    Intent request = request(ref, fillIn, flagsMask, flagsValues);
    if (ref.kind() == ACTIVITY) SystemLink.start(0, request, request.getComponent());
    else SystemLink.send("broadcast " + SystemLink.encode(request) + " " + peer.apk());
  }

  // ---------------------------------------------------------------- the app that made it

  /**
   * A request another app's system command carried here: sends this app's original as this app. TOKEN, when not 0, is
   * the request a result goes back under, from the activity this starts.
   */
  static String run(Context app, int token, Intent request) {
    String refused = null;
    boolean activity = false;
    try {
      PendingIntent pi = originals.get(Long.parseUnsignedLong(request.getData().getSchemeSpecificPart(), 16));
      if (pi == null) {
        refused = "no such PendingIntent here (the app was restarted since it made it)";
      } else {
        ShadowPendingIntent s = Shadow.extract(pi);
        activity = s.isActivity();
        Intent[] saved = s.getSavedIntents();
        Intent own = saved[saved.length - 1];
        Intent merged = new Intent(own);
        if (!s.isImmutable()) {
          request.setExtrasClassLoader(app.getClassLoader());
          Intent fillIn = request.getParcelableExtra(FILL_IN, Intent.class);
          if (fillIn != null) merged.fillIn(fillIn, s.getFlags());
          int mask = request.getIntExtra(MASK, 0) & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION
              | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
              | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
          merged.setFlags((merged.getFlags() & ~mask) | (request.getIntExtra(VALUES, 0) & mask));
        }
        if (activity) {
          merged.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
          merged.removeExtra(SystemLink.TOKEN_EXTRA);
          if (token != 0) {
            merged.putExtra(SystemLink.TOKEN_EXTRA, token);
            merged.putExtra(SystemLink.CALLER_EXTRA, request.getStringExtra(SystemLink.CALLER_EXTRA));
          }
        }
        // Robolectric sends the saved intents themselves: the merged copy stands in for the last one while it does.
        saved[saved.length - 1] = merged;
        try {
          pi.send();
        } finally {
          saved[saved.length - 1] = own;
        }
        // A result comes only from an activity of this app.
        ComponentName c = merged.getComponent();
        if (token != 0 && (!activity || c != null && !c.getPackageName().equals(own()))) {
          SystemLink.result(token, android.app.Activity.RESULT_CANCELED, null);
        }
      }
    } catch (PendingIntent.CanceledException e) {
      refused = "the PendingIntent was cancelled";
    } catch (RuntimeException e) {
      refused = e.toString();
    }
    if (refused == null) return "ok";
    if (token != 0) SystemLink.result(token, android.app.Activity.RESULT_CANCELED, null);
    return "error: " + refused;
  }

  // ---------------------------------------------------------------- the shadow

  /**
   * Running instances only (SimRunner adds it outside test runs): marks what it writes into a Parcel, and stands for
   * another app's when {@link #remote} is set.
   */
  @Implements(PendingIntent.class)
  public static class ShadowSharedPendingIntent extends ShadowPendingIntent {
    @RealObject private PendingIntent self;
    private Ref remote;

    static PendingIntent parcelled(int number) {
      Parcel p = Parcel.obtain();
      try {
        p.writeInt(number);
        p.setDataPosition(0);
        return ShadowPendingIntent.readPendingIntentOrNullFromParcel(p);
      } finally {
        p.recycle();
      }
    }

    @Implementation
    @Override
    protected void writeToParcel(Parcel out, int flags) {
      int at = out.dataPosition();
      super.writeToParcel(out, flags);
      PendingIntent pi = self;
      RemoteBinders.mark(out, at, item -> mark(item, pi));
    }

    @Implementation
    public static void writePendingIntentOrNullToParcel(PendingIntent sender, Parcel out) {
      int at = out.dataPosition();
      ShadowPendingIntent.writePendingIntentOrNullToParcel(sender, out);
      if (sender != null) RemoteBinders.mark(out, at, item -> mark(item, sender));
    }

    /** Every other send() of Robolectric's comes here. */
    @Implementation
    @Override
    protected void send(Context context, int code, Intent intent, PendingIntent.OnFinished onFinished, Handler handler,
        String requiredPermission, Bundle options) throws PendingIntent.CanceledException {
      if (remote == null) {
        super.send(context, code, intent, onFinished, handler, requiredPermission, options);
        return;
      }
      RemotePendingIntents.send(remote, intent, 0, 0);
      if (onFinished != null) {
        Intent sent = intent == null ? new Intent() : intent;
        (handler != null ? handler : new Handler(Looper.getMainLooper()))
            .post(() -> onFinished.onSendFinished(self, sent, code, null, null));
      }
    }

    /** Context.startIntentSender of another app's. */
    void start(Intent fillIn, int flagsMask, int flagsValues) throws android.content.IntentSender.SendIntentException {
      try {
        RemotePendingIntents.send(remote, fillIn, flagsMask, flagsValues);
      } catch (PendingIntent.CanceledException e) {
        throw new android.content.IntentSender.SendIntentException(e);
      }
    }

    /**
     * startIntentSenderForResult of another app's: the request is started for the result as this activity's own
     * intent would be, so the result finds its request code.
     */
    void startForResult(android.app.Activity activity, int requestCode, Intent fillIn, int flagsMask, int flagsValues,
        Bundle options) throws android.content.IntentSender.SendIntentException {
      if (remote.kind() != ACTIVITY) start(fillIn, flagsMask, flagsValues);
      else activity.startActivityForResult(request(remote, fillIn, flagsMask, flagsValues), requestCode, options);
    }

    @Implementation
    @Override
    protected void cancel() {
      if (remote == null) super.cancel();
    }

    @Implementation
    @Override
    public boolean isActivity() {
      return remote == null ? super.isActivity() : remote.kind() == ACTIVITY;
    }

    @Implementation
    @Override
    public boolean isBroadcast() {
      return remote == null ? super.isBroadcast() : remote.kind() == BROADCAST;
    }

    @Implementation
    @Override
    public boolean isService() {
      return remote == null ? super.isService() : remote.kind() == SERVICE;
    }

    @Implementation
    @Override
    public boolean isForegroundService() {
      return remote == null ? super.isForegroundService() : remote.kind() == FOREGROUND_SERVICE;
    }

    /** Two from the same original are equal, as two proxies of one of the system's records are. */
    @Implementation
    @Override
    public boolean equals(Object o) {
      if (remote == null) return super.equals(o);
      return o == self || o instanceof PendingIntent other && Shadow.extract(other) instanceof ShadowSharedPendingIntent s
          && s.remote != null && s.remote.id() == remote.id() && s.remote.pkg().equals(remote.pkg());
    }

    @Implementation
    @Override
    public int hashCode() {
      return remote == null ? super.hashCode() : Long.hashCode(remote.id());
    }

    /**
     * --play-services real: Play services accepts an auth delegate's PendingIntent only from a Google app's uid, and
     * Robolectric leaves this app's own at 0.
     */
    @Implementation
    @Override
    protected int getCreatorUid() {
      int uid = super.getCreatorUid();
      return uid == 0 && GmsGate.real() ? android.os.Process.myUid() : uid;
    }
  }
}
