package dev.apksim;

import android.app.slice.SliceManager;
import android.net.Uri;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSliceManager;

/**
 * --play-services real: Google Play services grants slice access to apps that are not installed here. A device's
 * SliceManagerService takes that without complaint; Robolectric's threw, which ended the process.
 */
@Implements(value = SliceManager.class, minSdk = 28)
public class ShadowRealGmsSliceManager extends ShadowSliceManager {
  @Implementation
  @Override
  protected void grantSlicePermission(String toPackage, Uri uri) {
    try {
      super.grantSlicePermission(toPackage, uri);
    } catch (RuntimeException e) {
      // The package is not installed.
    }
  }
}
