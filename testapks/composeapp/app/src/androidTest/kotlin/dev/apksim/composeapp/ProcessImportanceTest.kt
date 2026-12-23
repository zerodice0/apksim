package dev.apksim.composeapp

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The importance of a process under instrumentation: with an activity on screen, and without one. */
@RunWith(AndroidJUnit4::class)
class ProcessImportanceTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val manager = context.getSystemService(ActivityManager::class.java)

  private fun importance() = RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance

  private fun assertImportance(expected: Int) {
    assertEquals("getMyMemoryState", expected, importance())
    val listed = manager.runningAppProcesses.single { it.pid == Process.myPid() }
    assertEquals("getRunningAppProcesses", expected, listed.importance)
  }

  /** getUidImportance and getPackageImportance, which the SDK hides: skipped where a device refuses the reflection. */
  private fun assertUidImportance(expected: Int) {
    for ((name, type, argument) in listOf(
      Triple("getUidImportance", Int::class.javaPrimitiveType!!, Process.myUid() as Any),
      Triple("getPackageImportance", String::class.java, context.packageName as Any),
    )) {
      val method = try {
        ActivityManager::class.java.getMethod(name, type)
      } catch (e: NoSuchMethodException) {
        continue
      }
      assertEquals(name, expected, method.invoke(manager, argument))
    }
  }

  private fun await(what: String, done: () -> Boolean) {
    val end = SystemClock.elapsedRealtime() + 5_000
    while (!done() && SystemClock.elapsedRealtime() < end) {
      InstrumentationRegistry.getInstrumentation().waitForIdleSync()
      SystemClock.sleep(50)
    }
    assertTrue(what, done())
  }

  @Test
  fun foregroundWithAnActivityForegroundServiceWithout() {
    ActivityScenario.launch(SecondActivity::class.java).use { scenario ->
      scenario.onActivity {
        assertImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        assertUidImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
      }
    }
    // A device's system server hears of the closed activity on its own time.
    val end = SystemClock.elapsedRealtime() + 5_000
    while (importance() != RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE && SystemClock.elapsedRealtime() < end) {
      SystemClock.sleep(100)
    }
    assertImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
    assertUidImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
  }

  /** A bound service with an android:process of its own is a process of its own, at what the binding hands it. */
  @Test
  fun aBoundServiceInAnotherProcessIsListed() {
    var connected = false
    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connected = true
      }

      override fun onServiceDisconnected(name: ComponentName) {}
    }
    assertTrue(context.bindService(Intent(context, ProcessStateRemoteService::class.java), connection, Context.BIND_AUTO_CREATE))
    try {
      await("connected") { connected }
      fun remote() = manager.runningAppProcesses.singleOrNull { it.processName == context.packageName + ":remote" }
      await("the other process is listed at the client's foreground-service state: ${remote()?.importance}") {
        remote()?.importance == RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
      }
      assertTrue("a process of its own", remote()!!.pid != Process.myPid())
      @Suppress("DEPRECATION")
      val service = manager.getRunningServices(100).single { it.service.className == ProcessStateRemoteService::class.java.name }
      assertEquals(context.packageName + ":remote", service.process)
      assertTrue("bound by a client", service.clientCount > 0)
    } finally {
      context.unbindService(connection)
    }
  }
}
