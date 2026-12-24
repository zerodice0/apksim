package dev.apksim.composeapp

import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.widget.TextView

/**
 * apksim://process: what the system says about this app as it comes and goes (scripts/process-state-check.py). The
 * importance is read every 100 ms, on screen or not; "history" keeps each value it took since the last intent. "left"
 * has the callbacks of the last time the app went away, in order, with the importance each read; "back" those of its
 * return. "away" is what onStop saw: the keyguard (locked, device locked, interactive), getRunningServices, the other
 * processes getRunningAppProcesses lists and getUidImportance. "usage" is UsageStatsManager's events for this app since
 * the intent. "intent" counts the intents, "manifest" the screen broadcasts ProcessStateScreenReceiver got, "stopped"
 * the reason the job's last onStopJob was given. "trimmed" names the components that got onTrimMemory since the intent,
 * "saves" counts onSaveInstanceState since the process started, "shared" says whether queryEvents has any event, "sent"
 * whether the flags given to the Application's startIntentSender reached the intent, "results" counts onActivityResult.
 *
 * `?service=start|foreground|stop|stopService|remote|remoteStop|bind|unbind`, `?job=schedule|cancel`, `?send=flags|top|other`,
 * `?settle=MILLIS|reset` (the system's background_settle_time, which only apksim lets an app write).
 */
