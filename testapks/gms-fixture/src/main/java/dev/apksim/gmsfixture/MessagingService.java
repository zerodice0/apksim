package dev.apksim.gmsfixture;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

public class MessagingService extends FirebaseMessagingService {
  @Override
  public void onNewToken(String token) {
    FcmScreen.token(this, "fcm.newToken", token);
  }

  @Override
  public void onMessageReceived(RemoteMessage message) {
    RemoteMessage.Notification n = message.getNotification();
    Report.line("fcm.message", "from=" + message.getFrom() + " id=" + message.getMessageId()
        + " data=" + new java.util.TreeMap<>(message.getData())
        + (n == null ? "" : " title=" + n.getTitle() + " body=" + n.getBody())
        + " priority=" + message.getPriority() + " original=" + message.getOriginalPriority());
  }

  @Override
  public void onRegistered(String installationId) {
    Report.line("fcm.onRegistered", "ok " + installationId);
  }

  @Override
  public void onUnregistered(String installationId) {
    Report.line("fcm.onUnregistered", "ok " + installationId);
  }
}
