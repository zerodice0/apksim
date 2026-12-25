package dev.apksim.gmsfixture;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.ChannelClient;
import com.google.android.gms.wearable.DataEventBuffer;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.WearableListenerService;
import java.nio.charset.StandardCharsets;

/** The manifest's service for each Data Layer action, as a shipped app declares it: reports what reaches it. */
public class WearListenerService extends WearableListenerService {
  @Override
  public void onDataChanged(DataEventBuffer events) {
    for (var event : events) Report.line("wear.service.data", WearText.event(event));
  }

  @Override
  public void onMessageReceived(MessageEvent message) {
    Report.line("wear.service.message", WearText.message(message));
  }

  @Override
  public Task<byte[]> onRequest(String node, String path, byte[] data) {
    Report.line("wear.service.request", path + " " + WearText.text(data));
    return Tasks.forResult(("service answers " + WearText.text(data)).getBytes(StandardCharsets.UTF_8));
  }

  @Override
  public void onCapabilityChanged(CapabilityInfo info) {
    Report.line("wear.service.capability", WearText.capability(info));
  }

  @Override
  public void onChannelOpened(ChannelClient.Channel channel) {
    WearScreen.opened(channel);
    Report.line("wear.service.channel", "opened " + channel.getPath());
  }

  @Override
  public void onChannelClosed(ChannelClient.Channel channel, int reason, int error) {
    Report.line("wear.service.channel", "closed " + channel.getPath() + " reason=" + reason + " error=" + error);
  }

  @Override
  public void onInputClosed(ChannelClient.Channel channel, int reason, int error) {
    Report.line("wear.service.channel", "input closed " + channel.getPath() + " reason=" + reason);
  }
}
