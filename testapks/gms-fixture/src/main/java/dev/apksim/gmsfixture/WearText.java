package dev.apksim.gmsfixture;

import com.google.android.gms.wearable.Asset;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.DataEvent;
import com.google.android.gms.wearable.DataMap;
import com.google.android.gms.wearable.DataMapItem;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** What the Wearable screen and services report, the same from every run. */
final class WearText {
  private WearText() {}

  static String text(byte[] bytes) {
    return bytes == null ? "null" : new String(bytes, StandardCharsets.UTF_8);
  }

  static String nodes(Iterable<Node> nodes) {
    List<String> names = new ArrayList<>();
    for (Node n : nodes) names.add(n.getDisplayName() + " nearby=" + n.isNearby());
    return names.toString();
  }

  static String capability(CapabilityInfo info) {
    return info.getName() + " " + nodes(info.getNodes());
  }

  static String message(MessageEvent message) {
    return message.getPath() + " " + text(message.getData()) + " source=" + !message.getSourceNodeId().isEmpty();
  }

  static String event(DataEvent event) {
    var item = event.getDataItem();
    String type = event.getType() == DataEvent.TYPE_CHANGED ? "changed" : "deleted";
    String value = "";
    String path = item.getUri().getPath();
    // /phone/raw and the big items are the app's own bytes, not a DataMap.
    if (event.getType() == DataEvent.TYPE_CHANGED && !path.equals("/phone/raw") && !path.matches("/big/[0-9]+")) {
      value = " " + map(DataMapItem.fromDataItem(item).getDataMap());
    }
    return type + " " + item.getUri().getPath() + value;
  }

  static String map(DataMap map) {
    StringBuilder s = new StringBuilder("{");
    for (String key : new TreeSet<>(map.keySet())) {
      if (s.length() > 1) s.append(", ");
      s.append(key).append('=').append(value(map.get(key)));
    }
    return s.append('}').toString();
  }

  private static String value(Object v) {
    if (v instanceof DataMap m) return map(m);
    if (v instanceof String s) return s;
    if (v instanceof Integer i) return "int:" + i;
    if (v instanceof Long l) return "long:" + l;
    if (v instanceof Float f) return "float:" + f;
    if (v instanceof Double d) return "double:" + d;
    if (v instanceof Byte b) return "byte:" + b;
    if (v instanceof byte[] b) return "bytes:" + java.util.Arrays.toString(b);
    if (v instanceof String[] a) return "strings:" + java.util.Arrays.toString(a);
    if (v instanceof long[] a) return "longs:" + java.util.Arrays.toString(a);
    if (v instanceof float[] a) return "floats:" + java.util.Arrays.toString(a);
    if (v instanceof Asset) return "asset";
    if (v instanceof List<?> list) {
      List<String> items = new ArrayList<>();
      for (Object e : list) items.add(e == null ? "null" : value(e));
      return "list:" + items;
    }
    return String.valueOf(v);
  }
}
