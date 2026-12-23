package dev.apksim;

import android.app.PendingIntent;
import android.os.Process;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPendingIntent;

/**
 * --play-services real: a PendingIntent's creator is the app that made it, as on a device. Robolectric leaves the uid 0,
 * and Play services accepts an auth delegate's PendingIntent only from a Google app's uid.
 */
@Implements(PendingIntent.class)
public class ShadowRealGmsPendingIntent extends ShadowPendingIntent {
  @Implementation
  @Override
  protected int getCreatorUid() {
    int uid = super.getCreatorUid();
    return uid == 0 ? Process.myUid() : uid;
  }
}
