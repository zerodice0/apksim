package dev.apksim.composeapp

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.os.Process
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The importance of a process under instrumentation: with an activity on screen, and without one. */
@RunWith(AndroidJUnit4::class)
class ProcessImportanceTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext

  private fun importance() = RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance

  private fun assertImportance(expected: Int) {
    assertEquals("getMyMemoryState", expected, importance())
    val listed = context.getSystemService(ActivityManager::class.java).runningAppProcesses.single { it.pid == Process.myPid() }
    assertEquals("getRunningAppProcesses", expected, listed.importance)
  }

  @Test
  fun foregroundWithAnActivityForegroundServiceWithout() {
    ActivityScenario.launch(SecondActivity::class.java).use { scenario ->
      scenario.onActivity { assertImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND) }
    }
    // A device's system server hears of the closed activity on its own time.
    val end = SystemClock.elapsedRealtime() + 5_000
    while (importance() != RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE && SystemClock.elapsedRealtime() < end) {
      SystemClock.sleep(100)
    }
    assertImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
  }
}
