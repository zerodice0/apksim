package dev.apksim.peer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Not exported: reached only through this app's immutable PendingIntent, sent by another app. Says so to the test app,
 * with what a fill-in intent would have changed (nothing, in an immutable one).
 */
public class NoteReceiver extends BroadcastReceiver {
  @Override
  public void onReceive(Context context, Intent intent) {
    context.sendBroadcast(new Intent("dev.apksim.peer.PONG").setPackage("dev.apksim.composeapp")
        .putExtra("from", context.getPackageName())
        .putExtra("sender", "a PendingIntent")
        .putExtra("n", 7)
        .putExtra("read", "nothing")
        .putExtra("other", String.valueOf(intent.getStringExtra("question"))));
  }
}
