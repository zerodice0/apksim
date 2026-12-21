package dev.apksim;

import android.app.PendingIntent;
import android.media.MediaRecorder;
import android.telephony.SmsManager;
import java.util.ArrayList;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import dev.apksim.video.ShadowSimMediaRecorder;
import org.robolectric.shadows.ShadowSmsManager;

/**
 * Robolectric's stand-ins for subsystems apksim lacks, unchanged but for one line the first time an app really uses one
 * ({@link KnownGaps#used}): they do nothing and say nothing, so a message is never sent and a recording is empty, with
 * no cause to find. (A WebView's is dev.apksim.web.ShadowSimWebView, which says so only where WebKit is not there.)
 * Lazy (SimRunner.BASE_SHADOWS): an app that only refers to these classes loads none of it.
 */
final class ShadowKnownGaps {
  private ShadowKnownGaps() {}

  @Implements(SmsManager.class)
  public static class ShadowAnnouncedSmsManager extends ShadowSmsManager {
    @Implementation
    @Override
    protected void sendTextMessage(String to, String center, String text, PendingIntent sent, PendingIntent delivered) {
      KnownGaps.used("telephony-sms", "SmsManager.sendTextMessage");
      super.sendTextMessage(to, center, text, sent, delivered);
    }

    @Implementation
    @Override
    protected void sendTextMessage(String to, String center, String text, PendingIntent sent, PendingIntent delivered, long id) {
      KnownGaps.used("telephony-sms", "SmsManager.sendTextMessage");
      super.sendTextMessage(to, center, text, sent, delivered, id);
    }

    @Implementation
    @Override
    protected void sendMultipartTextMessage(String to, String center, ArrayList<String> parts, ArrayList<PendingIntent> sent,
        ArrayList<PendingIntent> delivered) {
      KnownGaps.used("telephony-sms", "SmsManager.sendMultipartTextMessage");
      super.sendMultipartTextMessage(to, center, parts, sent, delivered);
    }
  }

  @Implements(MediaRecorder.class)
  public static class ShadowAnnouncedMediaRecorder extends ShadowSimMediaRecorder {
    @Implementation
    @Override
    protected void start() {
      if (hasAudio()) KnownGaps.used("microphone", "MediaRecorder.start");
      super.start();
    }
  }
}
