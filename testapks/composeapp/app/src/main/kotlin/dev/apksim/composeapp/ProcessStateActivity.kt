package dev.apksim.composeapp

import android.app.Activity
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.TextView

/**
 * apksim://process: the importance ActivityManager reports for this process (scripts/process-state-check.py). It is
 * read every 100 ms, on screen or not, and "history" keeps each value it took since the last intent, so what it was
 * while the app was away shows once it is back; "left" has what onPause, onStop and onTrimMemory(UI_HIDDEN) read
 * (each logged too, tag "processstate"). "intent" counts the intents. `?service=start|foreground|stop` runs
 * ProcessStateService.
 */
class ProcessStateActivity : Activity() {
  private lateinit var text: TextView
  private lateinit var atStart: String
  private var intents = 1
  private val history = mutableListOf<String>()
  private val left = linkedMapOf<String, String>()
  private val handler = Handler(Looper.getMainLooper())
  private val sample = object : Runnable {
    override fun run() {
      read()
      handler.postDelayed(this, 100)
    }
  }
  private val trim = object : ComponentCallbacks2 {
    override fun onTrimMemory(level: Int) {
      if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) leaving("onTrimMemory")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    override fun onLowMemory() {}
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    atStart = importance()
    text = TextView(this).apply {
      textSize = 18f
      setPadding(48, 200, 48, 48)
    }
    setContentView(text)
    application.registerComponentCallbacks(trim)
    service(intent)
    sample.run()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    service(intent)
    intents++
    history.clear()
    left.clear()
    read()
  }

  override fun onPause() {
    leaving("onPause")
    super.onPause()
  }

  override fun onStop() {
    leaving("onStop")
    super.onStop()
  }

  override fun onDestroy() {
    application.unregisterComponentCallbacks(trim)
    handler.removeCallbacks(sample)
    super.onDestroy()
  }

  private fun leaving(where: String) {
    val now = importance()
    Log.i("processstate", "$where $now")
    left[where] = now
    show()
  }

  private fun service(intent: Intent) {
    val action = intent.data?.getQueryParameter("service") ?: return
    startService(Intent(this, ProcessStateService::class.java).setAction(action))
  }

  /** getMyMemoryState's importance, and getRunningAppProcesses' for this process if it differs. */
  private fun importance(): String {
    val mine = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(mine)
    val listed = getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
      .filter { it.pid == Process.myPid() }.map { it.importance }
    return if (listed == listOf(mine.importance)) "${mine.importance}" else "${mine.importance}!=$listed"
  }

  private fun read() {
    val now = importance()
    if (history.lastOrNull() == now) return
    history.add(now)
    show()
  }

  private fun show() {
    text.text = "at start: $atStart\nintent: $intents\nhistory: ${history.joinToString(" ")}\n" +
      "left: ${left.entries.joinToString(", ") { "${it.key} ${it.value}" }}"
  }
}

/** Started by ProcessStateActivity: "start" leaves it running, "foreground" calls startForeground, "stop" stops it. */
class ProcessStateService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      "foreground" -> {
        getSystemService(NotificationManager::class.java)
          .createNotificationChannel(NotificationChannel("process", "Process state", NotificationManager.IMPORTANCE_LOW))
        startForeground(
          7, Notification.Builder(this, "process").setSmallIcon(android.R.drawable.ic_popup_sync).setContentTitle("Process state").build(),
        )
      }
      "stop" -> {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
    return START_NOT_STICKY
  }
}
