package dev.apksim.gmsfixture.oldfcm;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

public class OldMessagingService extends FirebaseMessagingService {
  @Override
  public void onMessageReceived(RemoteMessage message) {
    RemoteMessage.Notification n = message.getNotification();
    OldFcmActivity.line("oldfcm.message", "data=" + new java.util.TreeMap<>(message.getData())
        + (n == null ? "" : " title=" + n.getTitle()));
  }
}
