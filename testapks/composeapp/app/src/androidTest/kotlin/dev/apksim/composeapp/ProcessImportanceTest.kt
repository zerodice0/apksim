package dev.apksim.composeapp

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.os.Process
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

  private fun assertImportance(expected: Int) {
    val mine = RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(mine)
    assertEquals("getMyMemoryState", expected, mine.importance)
    val listed = context.getSystemService(ActivityManager::class.java).runningAppProcesses.single { it.pid == Process.myPid() }
    assertEquals("getRunningAppProcesses", expected, listed.importance)
  }

  @Test
  fun foregroundWithAnActivityForegroundServiceWithout() {
    ActivityScenario.launch(SecondActivity::class.java).use { scenario ->
      scenario.onActivity { assertImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND) }
    }
    assertImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
  }
}
