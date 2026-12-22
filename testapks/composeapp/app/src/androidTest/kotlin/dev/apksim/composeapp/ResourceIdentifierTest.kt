package dev.apksim.composeapp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Resources.getIdentifier with a resource written as in XML, "@type/name", which flutter_local_notifications passes for
 * a notification's icon: a device skips the "@".
 */
@RunWith(AndroidJUnit4::class)
class ResourceIdentifierTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val res = context.resources
  private val pkg = context.packageName

  @Test
  fun aLeadingAtSignIsSkipped() {
    assertEquals(R.mipmap.ic_launcher, res.getIdentifier("@mipmap/ic_launcher", "drawable", pkg))
    assertEquals(R.drawable.ic_launcher_foreground, res.getIdentifier("@drawable/ic_launcher_foreground", null, pkg))
    assertEquals(R.drawable.ic_launcher_foreground, res.getIdentifier("@ic_launcher_foreground", "drawable", pkg))
    assertEquals(R.mipmap.ic_launcher, res.getIdentifier("@$pkg:mipmap/ic_launcher", null, null))
    assertEquals(android.R.drawable.ic_dialog_info, res.getIdentifier("@android:drawable/ic_dialog_info", null, null))
  }

  @Test
  fun aNameMissingItsTypeOrPackageIsNotFound() {
    assertEquals(0, res.getIdentifier("@drawable/ic_launcher_foreground", null, null))
    assertEquals(0, res.getIdentifier("ic_launcher_foreground", null, pkg))
    assertEquals(0, res.getIdentifier("@@drawable/ic_launcher_foreground", null, pkg))
    assertEquals(0, res.getIdentifier("@", "drawable", pkg))
  }
}
