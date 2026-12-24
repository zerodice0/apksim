package dev.apksim.composeapp

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * LocationManager without the location permissions, with the coarse one alone, and with the location setting off, as
 * Android answers it. apksim only: the fixes come from `apksim location`, and a permission is revoked in place.
 */
@RunWith(AndroidJUnit4::class)
class LocationAccessTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext
  private val manager get() = context.getSystemService(LocationManager::class.java)

  private fun shell(command: String): String {
    val pfd = instrumentation.uiAutomation.executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
  }

  /** Runs the main queue (apksim: the test is on the main thread) until [done], for up to 10 s. */
  private fun waitFor(what: String, done: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 10_000
    while (!done()) {
      assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
      instrumentation.waitForIdleSync()
      Thread.sleep(50)
    }
  }

  private fun grant(permission: String) {
    instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
    assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(permission))
  }

  private fun at(latitude: Double, longitude: Double) {
    shell("apksim location $latitude $longitude")
    instrumentation.waitForIdleSync()
  }

  private class Fixes : LocationListener {
    val received = mutableListOf<Location>()
    var disabled = false

    override fun onLocationChanged(location: Location) {
      received += location
    }

    override fun onProviderDisabled(provider: String) {
      disabled = true
    }
  }

  private fun listen(): Fixes {
    val fixes = Fixes()
    manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, fixes, Looper.getMainLooper())
    return fixes
  }

  private fun assertExact(latitude: Double, location: Location) {
    assertEquals(latitude, location.latitude, 1e-6)
  }

  /** AOSP's coarsening: elsewhere, within a few km, and no better than 2000 m. */
  private fun assertCoarse(latitude: Double, location: Location) {
    assertTrue("accuracy ${location.accuracy}", location.accuracy >= 2000f)
    assertTrue("latitude ${location.latitude}", location.latitude != latitude)
    assertEquals(latitude, location.latitude, 0.05)
  }

  @Before
  fun noLocationPermission() {
    assumeTrue("apksim only", Build.FINGERPRINT == "robolectric")
    shell("apksim permission revoke ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION")
  }

  @Test
  fun withoutAPermissionLocationManagerThrows() {
    val calls = listOf<() -> Unit>(
      { manager.getLastKnownLocation(LocationManager.GPS_PROVIDER) },
      { manager.getCurrentLocation(LocationManager.GPS_PROVIDER, null, context.mainExecutor) {} },
      { manager.removeUpdates(listen()) },
    )
    for (call in calls) {
      val refused = assertThrows(SecurityException::class.java) { call() }
      assertTrue(refused.message, refused.message!!.endsWith(
        "does not have android.permission.ACCESS_COARSE_LOCATION or android.permission.ACCESS_FINE_LOCATION."))
    }
    grant(Manifest.permission.ACCESS_FINE_LOCATION)
    for (call in calls) call()
  }

  @Test
  fun theCoarseLocationAloneGivesCoarseFixesTenMinutesApart() {
    shell("apksim permission grant ACCESS_COARSE_LOCATION")
    val fixes = listen()
    at(37.5665, 126.978)
    waitFor("a fix") { fixes.received.isNotEmpty() }
    at(35.1796, 129.0756)
    assertEquals("one fix in 10 minutes", 1, fixes.received.size)
    assertCoarse(37.5665, fixes.received[0])
    // The last location is held as long, so it does not say what the throttled updates leave out.
    assertCoarse(37.5665, manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)!!)
    manager.removeUpdates(fixes)
  }

  @Test
  fun aRequestMadeWithTheCoarseLocationStaysCoarse() {
    shell("apksim permission grant ACCESS_COARSE_LOCATION")
    val before = listen()
    grant(Manifest.permission.ACCESS_FINE_LOCATION)
    at(37.5665, 126.978)
    waitFor("a fix") { before.received.isNotEmpty() }
    assertCoarse(37.5665, before.received[0])
    assertExact(37.5665, manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)!!)

    val after = listen()
    at(35.1796, 129.0756)
    waitFor("a fix for the request made with the fine location") { after.received.isNotEmpty() }
    assertExact(35.1796, after.received.last())
    manager.removeUpdates(before)
    manager.removeUpdates(after)
  }

  @Test
  fun locationOffAnswersNullAndForgets() {
    grant(Manifest.permission.ACCESS_FINE_LOCATION)
    at(37.5665, 126.978)
    assertNotNull(manager.getLastKnownLocation(LocationManager.GPS_PROVIDER))
    val fixes = listen()

    shell("settings put secure location_mode 0")
    waitFor("the listener to hear of it") { fixes.disabled }
    assertFalse(manager.isLocationEnabled)
    assertNull(manager.getLastKnownLocation(LocationManager.GPS_PROVIDER))
    var answered = false
    var current: Location? = null
    manager.getCurrentLocation(LocationManager.GPS_PROVIDER, null, context.mainExecutor) {
      current = it
      answered = true
    }
    waitFor("getCurrentLocation to answer at once") { answered }
    assertNull(current)

    shell("settings put secure location_mode 3")
    waitFor("the setting") { manager.isLocationEnabled }
    assertNull("forgotten while it was off", manager.getLastKnownLocation(LocationManager.GPS_PROVIDER))
    at(35.1796, 129.0756)
    assertExact(35.1796, manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)!!)
    manager.removeUpdates(fixes)
  }
}
