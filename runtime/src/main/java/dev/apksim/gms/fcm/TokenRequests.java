package dev.apksim.gms.fcm;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;

/**
 * Play services' {@code com.google.iid.TOKEN_REQUEST} receiver: how the client libraries from before the
 * {@code REGISTER} binding ask for a token (firebase-iid up to 11.4, and GCM's {@code play-services-iid} up to 11.8;
 * later ones bind a Play services as new as this one). The broadcast to {@code com.google.android.gms} carries the
 * request's parameters, a {@code kid} of {@code |ID|N|} and, in {@code google.messenger}, where to answer: a Message
 * whose {@code obj} is a {@code com.google.android.c2dm.intent.REGISTRATION} intent with {@code registration_id},
 * {@code unregistered} or {@code error}, each {@code |ID|N|VALUE} so that the client knows which request it answers.
 */
public final class TokenRequests {
  private static final String ACTION = "com.google.iid.TOKEN_REQUEST";

  private TokenRequests() {}

  /** True if {@code intent} was a token request to the simulated Play services (the app's sendBroadcast). */
  public static boolean take(Intent intent) {
    if (intent == null || !ACTION.equals(intent.getAction()) || !GmsGate.GMS.equals(intent.getPackage())) return false;
    Gms gms = Gms.current();
    if (gms == null) return false;
    Object messenger = intent.getParcelableExtra("google.messenger");
    if (!(messenger instanceof Messenger replies)) {
      gms.log("fcm", "a token request names no Messenger to answer: not answered");
      return true;
    }
    Bundle extras = intent.getExtras();
    Bundle request = new Bundle();
    for (String key : extras.keySet()) {
      // The Messenger and the PendingIntent `app` are not the request's.
      if (extras.get(key) instanceof String value) request.putString(key, value);
    }
    gms.log("fcm", "a token request by broadcast (" + ACTION + ")");
    // Real FCM's requests to Google block: off the main thread, with the Messenger requests.
    Looper looper = GmsGate.fcm().equals("off") ? Looper.getMainLooper() : IidService.worker(gms);
    new Handler(looper).post(() -> answer(gms, request, replies));
    return true;
  }

  private static void answer(Gms gms, Bundle request, Messenger replies) {
    Bundle result = IidService.register(gms, request);
    String id = request.getString("kid", "");
    Intent answer = new Intent("com.google.android.c2dm.intent.REGISTRATION");
    for (String key : result.keySet()) answer.putExtra(key, id + result.getString(key));
    Message message = Message.obtain();
    message.obj = answer;
    try {
      replies.send(message);
    } catch (RemoteException e) {
      gms.log("fcm", "a token answer was not delivered: " + e);
    }
  }
}
