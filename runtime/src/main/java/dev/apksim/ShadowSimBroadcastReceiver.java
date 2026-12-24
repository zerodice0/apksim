package dev.apksim;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowBroadcastPendingResult;
import org.robolectric.shadows.ShadowBroadcastReceiver;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/**
 * One {@code PendingResult} per delivery. Robolectric's ordered broadcasts set a receiver's pending result when the
 * delivery is queued, not when it runs, and keep it on the receiver object: two broadcasts queued to one receiver
 * before either ran both finished the second's result, and the second delivery's {@code finish()} threw "Broadcast
 * already finished", which ended the app (issue 452; the tab shell's own case was issue 412). Ordered results are
 * kept in the order they were set, and each ordered delivery puts its own back before it runs. Other results are not
 * kept: a plain broadcast's is set in the delivery itself, just before the receiver runs, and a sticky one's at
 * registration, around a direct call of the receiver; a delivery that finds the result it was just given takes none
 * from the queue. Sends from several threads at once may still pair results with the wrong delivery (set and post
 * are two steps in Robolectric); each is finished once all the same.
 */
@Implements(value = BroadcastReceiver.class, isInAndroidSdk = false)
public class ShadowSimBroadcastReceiver extends ShadowBroadcastReceiver {
  @RealObject private BroadcastReceiver realReceiver;
  private final ArrayDeque<BroadcastReceiver.PendingResult> queued = new ArrayDeque<>();

  @ForType(BroadcastReceiver.class)
  interface Real {
    @Direct
    void setPendingResult(BroadcastReceiver.PendingResult result);
  }

  /** The receivers registered as the app was installed, among them Robolectric's for the manifest's <receiver>s. */
  private static volatile List<ShadowApplication.Wrapper> installed = List.of();

  /** Before the app's providers and onCreate register their own (InstallState). */
  static void installed(Application app) {
    installed = Shadows.shadowOf(app).getRegisteredReceivers();
  }

  /**
   * Whether {@code receiver} is the one Robolectric registered for a <receiver>: the last of its class registered at
   * install (Robolectric registers them after attachBaseContext). A receiver the app registers itself is not.
   */
  static boolean declared(BroadcastReceiver receiver) {
    if (!RemoteBroadcasts.manifestReceivers(RuntimeEnvironment.getApplication())
        .containsKey(receiver.getClass().getName())) return false;
    BroadcastReceiver last = null;
    for (ShadowApplication.Wrapper w : installed) {
      if (w.broadcastReceiver.getClass() == receiver.getClass()) last = w.broadcastReceiver;
    }
    return last == receiver;
  }

  /** The result of the plain or sticky delivery that is about to run, if one was just set. */
  private volatile BroadcastReceiver.PendingResult given;

  @Implementation
  protected void setPendingResult(BroadcastReceiver.PendingResult result) {
    if (result != null && ordered(result)) {
      synchronized (queued) {
        queued.addLast(result);
      }
    } else {
      given = result;
    }
    reflector(Real.class, realReceiver).setPendingResult(result);
  }

  private static boolean ordered(BroadcastReceiver.PendingResult result) {
    try {
      return ReflectionHelpers.getField(result, "mOrderedHint");
    } catch (RuntimeException e) {
      return false;
    }
  }

  @Override
  public void onReceive(Context context, Intent intent, AtomicBoolean abort) {
    BroadcastReceiver.PendingResult now = given;
    if (now != null && realReceiver.getPendingResult() == now) {
      given = null; // a plain delivery: its result was set just before this call
    } else {
      BroadcastReceiver.PendingResult mine;
      synchronized (queued) {
        mine = queued.pollFirst();
      }
      if (mine != null) reflector(Real.class, realReceiver).setPendingResult(mine);
    }
    if (!ImplicitBroadcasts.reachesManifest(intent, RuntimeEnvironment.getApplication()) && declared(realReceiver)) {
      // A device delivers this to registered receivers only; an ordered one goes on to the next.
      BroadcastReceiver.PendingResult unused = realReceiver.getPendingResult();
      if (unused != null) unused.finish();
      return;
    }
    // The process is receiving while onReceive runs, and after goAsync until the result is finished (ProcessStates).
    String receiver = realReceiver.getClass().getName();
    BroadcastReceiver.PendingResult result = realReceiver.getPendingResult();
    ProcessStates.receiving(receiver);
    boolean later = false;
    try {
      super.onReceive(context, intent, abort);
      later = result != null && realReceiver.getPendingResult() == null;
    } finally {
      if (!later) ProcessStates.received(receiver);
    }
    if (later) {
      ShadowBroadcastPendingResult pending = Shadow.extract(result);
      pending.getFuture().addListener(() -> ProcessStates.received(receiver), Runnable::run);
    }
  }
}
