package dev.apksim.gmsfixture;

import com.google.android.gms.wearable.ChannelClient;

/** A channel callback that reports each event, under its own line name. */
final class WearChannels extends ChannelClient.ChannelCallback {
  private final String line;

  WearChannels(String line) {
    this.line = line;
  }

  @Override
  public void onChannelOpened(ChannelClient.Channel channel) {
    WearScreen.opened(channel);
    Report.line(line, "opened " + channel.getPath());
  }

  @Override
  public void onChannelClosed(ChannelClient.Channel channel, int reason, int error) {
    Report.line(line, "closed " + channel.getPath() + " reason=" + reason + " error=" + error);
  }

  @Override
  public void onInputClosed(ChannelClient.Channel channel, int reason, int error) {
    Report.line(line, "input closed " + channel.getPath() + " reason=" + reason + " error=" + error);
  }

  @Override
  public void onOutputClosed(ChannelClient.Channel channel, int reason, int error) {
    Report.line(line, "output closed " + channel.getPath() + " reason=" + reason + " error=" + error);
  }
}
