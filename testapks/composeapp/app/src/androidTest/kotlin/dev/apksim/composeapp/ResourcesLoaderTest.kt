package dev.apksim.composeapp

import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A ResourcesLoader of a whole APK (ResourcesProvider.loadFromApk on a descriptor), over other resources: how
 * Google Play services gives its modules their resources. Robolectric read the descriptor as a resource table, so none
 * of the APK's resources were found.
 */
@RunWith(AndroidJUnit4::class)
class ResourcesLoaderTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext

  @Test
  fun anApksResourcesAreFoundThroughALoader() {
    val res = InstrumentationRegistry.getInstrumentation().context.resources  // the test APK's, not the app's
    val loader = ResourcesLoader()
    ParcelFileDescriptor.open(File(context.applicationInfo.sourceDir), ParcelFileDescriptor.MODE_READ_ONLY).use {
      loader.addProvider(ResourcesProvider.loadFromApk(it))
    }
    res.addLoaders(loader)
    try {
      assertEquals("ComposeApp", res.getString(R.string.app_name))
      assertNotNull(res.getDrawable(R.drawable.ic_launcher_foreground, null))  // a file in the APK
    } finally {
      res.removeLoaders(loader)
    }
  }
}
