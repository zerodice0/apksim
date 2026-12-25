package dev.apksim.gmsfixture;

import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.WearableListenerService;
import java.util.List;

/** The old catch-all BIND_LISTENER filter, the only one that brings node events. */
public class WearPeerService extends WearableListenerService {
  @Override
  public void onPeerConnected(Node node) {
    Report.line("wear.peer", "connected " + node.getDisplayName());
  }

  @Override
  public void onPeerDisconnected(Node node) {
    Report.line("wear.peer", "disconnected " + node.getDisplayName());
  }

  @Override
  public void onConnectedNodes(List<Node> nodes) {
    Report.line("wear.peer", "nodes " + WearText.nodes(nodes));
  }
}
