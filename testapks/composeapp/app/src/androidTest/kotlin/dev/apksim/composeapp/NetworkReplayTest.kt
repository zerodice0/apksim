package dev.apksim.composeapp

import android.net.ConnectivityManager
import android.net.Network
import android.net.SSLCertificateSocketFactory
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * The app's network replayed from a recording (docs/network.md): run with `-e networkReplay true` and
 * `--network replay app/src/androidTest/network/greeting.har`; skipped otherwise. With `-e unmatchedOnPurpose true`
 * as well, z_anUnmatchedRequestLeftUnclearedFailsItsTest makes a request the recording lacks and must fail.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class NetworkReplayTest {
  private val args get() = InstrumentationRegistry.getArguments()
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

  private fun shell(command: String): String {
    val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
  }

  @Before
  fun onlyWhenReplaying() = assumeTrue(args.getString("networkReplay") == "true")

  @Test
  fun okHttpGetsTheRecordedAnswer() {
    val r = GreetingClient.fetch()
    assertEquals(200, r.code)
    assertEquals("Hello, apksim!", r.greeting)
    assertEquals("recorded", r.replay)
  }

  @Test
  fun httpUrlConnectionGetsTheRecordedAnswer() {
    val r = GreetingClient.fetchWithUrlConnection()
    assertEquals(200, r.code)
    assertEquals("Plain hello", r.greeting)
  }

  /** The app's verifier decides a replayed handshake too, and Android's default takes what the replay presents. */
  @Test
  fun anAppsVerifierDecidesAReplayedHandshake() {
    fun connection() = URL("https://api.apksim.test/v1/verified").openConnection() as HttpsURLConnection
    val asked = mutableListOf<String>()
    val refused = connection()
    refused.hostnameVerifier = HostnameVerifier { host, _ -> asked.add(host) && false }
    assertThrows(SSLPeerUnverifiedException::class.java) { refused.responseCode }
    assertEquals(listOf("api.apksim.test"), asked)

    val accepted = connection()
    accepted.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
    assertEquals(599, accepted.responseCode)  // the handshake passed; the recording lacks the request
    shell("apksim network unmatched clear")
  }

  /** createSocket on the factory's own type goes where every other socket does: the recording, or nowhere. */
  @Suppress("DEPRECATION")
  @Test
  fun aCertificateSocketFactorysSocketsAreReplayedAndGoOfflineToo() {
    val factory = SSLCertificateSocketFactory.getDefault(10_000, null) as SSLCertificateSocketFactory
    fun status(socket: Socket) = socket.use {
      it.getOutputStream().write("GET /v1/sockets HTTP/1.1\r\nHost: api.apksim.test\r\nConnection: close\r\n\r\n".toByteArray())
      it.getInputStream().bufferedReader().readLine().split(" ")[1]
    }
    assertEquals("599", status(factory.createSocket("api.apksim.test", 443)))
    assertEquals("599", status(factory.createSocket(InetAddress.getByName("api.apksim.test"), 443)))
    shell("apksim network unmatched clear")
    try {
      shell("apksim network offline")
      // 192.0.2.1 is for documentation (RFC 5737): a direct connect would wait, not be told the network is unreachable.
      val failed = assertThrows(ConnectException::class.java) {
        factory.createSocket(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)), 443)
      }
      assertTrue("$failed", failed.message!!.contains("ENETUNREACH"))
    } finally {
      shell("apksim network online")
    }
  }

  /** A connection that takes no factory is left as it is, not failed, where the replay would answer it too. */
  @Test
  fun aLibrarysOwnConnectionOpensWhileReplaying() {
    assertTrue(libraryUrl("https://api.apksim.test/v1/library").openConnection() is LibraryConnection)
  }

  @Test
  fun offlineFailsLookupsAndTakesTheNetworkAway() {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    assertNotNull(cm.activeNetwork)
    var lost = 0
    var available = 0
    val callback = object : ConnectivityManager.NetworkCallback() {
      override fun onLost(network: Network) { lost++ }
      override fun onAvailable(network: Network) { available++ }
    }
    cm.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))  // as on a device, it hears of the current network (posted)
    try {
      shell("apksim network offline")
      assertEquals("onLost calls", 1, lost)
      assertNull(cm.activeNetwork)
      val e = runCatching { GreetingClient.fetch() }.exceptionOrNull()
      assertTrue("offline gave $e", e is UnknownHostException || e is IOException)
      assertTrue(runCatching { GreetingClient.fetchWithUrlConnection() }.exceptionOrNull() is UnknownHostException)
      shell("apksim network online")
      assertEquals("onAvailable calls: at registration, then after coming back", 2, available)
      assertNotNull(cm.activeNetwork)
      assertEquals(200, GreetingClient.fetch().code)
    } finally {
      cm.unregisterNetworkCallback(callback)
    }
  }

  /** Run with `--network-profile offline` as well: the Application started with no network. */
  @Test
  fun startsOfflineWhenTheProfileSaysSo() {
    assumeTrue(args.getString("networkProfile") == "offline")
    assertEquals("none", ComposeApp.networkAtStart)
    assertNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
  }

  /** Conditions a test sets are undone before the next one: this runs after the offline test (name order). */
  @Test
  fun p_aTestStartsOnline() {
    assertNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
    assertEquals(200, GreetingClient.fetch().code)
  }

  @Test
  fun anUnmatchedRequestIsAnswered599AndListed() {
    val r = GreetingClient.fetch("/v1/missing")
    assertEquals(599, r.code)
    assertEquals("unmatched", r.replay)
    val listed = shell("apksim network unmatched clear")
    assertTrue(listed, listed.contains("POST https://api.apksim.test/v1/missing"))
  }

  @Test
  fun z_anUnmatchedRequestLeftUnclearedFailsItsTest() {
    assumeTrue(args.getString("unmatchedOnPurpose") == "true")
    assertEquals(599, GreetingClient.fetch("/v1/elsewhere").code)
  }
}
