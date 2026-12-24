package dev.apksim.composeapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** A manifest receiver of an action of the app's own and of LOCALE_CHANGED (ImplicitBroadcastTest). */
class ImplicitReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    got.add(intent.getStringExtra("how") ?: intent.action!!.substringAfterLast('.'))
  }

  companion object {
    const val ACTION = "dev.apksim.composeapp.IMPLICIT"
    val got: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
  }
}
