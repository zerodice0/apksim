package dev.apksim.gms.wear;

import android.net.Uri;
import java.util.Arrays;
import java.util.Map;

/** A data item: its node, its path, its bytes and its assets (key to the digest the asset store has it under). */
record DataItem(String host, String path, byte[] data, Map<String, String> assets) {
  Uri uri() {
    return new Uri.Builder().scheme("wear").authority(host).path(path).build();
  }

  /** The Data Layer tells nobody of a put that changes nothing. */
  boolean sameContent(DataItem other) {
    return Arrays.equals(data, other.data) && assets.equals(other.assets);
  }
}
