package dev.apksim.gms.wear;

import android.content.IntentFilter;
import android.database.CursorWindow;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * play-services-wearable's SafeParcelables by their field numbers, read from 20.0.1's writeToParcel methods. Everything
 * here is written and read as the client's own Creators do; the classes themselves are never named, but for
 * DataItemAssetParcelable, which the library keeps from R8 (@KeepName) and reads out of a Bundle.
 */
final class Parcels {
  private Parcels() {}

  private static final String ASSET_PARCELABLE = "com.google.android.gms.wearable.internal.DataItemAssetParcelable";

  /** A Parcelable argument the client's proxy wrote: a presence int, then the object. */
  static boolean present(Parcel p) {
    return p.readInt() != 0;
  }

  static void node(Parcel p, Node n) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeString(p, 2, n.id());
    SafeParcel.writeString(p, 3, n.name());
    SafeParcel.writeInt(p, 4, 1);  // hops
    SafeParcel.writeBoolean(p, 5, n.nearby());
    SafeParcel.endWrite(p, start);
  }

  static void capability(Parcel p, String name, List<Node> nodes) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeString(p, 2, name);
    SafeParcel.writeList(p, 3, nodes, Parcels::node);
    SafeParcel.endWrite(p, start);
  }

  static void channel(Parcel p, Channel c) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeString(p, 2, c.token);
    SafeParcel.writeString(p, 3, c.nodeId);
    SafeParcel.writeString(p, 4, c.path);
    SafeParcel.endWrite(p, start);
  }

  static void message(Parcel p, int requestId, String path, byte[] data, String source) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeInt(p, 2, requestId);
    SafeParcel.writeString(p, 3, path);
    SafeParcel.writeBytes(p, 4, data);
    SafeParcel.writeString(p, 5, source);
    SafeParcel.endWrite(p, start);
  }

  static void channelEvent(Parcel p, Channel c, int type, int closeReason, int errorCode) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeObject(p, 2, c, Parcels::channel);
    SafeParcel.writeInt(p, 3, type);
    SafeParcel.writeInt(p, 4, closeReason);
    SafeParcel.writeInt(p, 5, errorCode);
    SafeParcel.endWrite(p, start);
  }

  /** DataItemParcelable, its assets as the app's own DataItemAssetParcelable made by its Creator. */
  static void dataItem(Parcel p, DataItem item, ClassLoader loader) {
    Bundle assets = new Bundle(loader);
    for (String key : item.assets().keySet()) assets.putParcelable(key, asset(loader, item.assets().get(key), key));
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeParcelable(p, 2, item.uri());
    SafeParcel.writeBundle(p, 4, assets);
    SafeParcel.writeBytes(p, 5, item.data());
    SafeParcel.endWrite(p, start);
  }

  private static Parcelable asset(ClassLoader loader, String digest, String key) {
    Parcel p = Parcel.obtain();
    try {
      int start = SafeParcel.beginWrite(p);
      SafeParcel.writeString(p, 2, digest);
      SafeParcel.writeString(p, 3, key);
      SafeParcel.endWrite(p, start);
      p.setDataPosition(0);
      Parcelable.Creator<?> creator =
          (Parcelable.Creator<?>) Class.forName(ASSET_PARCELABLE, true, loader).getField("CREATOR").get(null);
      return (Parcelable) creator.createFromParcel(p);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot make " + ASSET_PARCELABLE, e);
    } finally {
      p.recycle();
    }
  }

  /** PutDataRequest: 2 uri, 4 assets (the app's Asset by key), 5 data. */
  record Put(Uri uri, Bundle assets, byte[] data) {
    static Put read(Parcel p, ClassLoader loader) {
      Uri uri = null;
      Bundle assets = null;
      byte[] data = null;
      int end = SafeParcel.beginRead(p);
      while (p.dataPosition() < end) {
        int h = SafeParcel.header(p);
        switch (SafeParcel.id(h)) {
          case 2 -> uri = SafeParcel.readParcelable(p, h, Uri.CREATOR);
          case 4 -> {
            assets = SafeParcel.readBundle(p, h);
            if (assets != null) assets.setClassLoader(loader);
          }
          case 5 -> data = SafeParcel.readBytes(p, h);
          default -> SafeParcel.skip(p, h);
        }
      }
      return new Put(uri, assets, data);
    }
  }

  /** Asset: 2 data, 3 digest, 4 ParcelFileDescriptor, 5 uri (which the client opens before it sends). */
  record AssetRef(byte[] data, String digest, android.os.ParcelFileDescriptor fd) {
    /** From the app's Asset object: written by its own writeToParcel (field numbers survive R8) and read back. */
    static AssetRef of(Parcelable asset) {
      Parcel p = Parcel.obtain();
      try {
        asset.writeToParcel(p, 0);  // moves the descriptor into the Parcel (PARCELABLE_WRITE_RETURN_VALUE)
        p.setDataPosition(0);
        return read(p);
      } finally {
        p.recycle();
      }
    }

    static AssetRef read(Parcel p) {
      byte[] data = null;
      String digest = null;
      android.os.ParcelFileDescriptor fd = null;
      int end = SafeParcel.beginRead(p);
      while (p.dataPosition() < end) {
        int h = SafeParcel.header(p);
        switch (SafeParcel.id(h)) {
          case 2 -> data = SafeParcel.readBytes(p, h);
          case 3 -> digest = SafeParcel.readString(p, h);
          case 4 -> fd = SafeParcel.readParcelable(p, h, android.os.ParcelFileDescriptor.CREATOR);
          default -> SafeParcel.skip(p, h);
        }
      }
      return new AssetRef(data, digest, fd);
    }
  }

  /** AddListenerRequest: 2 listener, 3 IntentFilter[], 4 channel token (a channel's own callbacks). */
  record AddListener(android.os.IBinder listener, List<IntentFilter> filters, String channelToken) {
    static AddListener read(Parcel p) {
      android.os.IBinder listener = null;
      List<IntentFilter> filters = null;
      String token = null;
      int end = SafeParcel.beginRead(p);
      while (p.dataPosition() < end) {
        int h = SafeParcel.header(p);
        switch (SafeParcel.id(h)) {
          case 2 -> listener = SafeParcel.readBinder(p, h);
          case 3 -> filters = SafeParcel.readList(p, h, IntentFilter.CREATOR::createFromParcel);
          case 4 -> token = SafeParcel.readString(p, h);
          default -> SafeParcel.skip(p, h);
        }
      }
      return new AddListener(listener, filters == null ? new ArrayList<>() : filters, token);
    }
  }

  /** RemoveListenerRequest: 2 listener. */
  static android.os.IBinder removeListener(Parcel p) {
    android.os.IBinder listener = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 2) listener = SafeParcel.readBinder(p, h);
      else SafeParcel.skip(p, h);
    }
    return listener;
  }

  /**
   * DataHolder (play-services-basement): 1 columns, 2 CursorWindows, 3 status, 1000 version. A DataItem takes one row per
   * asset (at least one), grouped by the client by consecutive equal {@code path}, its {@code data} read from the first;
   * {@code eventType} 0 leaves the event column out (a DataItemBuffer). Rows go on into another window once one is full,
   * each starting at the row it is read at.
   */
  static void dataHolder(Parcel p, List<DataItem> items, int eventType) {
    String[] columns = eventType == 0 ? new String[] {"path", "data", "asset_key", "asset_id"}
        : new String[] {"event_type", "path", "data", "asset_key", "asset_id"};
    List<CursorWindow> windows = new ArrayList<>();
    try {
      CursorWindow window = window(windows, columns.length, 0);
      int row = 0;
      for (DataItem item : items) {
        List<Map.Entry<String, String>> assets = new ArrayList<>(item.assets().entrySet());
        for (int i = 0; i < Math.max(1, assets.size()); i++, row++) {
          Map.Entry<String, String> asset = i < assets.size() ? assets.get(i) : null;
          byte[] data = i == 0 ? item.data() : null;
          if (fill(window, row, eventType, item, data, asset)) continue;
          window = window(windows, columns.length, row);
          if (!fill(window, row, eventType, item, data, asset)) {
            throw new IllegalStateException("a data item does not fit a CursorWindow: " + item.path());
          }
        }
      }
      dataHolder(p, columns, windows, 0);
    } finally {
      windows.forEach(CursorWindow::close);  // their rows are in the Parcel
    }
  }

  /** A DataHolder of no rows that says why. */
  static void failedDataHolder(Parcel p, int status) {
    dataHolder(p, new String[] {"path"}, List.of(), status);
  }

  private static void dataHolder(Parcel p, String[] columns, List<CursorWindow> windows, int status) {
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeStringArray(p, 1, columns);
    SafeParcel.writeTypedArray(p, 2, windows.toArray(new CursorWindow[0]));
    SafeParcel.writeInt(p, 3, status);
    SafeParcel.writeInt(p, 1000, 1);
    SafeParcel.endWrite(p, start);
  }

  private static CursorWindow window(List<CursorWindow> windows, int columns, int start) {
    CursorWindow window = new CursorWindow("apksim-wear");
    windows.add(window);
    window.setNumColumns(columns);
    window.setStartPosition(start);
    return window;
  }

  /** One row into {@code window}; false, with nothing added, if it is full. */
  private static boolean fill(CursorWindow window, int row, int eventType, DataItem item, byte[] data,
      Map.Entry<String, String> asset) {
    if (!window.allocRow()) return false;
    int path = eventType == 0 ? 0 : 1;
    boolean stored = (eventType == 0 || window.putLong(eventType, row, 0))
        && window.putString(item.uri().toString(), row, path)
        && (data == null ? window.putNull(row, path + 1) : window.putBlob(data, row, path + 1))
        && (asset == null ? window.putNull(row, path + 2) && window.putNull(row, path + 3)
            : window.putString(asset.getKey(), row, path + 2) && window.putString(asset.getValue(), row, path + 3));
    if (!stored) window.freeLastRow();
    return stored;
  }

  /** A response callback's argument: present, its status at field 2, then what {@code rest} writes. */
  static void response(Parcel data, int status, Consumer<Parcel> rest) {
    data.writeInt(1);
    int start = SafeParcel.beginWrite(data);
    SafeParcel.writeInt(data, 2, status);
    rest.accept(data);
    SafeParcel.endWrite(data, start);
  }

  static void status(Parcel data, int status) {
    data.writeInt(1);
    Wire.writeStatus(data, new Wire.Status(status, null, null));
  }
}
