package dev.apksim.composeapp

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Security
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android's "AndroidKeyStoreBCWorkaround" provider, which libraries ask by name for operations on Android Keystore
 * keys. The RSA case is what flutter_secure_storage does to keep its AES key: an RSA pair in the keystore, the AES
 * key wrapped with the public key from the keystore's certificate and unwrapped with the private key.
 */
@RunWith(AndroidJUnit4::class)
class KeyStoreWorkaroundTest {
  private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

  @After
  fun deleteKeys() {
    for (alias in listOf(RSA, AES_GCM, AES_CBC, HMAC, EC, PSS)) if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
  }

  private fun rsaPair() {
    KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
      initialize(
        KeyGenParameterSpec.Builder(RSA, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
          .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1, KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
          .setKeySize(2048)
          .build()
      )
    }.generateKeyPair()
  }

  private fun secretKey(alias: String, algorithm: String, purposes: Int, configure: KeyGenParameterSpec.Builder.() -> Unit): SecretKey =
    KeyGenerator.getInstance(algorithm, "AndroidKeyStore").apply {
      init(KeyGenParameterSpec.Builder(alias, purposes).apply(configure).build())
    }.generateKey()

  @Test
  fun isInstalled() {
    assertNotNull(Security.getProvider(PROVIDER))
  }

  @Test
  fun wrapsAnAesKeyWithAKeystoreRsaPairAsFlutterSecureStorageDoes() {
    rsaPair()
    val aes = SecretKeySpec(ByteArray(16) { it.toByte() }, "AES")
    val wrapper = Cipher.getInstance("RSA/ECB/PKCS1Padding", PROVIDER)
    wrapper.init(Cipher.WRAP_MODE, keyStore.getCertificate(RSA).publicKey)
    val wrapped = wrapper.wrap(aes)

    val unwrapper = Cipher.getInstance("RSA/ECB/PKCS1Padding", PROVIDER)
    unwrapper.init(Cipher.UNWRAP_MODE, keyStore.getKey(RSA, null) as PrivateKey)
    assertArrayEquals(aes.encoded, unwrapper.unwrap(wrapped, "AES", Cipher.SECRET_KEY).encoded)
  }

  /** Android's OAEP with SHA-256 uses MGF1 with SHA-1 when the app gives no parameters (the JDK's uses SHA-256). */
  @Test
  fun oaepWithSha256UsesMgf1WithSha1UnlessTold() {
    rsaPair()
    val plain = "secret".toByteArray()
    val encrypt = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding", PROVIDER)
    encrypt.init(Cipher.ENCRYPT_MODE, keyStore.getCertificate(RSA).publicKey)
    val sealed = encrypt.doFinal(plain)

    val decrypt = Cipher.getInstance("RSA/None/OAEPWithSHA-256AndMGF1Padding", PROVIDER)
    val spec = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
    decrypt.init(Cipher.DECRYPT_MODE, keyStore.getKey(RSA, null) as PrivateKey, spec)
    assertArrayEquals(plain, decrypt.doFinal(sealed))
  }

  @Test
  fun aesWithKeystoreKeys() {
    val plain = "seventeen bytes!!".toByteArray()
    val gcmKey = secretKey(AES_GCM, KeyProperties.KEY_ALGORITHM_AES, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT) {
      setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
    }
    val gcm = Cipher.getInstance("AES/GCM/NoPadding", PROVIDER)
    gcm.init(Cipher.ENCRYPT_MODE, gcmKey)
    val gcmSealed = gcm.doFinal(plain)
    gcm.init(Cipher.DECRYPT_MODE, gcmKey, GCMParameterSpec(128, gcm.iv))
    assertArrayEquals(plain, gcm.doFinal(gcmSealed))

    val cbcKey = secretKey(AES_CBC, KeyProperties.KEY_ALGORITHM_AES, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT) {
      setBlockModes(KeyProperties.BLOCK_MODE_CBC).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_PKCS7)
    }
    val cbc = Cipher.getInstance("AES/CBC/PKCS7Padding", PROVIDER)
    cbc.init(Cipher.ENCRYPT_MODE, cbcKey)
    val cbcSealed = cbc.doFinal(plain)
    assertEquals(32, cbcSealed.size)
    cbc.init(Cipher.DECRYPT_MODE, cbcKey, IvParameterSpec(cbc.iv))
    assertArrayEquals(plain, cbc.doFinal(cbcSealed))
  }

  @Test
  fun macAndSignaturesWithKeystoreKeys() {
    val hmacKey = secretKey(HMAC, KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KeyProperties.PURPOSE_SIGN) {}
    val mac = Mac.getInstance("HmacSHA256", PROVIDER)
    mac.init(hmacKey)
    val tag = mac.doFinal("data".toByteArray())
    assertEquals(32, tag.size)
    mac.init(hmacKey)
    assertArrayEquals(tag, mac.doFinal("data".toByteArray()))

    val ec = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
      initialize(KeyGenParameterSpec.Builder(EC, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
        .setDigests(KeyProperties.DIGEST_SHA256).build())
    }.generateKeyPair()
    assertTrue(signsAndVerifies("SHA256withECDSA", ec.private, keyStore.getCertificate(EC).publicKey))

    val rsa = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
      initialize(KeyGenParameterSpec.Builder(PSS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
        .setDigests(KeyProperties.DIGEST_SHA256).setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PSS).build())
    }.generateKeyPair()
    assertTrue(signsAndVerifies("SHA256withRSA/PSS", rsa.private, keyStore.getCertificate(PSS).publicKey))
  }

  private fun signsAndVerifies(algorithm: String, private: PrivateKey, public: java.security.PublicKey): Boolean {
    val data = "signed".toByteArray()
    val signature = Signature.getInstance(algorithm, PROVIDER).run {
      initSign(private)
      update(data)
      sign()
    }
    return Signature.getInstance(algorithm, PROVIDER).run {
      initVerify(public)
      update(data)
      verify(signature)
    }
  }

  private companion object {
    const val PROVIDER = "AndroidKeyStoreBCWorkaround"
    const val RSA = "workaround-test-rsa"
    const val AES_GCM = "workaround-test-aes-gcm"
    const val AES_CBC = "workaround-test-aes-cbc"
    const val HMAC = "workaround-test-hmac"
    const val EC = "workaround-test-ec"
    const val PSS = "workaround-test-pss"
  }
}