class ProcessStateActivity : Activity() {
  private lateinit var text: TextView
  private lateinit var atStart: String
  private var intents = 1
  private var since = 0L
  private val history = mutableListOf<String>()
  private val left = linkedMapOf<String, String>()
  private val back = linkedSetOf<String>()
  private var away = ""
  private var usage = ""
  private var gone = false
  private var bound = false
  private var results = 0
  private val connection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName, service: IBinder) {}

    override fun onServiceDisconnected(name: ComponentName) {}
  }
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
  private val screen = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      val action = intent.action!!.substringAfterLast('.')
      if (intent.action == Intent.ACTION_SCREEN_OFF) leaving(action) else returning(action)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    atStart = importance()
    since = System.currentTimeMillis()
    text = TextView(this).apply {
      textSize = 14f
      setPadding(48, 200, 48, 48)
    }
    setContentView(text)
    application.registerComponentCallbacks(trim)
    registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
      addAction(Intent.ACTION_SCREEN_ON)
      addAction(Intent.ACTION_USER_PRESENT)
    })
    act(intent)
    sample.run()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    act(intent)
    intents++
    since = System.currentTimeMillis()
    history.clear()
    trimmed.clear()
    ProcessStateScreenReceiver.got.clear()
    ProcessStateJob.stopReason = ""
    left.clear()
    back.clear()
    away = ""
    read()
  }

  override fun onRestart() {
    super.onRestart()
    returning("onRestart")
  }

  override fun onStart() {
    super.onStart()
    returning("onStart")
  }

  override fun onResume() {
    super.onResume()
    returning("onResume")
  }

  override fun onPause() {
    gone = true
    left.clear()
    back.clear()
    leaving("onPause")
    super.onPause()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    // No importance: what it reads at a focus change has not been compared with a device's.
    if (hasFocus) returning("focused") else leaving("unfocused", "")
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) leaving("activityTrim")
  }

  override fun onStop() {
    leaving("onStop")
    away = "${keyguard()} services=${services()} processes=${processes()} uid=${uidImportance()}"
    super.onStop()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    saves++
    leaving("onSaveInstanceState")
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    results++
    show()
  }

  override fun onDestroy() {
    application.unregisterComponentCallbacks(trim)
    unregisterReceiver(screen)
    if (bound) unbindService(connection)
    handler.removeCallbacks(sample)
    super.onDestroy()
  }

  private fun leaving(where: String, now: String = importance()) {
    if (!gone) return
    Log.i("processstate", "$where $now")
    left[where] = now
    show()
  }

  private fun returning(where: String) {
    if (where == "onResume") gone = false
    if (left.isEmpty()) return
    back.add(where)
    show()
  }

  private fun act(intent: Intent) {
    val data = intent.data ?: return
    data.getQueryParameter("settle")?.let {
      try {
        Settings.Global.putString(contentResolver, "activity_manager_constants", if (it == "reset") null else "background_settle_time=$it")
      } catch (e: SecurityException) {
        Log.i("processstate", "settle: $e")  // a device: only the shell may
      }
    }
    // A PendingIntent the app sends itself starts no activity for a result: this one (singleTop) takes it again, and
    // the other one's finishing tells nobody.
    val start = when (data.getQueryParameter("send")) {
      "top" -> Intent(this, ProcessStateActivity::class.java)
      "other" -> Intent(this, SecondActivity::class.java)
      else -> null
    }
    if (start != null) {
      val pending = PendingIntent.getActivity(this, start.component!!.hashCode(), start, PendingIntent.FLAG_IMMUTABLE)
      handler.post { pending.send() }  // resumed again
    }
    if (data.getQueryParameter("send") == "flags") {
      val pending = PendingIntent.getActivity(this, 1, Intent(this, SecondActivity::class.java), PendingIntent.FLAG_MUTABLE)
      val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
      applicationContext.startIntentSender(pending.intentSender, null, flags, flags, 0)
    }
    val jobs = getSystemService(JobScheduler::class.java)
    when (data.getQueryParameter("job")) {
      "schedule" -> jobs.schedule(
        JobInfo.Builder(JOB, ComponentName(this, ProcessStateJob::class.java)).setMinimumLatency(3_600_000).build(),
      )
      "cancel" -> jobs.cancel(JOB)
    }
    val remote = Intent(this, ProcessStateRemoteService::class.java)
    when (val action = data.getQueryParameter("service")) {
      null -> {}
      "stopService" -> stopService(Intent(this, ProcessStateService::class.java))
      "remote" -> startService(remote)
      "remoteStop" -> stopService(remote)
      "bind" -> bound = bindService(remote, connection, Context.BIND_AUTO_CREATE)
      "unbind" -> if (bound) {
        unbindService(connection)
        bound = false
      }
      else -> startService(Intent(this, ProcessStateService::class.java).setAction(action))
    }
  }

  /** getMyMemoryState's importance, and getRunningAppProcesses' for this process if it differs. */
  private fun importance(): String {
    val mine = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(mine)
    val listed = getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
      .filter { it.pid == Process.myPid() }.map { it.importance }
    return if (listed == listOf(mine.importance)) "${mine.importance}" else "${mine.importance}!=$listed"
  }

  private fun keyguard(): String {
    val guard = getSystemService(KeyguardManager::class.java)
    val interactive = getSystemService(PowerManager::class.java).isInteractive
    return "keyguard=${guard.isKeyguardLocked},${guard.isDeviceLocked},$interactive"
  }

  private fun services(): String {
    @Suppress("DEPRECATION")  // still answers for the caller's own
    val running = getSystemService(ActivityManager::class.java).getRunningServices(20)
    return running.filter { it.service.packageName == packageName }.map {
      it.service.shortClassName.substringAfterLast('.') + (if (it.started) "+started" else "") +
        (if (it.foreground) "+foreground" else "") + (if (it.clientCount > 0) "+bound" else "")
    }.sorted().joinToString("|")
  }

  private fun processes(): String =
    getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
      .filter { it.pid != Process.myPid() && it.processName.startsWith("$packageName:") }
      .map { "${it.processName.substringAfter(':')}:${it.importance}" }.sorted().joinToString("|")

  /** getUidImportance, hidden from apps: "?" where a device refuses the reflection. */
  private fun uidImportance(): String = try {
    ActivityManager::class.java.getMethod("getUidImportance", Int::class.javaPrimitiveType)
      .invoke(getSystemService(ActivityManager::class.java), Process.myUid()).toString()
  } catch (e: ReflectiveOperationException) {
    "?"
  }

  private fun events(): String {
    val events = getSystemService(UsageStatsManager::class.java).queryEventsForSelf(since, System.currentTimeMillis() + 1000)
    val out = mutableListOf<String>()
    val event = UsageEvents.Event()
    while (events.getNextEvent(event)) {
      out.add(
        when (event.eventType) {
          UsageEvents.Event.ACTIVITY_RESUMED -> "resumed"
          UsageEvents.Event.ACTIVITY_PAUSED -> "paused"
          UsageEvents.Event.ACTIVITY_STOPPED -> "stopped"
          UsageEvents.Event.FOREGROUND_SERVICE_START -> "fgStart"
          UsageEvents.Event.FOREGROUND_SERVICE_STOP -> "fgStop"
          else -> event.eventType.toString()
        },
      )
    }
    return out.joinToString(" ")
  }

  private fun shared(): Boolean =
    getSystemService(UsageStatsManager::class.java).queryEvents(since, System.currentTimeMillis() + 1000).hasNextEvent()

  private fun read() {
    val now = importance()
    val events = events()
    if (history.lastOrNull() != now) history.add(now)
    usage = events
    show()
  }

  private fun show() {
    val trimLevel = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.lastTrimLevel
    val now = "at start: $atStart\nintent: $intents\nhistory: ${history.joinToString(" ")}\n" +
      "left: ${left.entries.joinToString(", ") { "${it.key} ${it.value}".trim() }}\n" +
      "back: ${back.joinToString(" ")}\naway: $away\nservices: ${services()}\nprocesses: ${processes()}\n" +
      "trim: $trimLevel\nusage: $usage\nmanifest: ${ProcessStateScreenReceiver.got.joinToString(" ")}\n" +
      "stopped: ${ProcessStateJob.stopReason}\ntrimmed: ${trimmed.sorted().joinToString(" ")}\n" +
      "saves: $saves\nshared: ${shared()}\nsent: ${SecondActivity.createdFlags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0}\nresults: $results"
    if (text.text.toString() != now) text.text = now
  }

  private companion object {
    const val JOB = 4242
    var saves = 0
  }
}

/** Started by ProcessStateActivity: "start" leaves it running, "foreground" calls startForeground, "stop" stops it. */
class ProcessStateService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    trimmed.add("service")
  }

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

/** A service with an android:process of its own (":remote"): started, or bound by ProcessStateActivity. */
class ProcessStateRemoteService : Service() {
  override fun onBind(intent: Intent?): IBinder = Binder()

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
}

/** A job that runs until it is cancelled. */
class ProcessStateJob : JobService() {
  override fun onStartJob(params: JobParameters): Boolean = true

  override fun onStopJob(params: JobParameters): Boolean {
    if (Build.VERSION.SDK_INT >= 31) stopReason = "${params.stopReason}"
    return false
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    trimmed.add("job")
  }

  companion object {
    var stopReason = ""
  }
}

/** A manifest receiver of the screen's broadcasts, which a device does not give an app targeting 26 or later. */
class ProcessStateScreenReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    got.add(intent.action!!.substringAfterLast('.'))
  }

  companion object {
    val got = mutableListOf<String>()
  }
}

/** The components other than the activity that got onTrimMemory. */
private val trimmed = mutableSetOf<String>()
