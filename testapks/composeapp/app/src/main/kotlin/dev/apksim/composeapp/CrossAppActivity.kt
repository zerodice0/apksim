package dev.apksim.composeapp

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.apksim.peer.IPeerCallback
import dev.apksim.peer.IPeerService
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * apksim://crossapp: another app's activities, when apksim runs several apps (`apksim os`, docs/multi-app.md phase 3,
 * scripts/crossapp-check.py). The peer fixture (testapks/composeapp/peer, dev.apksim.peer) is named in this app's
 * <queries>, so its PackageManager shows it.
 *
 * - "peer installed": whether PackageManager knows dev.apksim.peer, and whether it did in Application.onCreate
 *   (apksim tells an instance of the other apps at its launch, `--peer`, or once it runs, `system peer`).
 * - "Ask the peer": startActivityForResult with the peer's dev.apksim.peer.ANSWER action (an implicit intent); the
 *   "answer" line shows the result code and the peer's answer.
 * - "Ask a hidden activity": an explicit intent for the peer's activity that is not exported, which must be refused
 *   (answer: cancelled).
 * - "Open the peer": a plain startActivity of the peer's launcher activity.
 *
 * Its service, across apps (phase 4): the peer's PeerService answers IPeerService, the AIDL interface both apps
 * compile (peer/src/main/aidl).
 * - "Bind the service": bindService with dev.apksim.peer.BIND; the "service" line says connected, then
 *   disconnected when the peer's app ends (onServiceDisconnected, and onBindingDied after it), and "peer died" says
 *   whether this app's own linkToDeath was told.
 * - "Call the service", on a worker thread as an app would: add (a return value), greet (strings both ways), ping (a
 *   one-way call whose callback, a binder of this app, the peer calls back), echo (this app's binder handed back
 *   must be the same object, not a proxy), then 10,000 calls of add: the "latency" line is the mean per call.
 *   The "files" line: openNote returns a ParcelFileDescriptor of the peer's own file, which this app reads; readFile
 *   hands the peer one of this app's files, opened here and read 4 bytes in, which the peer reads from there on.
 * - "Bind a private one": the peer's PrivateService is not exported, so the bind throws SecurityException.
 * - "Unbind": unbindService; no onServiceDisconnected, as on a device.
 *
 * Its PendingIntents, across apps, got from the bound service as a billing library gets a purchase screen's:
 * - "Get its PendingIntents": the "pending" line says who made the "buy" one, that a second answer's equals it, and
 *   that handed back to the peer it is the peer's own object again.
 * - "Buy": StartIntentSenderForResult on "buy" (the peer's activity is not exported) with a fill-in intent carrying a
 *   question; the "bought" line shows the result.
 * - "Send its note": send() on "note", a broadcast the peer's own receiver answers on the "broadcast" line.
 *
 * Its provider and broadcasts, across apps (phase 4):
 * - "Use its provider": getType from the main thread (the peer's app is started for it while this thread waits), then
 *   on a worker thread insert, query, update, delete and call "whoami" on content://dev.apksim.peer.notes; the
 *   "provider" line sums them up, "who" says how the peer saw the caller (its uid's package, getCallingPackage), "provider
 *   file" reads its file through openInputStream, and "private provider" must be refused (SecurityException).
 * - "Ping the peer": an explicit broadcast dev.apksim.peer.PING with this app's SharedProvider URI granted for reading
 *   (the provider is not exported); the peer's manifest receiver reads it and answers dev.apksim.peer.PONG, which this
 *   screen's receiver (RECEIVER_EXPORTED) shows on the "broadcast" line.
 */
class CrossAppActivity : androidx.activity.ComponentActivity() {
  private var answer by mutableStateOf("none yet")
  private var service by mutableStateOf("not bound")
  private var calls by mutableStateOf("none yet")
  private var callback by mutableStateOf("none yet")
  private var latency by mutableStateOf("not measured")
  private var files by mutableStateOf("none yet")
  private var modesShown by mutableStateOf("none yet")
  private val streams = java.util.Collections.synchronizedList(mutableListOf<java.io.Closeable>())
  private var privateBind by mutableStateOf("not tried")
  private var peerDied by mutableStateOf("no")
  private var provider by mutableStateOf("none yet")
  private var who by mutableStateOf("none yet")
  private var providerFile by mutableStateOf("none yet")
  private var privateProvider by mutableStateOf("not tried")
  private var broadcast by mutableStateOf("none yet")
  private var pending by mutableStateOf("none yet")
  private var bought by mutableStateOf("none yet")
  private var pendingIntents: android.os.Bundle? = null

  private fun getPendingIntents() {
    val p = peer ?: run { pending = "not bound"; return }
    Thread({
      val text = try {
        val got = p.pendingIntents()
        val buy = got.getParcelable<PendingIntent>("buy")!!
        val again = p.pendingIntents().getParcelable<PendingIntent>("buy")
        runOnUiThread { pendingIntents = got }
        "from ${buy.creatorPackage}, equal again ${buy == again}, the peer's own back ${p.isOwn(again)}"
      } catch (e: Exception) {
        "failed: $e"
      }
      runOnUiThread { pending = text }
    }, "crossapp-pending").start()
  }

  private val buy = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
    bought = if (r.resultCode == Activity.RESULT_OK) "ok, ${r.data?.getStringExtra("answer")} from ${r.data?.getStringExtra("from")}" else "cancelled"
  }
  private val pongReceiver = object : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      broadcast = "pong ${intent.getIntExtra("n", 0)} from ${intent.getStringExtra("from")} (sent by ${intent.getStringExtra("sender")}), " +
        "peer read: ${intent.getStringExtra("read")}, not granted: ${intent.getStringExtra("other")}"
    }
  }

  private fun useProvider() {
    val notes = android.net.Uri.parse("content://$PEER.notes/notes")
    val type = try { contentResolver.getType(notes) } catch (e: Exception) { "failed: $e" }  // on the main thread
    provider = "type $type"
    Thread({
      val text = try {
        val r = contentResolver
        val added = r.insert(notes, ContentValues().apply { put("text", "from the test app") })
        val updated = r.update(added!!, ContentValues().apply { put("text", "edited by the test app") }, null, null)
        val rows = r.query(notes, null, null, null, null)!!.use { c ->
          generateSequence { if (c.moveToNext()) "${c.getLong(0)}:${c.getString(1)}:${c.getDouble(2)}" else null }.toList()
        }
        val deleted = r.delete(added, null, null)
        val left = r.query(notes, null, null, null, null)!!.use { it.count }
        val whoami = r.call(notes, "whoami", null, null)
        runOnUiThread { who = "uid ${whoami?.getString("uid")}, package ${whoami?.getString("package")}, other ${whoami?.getBoolean("other")}" }
        val file = r.openInputStream(android.net.Uri.parse("content://$PEER.notes/file"))!!.use { String(it.readBytes()) }
        // Descriptors made from a bare FileDescriptor (dup), in the provider's answers.
        val authority = android.net.Uri.parse("content://$PEER.notes")
        fun text(b: android.os.Bundle) = ParcelFileDescriptor.AutoCloseInputStream(
            b.getParcelable("file", ParcelFileDescriptor::class.java)).use { String(it.readBytes()) }
        val called = text(r.call(authority, "bare", null, null)!!)
        val queried = r.query(android.net.Uri.withAppendedPath(authority, "bare"), null, null, null, null)!!.use { text(it.extras) }
        runOnUiThread { providerFile = "$file; bare: $called, $queried" }
        // The peer's APK is a system file to this app: its classes load (the peer's writable file on the host). A copy
        // of it that this app could still change is refused, as Android 14 refuses it.
        fun load(apk: String) = try {
          dalvik.system.PathClassLoader(apk, classLoader.parent).loadClass("$PEER.PeerProvider")
          "loaded"
        } catch (e: Throwable) {
          "refused"
        }
        val installed = packageManager.getApplicationInfo(PEER, 0).sourceDir
        val copy = java.io.File(codeCacheDir, "peer-copy.apk").also { java.io.File(installed).copyTo(it, overwrite = true) }
        val dex = "peer's APK ${load(installed)}, a copy ${load(copy.path)}"
        runOnUiThread { providerFile = "$file; bare: $called, $queried; $dex" }
        "type $type, inserted ${added.lastPathSegment}, updated $updated, rows ${rows.joinToString(" ")}, deleted $deleted, left $left"
      } catch (e: Exception) {
        "failed: $e"
      }
      val secret = try {
        contentResolver.query(android.net.Uri.parse("content://$PEER.secret/x"), null, null, null, null)?.use { "read ${it.count} rows, which a device refuses" } ?: "null"
      } catch (e: SecurityException) {
        "refused"
      }
      runOnUiThread { provider = text; privateProvider = secret }
    }, "crossapp-provider").start()
  }

  private fun ping() {
    broadcast = "sent"
    val shared = android.net.Uri.parse("content://$packageName.shared/note.txt")
    // By component: the receiver's filter names only the action, and a filter without <data> matches no intent with
    // data, so a ping by package alone would reach no receiver (on a device too).
    sendBroadcast(Intent("$PEER.PING").setComponent(ComponentName(PEER, "$PEER.PingReceiver")).setData(shared).putExtra("n", 1).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
  }
  @Volatile private var peer: IPeerService? = null
  private var bound = false  // bindService said yes: unbindService is owed, even after the binding died
  private var linked: IBinder? = null
  private val death = IBinder.DeathRecipient { runOnUiThread { peerDied = "yes" } }

  private val connection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
      peer = IPeerService.Stub.asInterface(binder)
      service = "connected to ${name.shortClassName}"
      linked = binder
      binder.linkToDeath(death, 0)
    }

    override fun onServiceDisconnected(name: ComponentName) {
      peer = null
      service = "disconnected"
    }

    override fun onBindingDied(name: ComponentName) {
      service = "disconnected, binding died"
    }
  }

  private val pong = object : IPeerCallback.Stub() {
    override fun pong(n: Int, from: String) {
      // On one of this app's binder threads, as on a device.
      val where = if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) "main thread" else "binder thread"
      runOnUiThread { callback = "$n from $from on a $where" }
    }
  }

  private fun callService() {
    val p = peer ?: run { calls = "not bound"; return }
    calls = "calling"
    Thread({
      val text = try {
        val sum = p.add(6, 7)
        val hello = p.greet("test app")
        p.ping(1, pong)
        val same = p.echo(pong) === pong
        val note = ParcelFileDescriptor.AutoCloseInputStream(p.openNote()).use { String(it.readBytes()) }
        val mine = java.io.File(cacheDir, "for-peer.txt").apply { writeText("skipHello from the test app") }
        val given = ParcelFileDescriptor.open(mine, ParcelFileDescriptor.MODE_READ_ONLY)
        java.io.FileInputStream(given.fileDescriptor).skip(4)  // the offset goes with the descriptor
        val read = given.use { p.readFile(it) }
        // A descriptor made from a bare FileDescriptor (dup), as an argument.
        val argument = java.io.File(cacheDir, "bare-for-peer.txt").apply { writeText("a bare argument") }
        val dup = java.io.FileInputStream(argument).use { s -> ParcelFileDescriptor.dup(s.fd) }
        val bare = dup.use { p.readFile(it) }
        runOnUiThread { files = "$note, peer read: $read; bare argument: $bare" }
        // Bare descriptors of the file itself (adoptFd, as fromFd): read-only stays so, appending appends, and one
        // whose file was replaced or deleted is refused rather than read as whatever is at the path now.
        // Its number is what java.io gives (on a device, native code would hand one over); the streams stay open here.
        val number = java.io.FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }
        fun adopted(f: java.io.File, mode: Int) = ParcelFileDescriptor.adoptFd(number.getInt(
            if (mode == ParcelFileDescriptor.MODE_READ_ONLY) java.io.FileInputStream(f).also(streams::add).fd
            else java.io.FileOutputStream(f, true).also(streams::add).fd))
        fun written(f: java.io.File, text: String) = f.apply { writeText(text) }
        val kept = written(java.io.File(cacheDir, "read-only.txt"), "kept")
        val readOnly = adopted(kept, ParcelFileDescriptor.MODE_READ_ONLY).use { p.readFile(it) }
        val write = adopted(kept, ParcelFileDescriptor.MODE_READ_ONLY).use { p.writeFile(it, "gone") }
        val log = written(java.io.File(cacheDir, "append.txt"), "one")
        adopted(log, ParcelFileDescriptor.MODE_APPEND).use { p.writeFile(it, " two") }
        fun sent(pfd: ParcelFileDescriptor) = try {
          pfd.use { "read " + p.readFile(it) }
        } catch (e: IllegalArgumentException) {
          "refused"
        }
        val old = written(java.io.File(cacheDir, "replaced.txt"), "old")
        val replaced = adopted(old, ParcelFileDescriptor.MODE_READ_ONLY)
        written(java.io.File(cacheDir, "replacement.txt"), "new").renameTo(old)
        val gone = written(java.io.File(cacheDir, "deleted.txt"), "gone")
        val deleted = adopted(gone, ParcelFileDescriptor.MODE_READ_ONLY)
        gone.delete()
        val modes = "read $readOnly, write $write, appended ${log.readText()}, replaced ${sent(replaced)}, deleted ${sent(deleted)}"
        runOnUiThread { modesShown = modes }
        val n = 10_000
        val start = System.nanoTime()
        var total = 0L
        for (i in 0 until n) total += p.add(i, 1)
        val each = (System.nanoTime() - start) / 1000.0 / n
        val check = total == n.toLong() * (n - 1) / 2 + n
        runOnUiThread { latency = String.format(java.util.Locale.ROOT, "%d calls, %.1f us each%s", n, each, if (check) "" else ", WRONG SUM") }
        "add 13=${sum == 13}, $hello, echo same=$same"
      } catch (e: Exception) {
        android.util.Log.w("crossapp", "the calls failed", e)
        "failed: $e"
      }
      runOnUiThread { calls = text }
    }, "crossapp-calls").start()
  }

  private val ask = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
    answer = if (r.resultCode == Activity.RESULT_OK) {
      "ok, ${r.data?.getStringExtra("answer")} from ${r.data?.getStringExtra("from")}"
    } else {
      "cancelled"
    }
  }

  override fun onDestroy() {
    unregisterReceiver(pongReceiver)
    super.onDestroy()
  }

  override fun onCreate(savedInstanceState: android.os.Bundle?) {
    super.onCreate(savedInstanceState)
    androidx.core.content.ContextCompat.registerReceiver(this, pongReceiver, android.content.IntentFilter("$PEER.PONG"),
      androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
    val installed = try {
      packageManager.getPackageInfo(PEER, 0)
      "yes"
    } catch (e: Exception) {
      "no"
    }
    // Google's apps as --play-services real installs a peer named like one (scripts/check-real-peers.py).
    val gms = try {
      val info = packageManager.getApplicationInfo("com.google.android.gms", 0)
      "system ${info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0}, splits ${info.splitSourceDirs?.size ?: 0}"
    } catch (e: Exception) {
      "not installed"
    }
    android.util.Log.i("crossapp", "Play services: $gms")
    setContent {
      MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
          Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp)) {
            Text("Another app", style = MaterialTheme.typography.headlineMedium)
            Text("peer installed: $installed, at the app's start: ${if (ComposeApp.peerAtCreate) "yes" else "no"}", Modifier.padding(top = 16.dp))
            Text("answer: $answer", Modifier.padding(top = 8.dp))
            Button({ answer = "asking"; ask.launch(Intent("$PEER.ANSWER").putExtra("question", "six times seven?")) }, Modifier.fillMaxWidth().padding(top = 24.dp)) {
              Text("Ask the peer")
            }
            OutlinedButton({ answer = "asking"; ask.launch(Intent().setComponent(ComponentName(PEER, "$PEER.SecretActivity"))) }, Modifier.fillMaxWidth().padding(top = 8.dp)) {
              Text("Ask a hidden activity")
            }
            OutlinedButton({ startActivity(Intent().setComponent(ComponentName(PEER, "$PEER.MainActivity"))) }, Modifier.fillMaxWidth().padding(top = 8.dp)) {
              Text("Open the peer")
            }
            Text("Its service", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 24.dp))
            Text("service: $service", Modifier.padding(top = 8.dp))
            Text("calls: $calls", Modifier.padding(top = 4.dp))
            Text("callback: $callback", Modifier.padding(top = 4.dp))
            Text("latency: $latency", Modifier.padding(top = 4.dp))
            Text("files: $files", Modifier.padding(top = 4.dp))
            Text("bare descriptors: $modesShown", Modifier.padding(top = 4.dp))
            Text("private service: $privateBind", Modifier.padding(top = 4.dp))
            Text("peer died: $peerDied", Modifier.padding(top = 4.dp))
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Button({
                if (!bound) {
                  bound = bindService(Intent("$PEER.BIND").setPackage(PEER), connection, Context.BIND_AUTO_CREATE)
                  service = if (bound) "binding" else "refused"
                }
              }, Modifier.weight(1f)) {
                Text("Bind the service")
              }
              OutlinedButton({
                if (bound) unbindService(connection)
                bound = false
                linked?.unlinkToDeath(death, 0)  // so "peer died" is about the next binding only
                linked = null
                peerDied = "no"
                peer = null
                service = "unbound"
              }, Modifier.weight(1f)) {
                Text("Unbind")
              }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedButton({ callService() }, Modifier.weight(1f)) {
                Text("Call the service")
              }
              OutlinedButton({
                privateBind = try {
                  val ok = bindService(Intent().setComponent(ComponentName(PEER, "$PEER.PrivateService")), object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {}
                    override fun onServiceDisconnected(name: ComponentName) {}
                  }, Context.BIND_AUTO_CREATE)
                  if (ok) "bound, which a device refuses" else "not found"
                } catch (e: SecurityException) {
                  "refused"
                }
              }, Modifier.weight(1f)) {
                Text("Bind a private one")
              }
            }
            Text("Its provider and broadcasts", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 24.dp))
            Text("provider: $provider", Modifier.padding(top = 8.dp))
            Text("who: $who", Modifier.padding(top = 4.dp))
            Text("provider file: $providerFile", Modifier.padding(top = 4.dp))
            Text("private provider: $privateProvider", Modifier.padding(top = 4.dp))
            Text("broadcast: $broadcast", Modifier.padding(top = 4.dp))
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Button({ useProvider() }, Modifier.weight(1f)) {
                Text("Use its provider")
              }
              OutlinedButton({ ping() }, Modifier.weight(1f)) {
                Text("Ping the peer")
              }
            }
            Text("Its PendingIntents", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 24.dp))
            Text("pending: $pending", Modifier.padding(top = 8.dp))
            Text("bought: $bought", Modifier.padding(top = 4.dp))
            Button({ getPendingIntents() }, Modifier.fillMaxWidth().padding(top = 16.dp)) {
              Text("Get its PendingIntents")
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedButton({
                val sender = pendingIntents?.getParcelable<PendingIntent>("buy") ?: return@OutlinedButton
                bought = "asking"
                buy.launch(IntentSenderRequest.Builder(sender.intentSender).setFillInIntent(Intent().putExtra("question", "buy it?")).build())
              }, Modifier.weight(1f)) {
                Text("Buy")
              }
              OutlinedButton({
                pendingIntents?.getParcelable<PendingIntent>("note")?.send(this@CrossAppActivity, 0, Intent().putExtra("question", "ignored"))
              }, Modifier.weight(1f)) {
                Text("Send its note")
              }
            }
          }
        }
      }
    }
  }

  private companion object {
    const val PEER = "dev.apksim.peer"
  }
}
