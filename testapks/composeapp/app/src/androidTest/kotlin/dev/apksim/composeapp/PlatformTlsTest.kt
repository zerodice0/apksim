package dev.apksim.composeapp

import android.net.SSLCertificateSocketFactory
import android.net.SSLSessionCache
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Security
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android's TLS names and factory: the "AndroidOpenSSL" provider and android.net.SSLCertificateSocketFactory, with the
 * certificate and host name checks a device makes. The server is on the loopback, with a certificate for "localhost"
 * only, from a CA made for this test.
 */
@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class PlatformTlsTest {
  private lateinit var server: ServerSocket

  private val port get() = server.localPort

  @Before
  fun startServer() {
    val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der(LEAF_KEY)))
    val store = KeyStore.getInstance("PKCS12")
    store.load(null, null)
    store.setKeyEntry("leaf", key, CharArray(0), arrayOf(cert(LEAF), cert(CA)))
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keys.init(store, CharArray(0))
    val context = SSLContext.getInstance("TLS")
    context.init(keys.keyManagers, null, null)
    server = context.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("localhost"))
    thread(isDaemon = true) {
      while (true) {
        val client = runCatching { server.accept() as SSLSocket }.getOrNull() ?: break
        thread(isDaemon = true) { runCatching { client.use(::serve) } }
      }
    }
  }

  /** Echoes a line, or answers HTTP requests with "ok", keeping the connection for a path under /keep. */
  private fun serve(client: SSLSocket) {
    if (Build.VERSION.SDK_INT >= 29) {
      client.sslParameters = client.sslParameters.apply { applicationProtocols = arrayOf("http/1.1") }
    }
    val input = client.inputStream.bufferedReader()
    while (true) {
      val line = input.readLine() ?: return
      val http = line.startsWith("GET ")
      val keep = http && line.startsWith("GET /keep")
      val reply = if (http) {
        while (!input.readLine().isNullOrEmpty()) Unit
        val close = if (keep) "" else "Connection: close\r\n"
        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n$close\r\nok"
      } else {
        "$line\n"
      }
      client.outputStream.write(reply.toByteArray())
      client.outputStream.flush()
      if (!keep) return
    }
  }

  @After
  fun stopServer() = server.close()

  private fun echo(socket: Socket) {
    socket.getOutputStream().write("ping\n".toByteArray())
    assertEquals("ping", socket.getInputStream().bufferedReader().readLine())
  }

  private fun trustingTheTestCa(): Array<TrustManager> {
    val store = KeyStore.getInstance(KeyStore.getDefaultType())
    store.load(null, null)
    store.setCertificateEntry("ca", cert(CA))
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(store)
    return factory.trustManagers
  }

  private fun secureFactory(cache: SSLSessionCache? = null): SSLCertificateSocketFactory =
    (SSLCertificateSocketFactory.getDefault(10_000, cache) as SSLCertificateSocketFactory)
      .also { it.setTrustManagers(trustingTheTestCa()) }

  /** A plain socket connected to the server, for a factory to layer TLS on. */
  private fun plain() = Socket("localhost", port)

  @Test
  fun androidOpenSslIsAProvider() {
    val provider = Security.getProvider("AndroidOpenSSL")
    assertNotNull(provider)
    val context = SSLContext.getInstance("TLS", "AndroidOpenSSL")
    assertEquals("AndroidOpenSSL", context.provider.name)

    val key = SecretKeySpec(ByteArray(16) { it.toByte() }, "AES")
    val iv = GCMParameterSpec(128, ByteArray(12))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding", "AndroidOpenSSL")
    assertEquals("AndroidOpenSSL", cipher.provider.name)
    cipher.init(Cipher.ENCRYPT_MODE, key, iv)
    val sealed = cipher.doFinal("secret".toByteArray())
    cipher.init(Cipher.DECRYPT_MODE, key, iv)
    assertEquals("secret", String(cipher.doFinal(sealed)))
    // Android's name for the padding, and a mode that is not the JDK's default.
    val blocks = Cipher.getInstance("AES/CBC/PKCS7Padding", "AndroidOpenSSL")
    blocks.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(ByteArray(16)))
    val padded = blocks.doFinal("secret".toByteArray())
    blocks.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(ByteArray(16)))
    assertEquals("secret", String(blocks.doFinal(padded)))
    assertArrayEquals(
      MessageDigest.getInstance("SHA-256").digest(sealed), MessageDigest.getInstance("SHA-256", provider).digest(sealed))

    // Its sockets check the chain, against the system's roots unless the app gives trust managers.
    context.init(null, null, null)
    assertThrows(SSLHandshakeException::class.java) {
      context.socketFactory.createSocket("localhost", port).use(::echo)
    }
    context.init(null, trustingTheTestCa(), null)
    context.socketFactory.createSocket("localhost", port).use(::echo)
  }

  @Test
  fun certificateSocketFactoryChecksTheHostName() {
    val cache = SSLSessionCache(InstrumentationRegistry.getInstrumentation().targetContext)
    val factory = secureFactory(cache)
    factory.createSocket("localhost", port).use(::echo)
    factory.createSocket(plain(), "localhost", port, true).use(::echo)
    assertThrows(SSLPeerUnverifiedException::class.java) {
      factory.createSocket(plain(), "wrong.example", port, true)
    }
  }

  @Test
  fun certificateSocketFactoryRefusesAnUntrustedChain() {
    val factory = SSLCertificateSocketFactory.getDefault(10_000, null)
    assertThrows(SSLException::class.java) { factory.createSocket("localhost", port) }
  }

  @Test
  fun anInsecureCertificateSocketFactoryChecksNothing() {
    val factory = SSLCertificateSocketFactory.getInsecure(10_000, null)
    factory.createSocket(plain(), "wrong.example", port, true).use(::echo)
  }

  /** As org.apache.http's factory uses it: an unconnected socket, whose host name the caller checks. */
  @Test
  fun anUnconnectedSocketLeavesTheHostNameToTheCaller() {
    val factory = secureFactory()
    (factory.createSocket() as SSLSocket).use { socket ->
      factory.setUseSessionTickets(socket, true)
      factory.setHostname(socket, "localhost")
      socket.connect(InetSocketAddress("localhost", port), 10_000)
      socket.startHandshake()
      echo(socket)
    }
    // A name the certificate is not for, as an address: nothing checks it for the caller.
    factory.createSocket(InetAddress.getByName("localhost"), port).use(::echo)
  }

  @Test
  fun theDefaultHostnameVerifierReadsTheCertificate() {
    secureFactory().createSocket("localhost", port).use { socket ->
      val session = (socket as SSLSocket).session
      assertTrue(HttpsURLConnection.getDefaultHostnameVerifier().verify("localhost", session))
      assertFalse(HttpsURLConnection.getDefaultHostnameVerifier().verify("wrong.example", session))
    }
  }

  @Test
  fun anHttpsConnectionTakesTheCertificateSocketFactory() {
    val connection = URL("https://localhost:$port/").openConnection() as HttpsURLConnection
    connection.sslSocketFactory = secureFactory()
    assertEquals("ok", connection.inputStream.bufferedReader().readText())
    connection.disconnect()
  }

  private fun https(path: String = "/"): HttpsURLConnection =
    URL("https://localhost:$port$path").openConnection() as HttpsURLConnection

  private fun HttpsURLConnection.body() = inputStream.bufferedReader().readText()

  private fun trustingContext(): SSLSocketFactory =
    SSLContext.getInstance("TLS").apply { init(null, trustingTheTestCa(), null) }.socketFactory

  /** Records the names it is asked about and answers as told. */
  private class Asked(private val answer: Boolean) : HostnameVerifier {
    val names = mutableListOf<String>()

    override fun verify(hostname: String, session: SSLSession): Boolean {
      names += hostname
      return answer
    }
  }

  /** As on a device, where the verifier decides every handshake, also when the certificate names the URL's host. */
  @Test
  fun anAppsHostnameVerifierDecidesEveryHandshake() {
    val factory = trustingContext()
    val refusing = Asked(false)
    val refused = https().apply {
      hostnameVerifier = refusing
      sslSocketFactory = factory
    }
    assertThrows(SSLPeerUnverifiedException::class.java) { refused.body() }
    assertEquals(listOf("localhost"), refusing.names)

    val accepting = Asked(true)
    val connection = https().apply {
      sslSocketFactory = factory
      hostnameVerifier = accepting
    }
    assertSame(accepting, connection.hostnameVerifier)
    assertEquals("ok", connection.body())
    assertEquals(listOf("localhost"), accepting.names)
  }

  @Test
  fun aDefaultVerifierTheAppSetsDecidesToo() {
    val before = HttpsURLConnection.getDefaultHostnameVerifier()
    val refusing = Asked(false)
    HttpsURLConnection.setDefaultHostnameVerifier(refusing)
    try {
      val connection = https().apply { sslSocketFactory = trustingContext() }
      assertSame(refusing, connection.hostnameVerifier)
      assertThrows(SSLPeerUnverifiedException::class.java) { connection.body() }
      assertEquals(listOf("localhost"), refusing.names)
    } finally {
      HttpsURLConnection.setDefaultHostnameVerifier(before)
    }
  }

  /** A kept connection one verifier accepted is not another's. */
  @Test
  fun aKeptConnectionIsNotSharedBetweenVerifiers() {
    val factory = trustingContext()
    fun connection(verifier: HostnameVerifier) = https("/keep").apply {
      sslSocketFactory = factory
      hostnameVerifier = verifier
    }
    assertEquals("ok", connection(Asked(true)).body())
    val refusing = Asked(false)
    assertThrows(SSLPeerUnverifiedException::class.java) { connection(refusing).body() }
    assertEquals(listOf("localhost"), refusing.names)
  }

  @Test
  fun anUntouchedConnectionsVerifierIsTheDefault() {
    val verifier = https().hostnameVerifier
    assertSame(HttpsURLConnection.getDefaultHostnameVerifier(), verifier)
    secureFactory().createSocket("localhost", port).use { socket ->
      assertTrue(verifier.verify("localhost", (socket as SSLSocket).session))
      assertFalse(verifier.verify("wrong.example", socket.session))
    }
  }

  private companion object {
    fun der(pem: String): ByteArray =
      android.util.Base64.decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""), android.util.Base64.DEFAULT)

    fun cert(pem: String): X509Certificate =
      CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der(pem))) as X509Certificate

    /** CN=apksim tls test CA, self-signed, 2020 to 2120. */
    const val CA = """
-----BEGIN CERTIFICATE-----
MIIBfzCCASagAwIBAgIUIgXd+eFgAjM8dYuRwVYGYqflXNQwCgYIKoZIzj0EAwIw
HTEbMBkGA1UEAwwSYXBrc2ltIHRscyB0ZXN0IENBMCAXDTIwMDEwMTAwMDAwMFoY
DzIxMjAwMTAxMDAwMDAwWjAdMRswGQYDVQQDDBJhcGtzaW0gdGxzIHRlc3QgQ0Ew
WTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQmndekoaw1Gjpwgz6hx9gy1KSrbTbV
eV3SUuY5AMd5cJcKt5CscdTAmx8D2rsNMBFKvQrS+t6ZDJEZQZPzyUg7o0IwQDAd
BgNVHQ4EFgQUF3ue2TUH/IgX5KDKlIGSp83rJ2IwDwYDVR0TAQH/BAUwAwEB/zAO
BgNVHQ8BAf8EBAMCAQYwCgYIKoZIzj0EAwIDRwAwRAIgKBNFe1wu+hZFKtZbeN+Z
BIFSGSbarccGFfWHUqrGKyECIEOHhlEWo0HKWlqZdINdahDj3f3rZWZHvsZfptjm
O/bI
-----END CERTIFICATE-----
"""

    /** CN=localhost, subject alternative name DNS:localhost only, issued by the CA (serverAuth). */
    const val LEAF = """
-----BEGIN CERTIFICATE-----
MIIBhzCCAS6gAwIBAgIBAjAKBggqhkjOPQQDAjAdMRswGQYDVQQDDBJhcGtzaW0g
dGxzIHRlc3QgQ0EwIBcNMjAwMTAxMDAwMDAwWhgPMjEyMDAxMDEwMDAwMDBaMBQx
EjAQBgNVBAMMCWxvY2FsaG9zdDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABJFi
Bb8EiL0hH9OyASPWITk8yqLKQ/ciOF5OmmPNc9QSl4Vt0ilaokPMQB+P6cU67teT
bPBgDj6j5N0oRaFtWT2jZjBkMAkGA1UdEwQCMAAwCwYDVR0PBAQDAgeAMBMGA1Ud
JQQMMAoGCCsGAQUFBwMBMBQGA1UdEQQNMAuCCWxvY2FsaG9zdDAfBgNVHSMEGDAW
gBQXe57ZNQf8iBfkoMqUgZKnzesnYjAKBggqhkjOPQQDAgNHADBEAiBkj4eoGonh
SGG+yriNS5HASSdhS16hmeriq7Y2C2Q5AAIgavkDJIp3Po6KA2QWJ+B2Wwi3LH2A
Yhd5mv9yOYGQEjY=
-----END CERTIFICATE-----
"""

    /** The leaf's key, made for this test alone. */
    const val LEAF_KEY = """
-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgfUJ/KpjT9K0m/Wtg
i8dvKlW/G7vgh4hsbikD53VMmpGhRANCAASRYgW/BIi9IR/TsgEj1iE5PMqiykP3
IjheTppjzXPUEpeFbdIpWqJDzEAfj+nFOu7Xk2zwYA4+o+TdKEWhbVk9
-----END PRIVATE KEY-----
"""
  }
}
