package dev.apksim.composeapp

import android.net.ssl.EchConfigList
import android.net.ssl.SSLEngines
import android.net.ssl.SSLSockets
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The platform's TLS sockets are supported by android.net.ssl.SSLSockets and take ALPN protocols, as OkHttp's Android
 * platform needs to offer HTTP/2 (without it every connection is HTTP/1.1).
 */
@RunWith(AndroidJUnit4::class)
class TlsAlpnTest {
  /** setEchConfigList(it, null): Kotlin's signature takes no null. */
  private fun noEchConfigs(utility: Class<*>, type: Class<*>, it: Any) {
    utility.getMethod("setEchConfigList", type, EchConfigList::class.java).invoke(null, it, null)
  }

  @Test
  fun platformTlsSocketsAreSupportedAndTakeAlpn() {
    val socket = SSLContext.getDefault().socketFactory.createSocket() as SSLSocket
    socket.use {
      assertTrue(SSLSockets.isSupportedSocket(it))
      SSLSockets.setUseSessionTickets(it, true)
      val params = it.sslParameters
      params.applicationProtocols = arrayOf("h2", "http/1.1")
      it.sslParameters = params
      assertArrayEquals(arrayOf("h2", "http/1.1"), it.sslParameters.applicationProtocols)
      // Supported sockets take the rest of SSLSockets too.
      if (Build.VERSION.SDK_INT >= 37) noEchConfigs(SSLSockets::class.java, SSLSocket::class.java, it)
    }
  }

  @Test
  fun platformTlsEnginesAreSupported() {
    assumeTrue("SSLEngines is API 29", Build.VERSION.SDK_INT >= 29)
    val engine = SSLContext.getDefault().createSSLEngine()
    assertTrue(SSLEngines.isSupportedEngine(engine))
    SSLEngines.setUseSessionTickets(engine, true)
    if (Build.VERSION.SDK_INT >= 37) noEchConfigs(SSLEngines::class.java, SSLEngine::class.java, engine)
  }
}
