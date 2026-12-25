package dev.apksim.composeapp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The device's serial, system features and Build fields, set before Application.onCreate (apksim's --serial,
 * --feature, --build). Without them the serial is a device-like default; with them (CI runs this class with
 * `-e serial S -e feature F -e model M` and the same launch options) the app sees exactly what was given. apksim
 * only: a device or emulator refuses Build.getSerial() to an app without privileged access.
 */
@RunWith(AndroidJUnit4::class)
@SuppressLint("HardwareIds", "MissingPermission")
class DeviceIdentityTest {
  private val args = InstrumentationRegistry.getArguments()

  @Before
  fun onApksimOnly() {
    assumeTrue("apksim's device identity", Build.FINGERPRINT == "robolectric")
  }

  @Test
  fun theSerialLooksLikeADevicesAndIsThereBeforeTheApplicationStarts() {
    val serial = Build.getSerial()
    assertEquals(serial, Build.SERIAL)
    assertEquals("Build.getSerial() in Application.onCreate", serial, ComposeApp.serialAtCreate)
    val expected = args.getString("serial")
    if (expected != null) {
      assertEquals(expected, serial)
    } else {
      assertTrue("16 letters and digits: $serial", serial.matches(Regex("[A-Z][0-9][A-Z0-9]{14}")))
    }
  }

  @Test
  fun aFeatureGivenAtLaunchIsThereBeforeTheApplicationStarts() {
    val feature = args.getString("feature")
    assumeTrue("run with -e feature NAME and --feature NAME", feature != null)
    val pm = InstrumentationRegistry.getInstrumentation().targetContext.packageManager
    assertTrue(feature, pm.hasSystemFeature(feature!!))
    if (feature == PackageManager.FEATURE_CAMERA_ANY) assertEquals(true, ComposeApp.cameraAnyAtCreate)
  }

  @Test
  fun aDefaultFeatureTakenAwayAtLaunchIsGone() {
    val feature = args.getString("absentFeature")
    assumeTrue("run with -e absentFeature NAME and --feature NAME=false", feature != null)
    val pm = InstrumentationRegistry.getInstrumentation().targetContext.packageManager
    assertFalse(feature, pm.hasSystemFeature(feature!!))
    assertFalse(feature, pm.systemAvailableFeatures.any { it.name == feature })
  }

  @Test
  fun bluetoothOffAtLaunchIsOffBeforeTheApplicationStarts() {
    assumeTrue("run with -e bluetooth off and --bluetooth off", args.getString("bluetooth") == "off")
    val adapter = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(BluetoothManager::class.java).adapter
    assertFalse(adapter.isEnabled)
    assertEquals(BluetoothAdapter.STATE_OFF, adapter.state)
    assertEquals(false, ComposeApp.bluetoothOnAtCreate)
  }

  // Before the Application class is initialized, so a library loaded there reads the same ABI as Java does.
  @Test
  fun theAbisAreThereWhenTheApplicationClassIsInitialized() {
    assertEquals("${Build.SUPPORTED_ABIS.joinToString(",")} ${Build.SUPPORTED_ABIS[0]}", ComposeApp.abisAtClassInit)
    assertTrue(Build.SUPPORTED_ABIS[0].endsWith("64-v8a") || Build.SUPPORTED_ABIS[0] == "x86_64")
  }

  // A 64-bit-only device of the host's architecture, whose ABI is the one the app's libraries are loaded for.
  // Robolectric's build.prop said armeabi-v7a, which FlutterLoader printed as the ABI it looked for.
  @Test
  fun theAbisAreA64BitDevicesOfTheHostsArchitecture() {
    val abi = Build.SUPPORTED_ABIS.joinToString(",")
    assertTrue(abi, abi == "arm64-v8a" || abi == "x86_64")
    assertEquals(abi, Build.CPU_ABI)
    assertEquals(abi, Build.SUPPORTED_64_BIT_ABIS.joinToString(","))
    assertEquals(0, Build.SUPPORTED_32_BIT_ABIS.size)
  }

  // A device's Build fields are fixed before the app's first line: attachBaseContext sees the ones onCreate does.
  @Test
  fun theBuildFieldsAreThereInAttachBaseContext() {
    @Suppress("DEPRECATION")
    val now = "abis=${Build.SUPPORTED_ABIS.joinToString(",")} time=${Build.TIME} serial=${Build.SERIAL} model=${Build.MODEL}"
    assertEquals(now, ComposeApp.identityAtAttach)
  }

  @Test
  fun aBuildFieldGivenAtLaunchIsThereBeforeTheApplicationStarts() {
    val model = args.getString("model")
    assumeTrue("run with -e model M and --build MODEL=M", model != null)
    assertEquals(model, Build.MODEL)
    assertEquals(model, ComposeApp.modelAtCreate)
  }
}
