package dev.apksim.composeapp

import android.app.PendingIntent
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * With `-e startActivities true` (apksim's --start-activities): an activity the app starts comes up, as on a device,
 * and the one that started it is stopped behind it.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)  // yStartLeftQueued, then zTheStartLeftQueued, the last two
class StartActivityTest {
  /** An IntentSender's fill-in intent is merged into a mutable PendingIntent's, and ignored by an immutable one. */
  @Test
  fun anIntentSendersFillInIsMerged() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("startActivities") == "true")
    for ((mutability, expected) in listOf(PendingIntent.FLAG_MUTABLE to "filled", PendingIntent.FLAG_IMMUTABLE to null)) {
      SecondActivity.createdWith = "nothing"
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        lateinit var sent: PendingIntent
        scenario.onActivity {
          sent = PendingIntent.getActivity(it, mutability, Intent(it, SecondActivity::class.java).setPackage(it.packageName), mutability)
          it.startIntentSenderForResult(sent.intentSender, -1, Intent().putExtra("from", "filled"), 0, 0, 0)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals(expected, SecondActivity.createdWith)
        // The PendingIntent keeps its own intent: the next send starts without the last fill-in.
        SecondActivity.createdWith = "nothing"
        scenario.onActivity { it.startIntentSenderForResult(sent.intentSender, -1, null, 0, 0, 0) }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertNull(SecondActivity.createdWith)
      }
    }
  }

  /** Leaves a start waiting on the main queue, with an activity still open for the test's cleanup to finish. */
  @Test
  fun yStartLeftQueued() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("startActivities") == "true")
    SecondActivity.createdWith = null
    ActivityScenario.launch(MainActivity::class.java).onActivity {
      it.startActivity(Intent(it, SecondActivity::class.java).putExtra("from", "left queued"))
    }
  }

  /** The cleanup runs what is queued; a new activity then would be in no list of activities to destroy. */
  @Test
  fun zTheStartLeftQueuedNeverCameUp() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("startActivities") == "true")
    assertNull(SecondActivity.createdWith)
  }

  @Test
  fun anActivityTheAppStartsComesUp() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("startActivities") == "true")
    SecondActivity.createdWith = null
    SecondActivity.resumed = false
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      scenario.onActivity { it.startActivity(Intent(it, SecondActivity::class.java).putExtra("from", "main")) }
      InstrumentationRegistry.getInstrumentation().waitForIdleSync()
      assertEquals("main", SecondActivity.createdWith)
      assertTrue(SecondActivity.resumed)
      assertEquals(Lifecycle.State.CREATED, scenario.state)
    }
  }

  /** NEW_TASK | CLEAR_TASK (an app restarting itself): a new instance comes up and the old one is destroyed. */
  @Test
  fun aClearTaskStartRecreatesTheActivity() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("startActivities") == "true")
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      lateinit var first: MainActivity
      scenario.onActivity {
        first = it
        it.startActivity(Intent(it, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
      }
      InstrumentationRegistry.getInstrumentation().waitForIdleSync()
      assertTrue("the first instance is destroyed", first.isDestroyed)
      // The lifecycle monitor answers on the main thread only; a device runs this body on the instrumentation's.
      var resumed: Collection<android.app.Activity> = emptyList()
      InstrumentationRegistry.getInstrumentation().runOnMainSync {
        resumed = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
          .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).toList()
      }
      assertTrue("a new MainActivity is resumed: $resumed", resumed.any { it is MainActivity && it !== first })
    }
  }
}
