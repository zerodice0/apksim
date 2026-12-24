package dev.apksim.composeapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A manifest receiver of an app targeting 26 or later gets an implicit broadcast only if the platform exempts it or the
 * sender requires a signature permission; a registered receiver gets them all.
 */
@RunWith(AndroidJUnit4::class)
class ImplicitBroadcastTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext

  /** What the manifest receiver got once a receiver registered here, sent to after each broadcast, got them all. */
  private fun received(vararg sends: () -> Unit): List<String> {
    var last = false
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(c: Context, intent: Intent) {
        last = true
      }
    }
    val done = "dev.apksim.composeapp.IMPLICIT_DONE"
    ContextCompat.registerReceiver(context, receiver, IntentFilter(done), ContextCompat.RECEIVER_NOT_EXPORTED)
    try {
      ImplicitReceiver.got.clear()
      for (send in sends) send()
      context.sendBroadcast(Intent(done).setPackage(context.packageName))
      val end = SystemClock.elapsedRealtime() + 10_000
      while (!last && SystemClock.elapsedRealtime() < end) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(20)
      }
      return ImplicitReceiver.got.toList()
    } finally {
      context.unregisterReceiver(receiver)
    }
  }

  private fun intent(how: String) = Intent(ImplicitReceiver.ACTION).putExtra("how", how)

  @Test
  fun anImplicitBroadcastSkipsTheManifestAnExplicitOneDoesNot() {
    assumeTrue(context.applicationInfo.targetSdkVersion >= 26)
    assertEquals(
      listOf("package", "component"),
      received(
        { context.sendBroadcast(intent("implicit")) },
        { context.sendOrderedBroadcast(intent("ordered"), null) },
        { context.sendBroadcast(intent("package").setPackage(context.packageName)) },
        { context.sendBroadcast(intent("component").setClass(context, ImplicitReceiver::class.java)) },
      ),
    )
  }

  /** The signature permission androidx.core declares for the app. */
  @Test
  fun aSignaturePermissionLetsAnImplicitOneThrough() {
    val permission = context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    assertEquals(listOf("signature"), received({ context.sendBroadcast(intent("signature"), permission) }))
  }

  /** A device lets only the system send it. */
  @Test
  fun anExemptActionReachesTheManifest() {
    assumeTrue("an app may send LOCALE_CHANGED here only", Build.FINGERPRINT == "robolectric")
    assertEquals(listOf("LOCALE_CHANGED"), received({ context.sendBroadcast(Intent(Intent.ACTION_LOCALE_CHANGED)) }))
  }
}
