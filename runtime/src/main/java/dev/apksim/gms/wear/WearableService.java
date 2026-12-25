package dev.apksim.gms.wear;

import android.net.Uri;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * IWearableService as play-services-wearable 20.0.1's proxy calls it (serviceId 14), for DataClient, MessageClient,
 * NodeClient, CapabilityClient and ChannelClient and the old DataApi family over it. Each call answers on its
 * IWearableCallbacks. Sources: docs/internals/play-services.md "Wearable Data Layer".
 */
public final class WearableService implements GmsService {
  private static final String SERVICE = "com.google.android.gms.wearable.internal.IWearableService";
  private static final String CALLBACKS = "com.google.android.gms.wearable.internal.IWearableCallbacks";
  // WearableStatusCodes.
  private static final int ERROR = 8;
  private static final int TARGET_NODE_NOT_CONNECTED = 4000;
  private static final int DUPLICATE_LISTENER = 4001;
  private static final int UNKNOWN_LISTENER = 4002;
  private static final int DATA_ITEM_TOO_LARGE = 4003;
  private static final int INVALID_TARGET_NODE = 4004;
  private static final int ASSET_UNAVAILABLE = 4005;
  private static final int DUPLICATE_CAPABILITY = 4006;
  private static final int UNKNOWN_CAPABILITY = 4007;
  private static final int UNSUPPORTED_BY_TARGET_NODE = 4009;

  /** Each client's binder, to drop its listeners when it disconnects. */
  private final Map<GmsCall, IBinder> binders = new IdentityHashMap<>();

  @Override
  public Feature[] features() {
    return new Feature[] {new Feature("wearable_services", 1), new Feature("wear3_oem_companion", 1),
        new Feature("wear_get_node_id", 1), new Feature("wear_notify_channel_flushed", 1)};
  }

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    GmsBinder binder = new GmsBinder(SERVICE) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        IBinder callbacks = data.readStrongBinder();
        if (!serve(gms, this, code, callbacks, data)) return false;
        if (!oneway) reply.writeNoException();
        return true;
      }
    };
    synchronized (binders) {
      binders.put(call, binder);
    }
    return binder;
  }

  @Override
  public void disconnected(GmsCall call) {
    IBinder binder;
    synchronized (binders) {
      binder = binders.remove(call);
    }
    if (binder != null) WearState.of(call.gms()).delivery.removeOwner(binder);
  }

  private boolean serve(Gms gms, IBinder service, int code, IBinder callbacks, Parcel data) {
    WearState state = WearState.of(gms);
    ClassLoader loader = gms.app().getClassLoader();
    switch (code) {
      case 6 -> putDataItem(gms, state, callbacks, data);
      case 7 -> {  // getDataItem(uri)
        DataItem item = Parcels.present(data) ? state.get(Uri.CREATOR.createFromParcel(data)) : null;
        answer(gms, callbacks, 4, out -> dataItemResponse(out, item, loader));
      }
      case 8 -> dataItems(gms, callbacks, state.items(null, false));
      case 40 -> {  // getDataItems(uri, filterType)
        Uri uri = uri(data);
        dataItems(gms, callbacks, state.items(uri, data.readInt() == 1));
      }
      case 41 -> {  // deleteDataItems(uri, filterType)
        Uri uri = uri(data);
        boolean prefix = data.readInt() == 1;
        int deleted = state.delete(uri, prefix);
        response(gms, callbacks, 6, 0, out -> SafeParcel.writeInt(out, 3, deleted));
      }
      case 12 -> {  // sendMessage(node, path, data)
        String node = data.readString();
        String path = data.readString();
        int id = state.messageFromApp(node, path, data.createByteArray());
        response(gms, callbacks, 7, id < 0 ? TARGET_NODE_NOT_CONNECTED : 0, out -> SafeParcel.writeInt(out, 3, id));
      }
      case 58 -> {  // sendRequest: nothing on the watch answers one
        String node = data.readString();
        String path = data.readString();
        int status = state.requestFromApp(node, path, data.createByteArray()) ? UNSUPPORTED_BY_TARGET_NODE
            : TARGET_NODE_NOT_CONNECTED;
        answer(gms, callbacks, 34, out -> {
          out.writeInt(1);
          int start = SafeParcel.beginWrite(out);
          SafeParcel.writeInt(out, 1, status);
          SafeParcel.writeInt(out, 2, -1);
          SafeParcel.endWrite(out, start);
        });
      }
      case 13 -> {  // getFdForAsset
        Parcels.AssetRef asset = Parcels.present(data) ? Parcels.AssetRef.read(data) : null;
        assetFd(gms, state, callbacks, asset);
      }
      case 14 -> {  // getLocalNode
        Node node = state.phone();
        response(gms, callbacks, 9, 0, out -> SafeParcel.writeObject(out, 3, node, Parcels::node));
      }
      case 15 -> {  // getConnectedNodes
        List<Node> nodes = state.connected();
        response(gms, callbacks, 10, 0, out -> SafeParcel.writeList(out, 3, nodes, Parcels::node));
      }
      case 63, 67 -> {  // getCompanionPackageForNode, getNodeId(Bluetooth address): no companion app, no address
        data.readString();
        response(gms, callbacks, code == 63 ? 37 : 39, 0, out -> {});
      }
      case 42 -> {  // getCapability(name, nodeFilter): a connected watch is reachable, so both filters give the same
        String name = data.readString();
        List<Node> nodes = state.withCapability(name);
        response(gms, callbacks, 22, 0, out -> SafeParcel.writeObject(out, 3, nodes, (p, n) -> Parcels.capability(p, name, n)));
      }
      case 43 -> {  // getAllCapabilities(nodeFilter)
        List<Map.Entry<String, List<Node>>> all = new ArrayList<>();
        for (String name : state.watchCapabilities()) all.add(Map.entry(name, state.withCapability(name)));
        response(gms, callbacks, 23, 0,
            out -> SafeParcel.writeList(out, 3, all, (p, e) -> Parcels.capability(p, e.getKey(), e.getValue())));
      }
      case 46, 47 -> {  // addLocalCapability, removeLocalCapability
        String name = data.readString();
        boolean done = code == 46 ? state.addCapability(name) : state.removeCapability(name);
        int status = done ? 0 : code == 46 ? DUPLICATE_CAPABILITY : UNKNOWN_CAPABILITY;
        response(gms, callbacks, code == 46 ? 26 : 27, status, out -> {});
      }
      case 16 -> {  // addListener
        if (!Parcels.present(data)) throw new IllegalArgumentException("addListener without a request");
        Parcels.AddListener add = Parcels.AddListener.read(data);
        boolean added = state.delivery.add(
            new Delivery.Listener(add.listener(), add.filters(), add.channelToken(), service));
        answer(gms, callbacks, 11, out -> Parcels.status(out, added ? 0 : DUPLICATE_LISTENER));
      }
      case 17 -> {  // removeListener
        if (!Parcels.present(data)) throw new IllegalArgumentException("removeListener without a request");
        boolean removed = state.delivery.remove(Parcels.removeListener(data));
        answer(gms, callbacks, 11, out -> Parcels.status(out, removed ? 0 : UNKNOWN_LISTENER));
      }
      case 31 -> {  // openChannel(node, path)
        String node = data.readString();
        Channel channel = state.openChannel(node, data.readString(), "app");
        response(gms, callbacks, 14, channel == null ? TARGET_NODE_NOT_CONNECTED : 0,
            out -> SafeParcel.writeObject(out, 3, channel, Parcels::channel));
      }
      case 32, 33 -> {  // close(channel), close(channel, errorCode)
        Channel channel = state.channel(data.readString());
        int error = code == 33 ? data.readInt() : 0;
        if (channel != null) state.closeChannel(channel, "app", 3, error);  // CLOSE_REASON_LOCAL_CLOSE
        response(gms, callbacks, code == 32 ? 15 : 16, 0, out -> {});
      }
      case 34, 35 -> stream(gms, state, callbacks, data, code == 34);
      case 117 -> {  // a channel's flush notice: everything sent is delivered in order as it is
        data.readString();
        answer(gms, callbacks, 11, out -> Parcels.status(out, 0));
      }
      case 38 -> {  // receiveFile(channel, descriptor)
        Channel channel = state.channel(data.readString());
        ParcelFileDescriptor file = Parcels.present(data) ? ParcelFileDescriptor.CREATOR.createFromParcel(data) : null;
        int status = channel == null || !channel.open() || file == null ? TARGET_NODE_NOT_CONNECTED
            : channel.takeInput() ? 0 : ERROR;
        if (status == 0) receive(gms, channel, file);
        response(gms, callbacks, 19, status, out -> {});
      }
      case 39 -> {  // sendFile(channel, descriptor, offset, length)
        Channel channel = state.channel(data.readString());
        ParcelFileDescriptor file = Parcels.present(data) ? ParcelFileDescriptor.CREATOR.createFromParcel(data) : null;
        long offset = data.readLong();
        long length = data.readLong();
        int status = channel == null || !channel.open() || file == null ? TARGET_NODE_NOT_CONNECTED
            : channel.takeOutput() ? 0 : ERROR;
        if (status == 0) send(gms, channel, file, offset, length);
        response(gms, callbacks, 20, status, out -> {});
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private static Uri uri(Parcel data) {
    return Parcels.present(data) ? Uri.CREATOR.createFromParcel(data) : null;
  }

  private void putDataItem(Gms gms, WearState state, IBinder callbacks, Parcel data) {
    ClassLoader loader = gms.app().getClassLoader();
    if (!Parcels.present(data)) throw new IllegalArgumentException("putDataItem without a request");
    Parcels.Put put = Parcels.Put.read(data, loader);
    String host = put.uri().getAuthority();
    if (host == null || host.isEmpty()) host = state.phone().id();
    int status = !state.node(host) ? INVALID_TARGET_NODE
        : put.data() != null && put.data().length > WearState.MAX_DATA ? DATA_ITEM_TOO_LARGE : 0;
    Map<String, String> assets = new LinkedHashMap<>();
    Map<String, byte[]> brought = new LinkedHashMap<>();
    if (status == 0 && put.assets() != null) {
      Set<String> keys = put.assets().keySet();
      for (String key : keys) {
        Parcelable asset = put.assets().getParcelable(key);
        if (asset == null) continue;
        Parcels.AssetRef ref = Parcels.AssetRef.of(asset);
        try {
          byte[] bytes = ref.data() != null ? ref.data() : ref.fd() != null ? Pipes.readAll(ref.fd(), 10_000) : null;
          if (bytes != null) {
            String digest = WearState.digest(bytes);
            assets.put(key, digest);
            brought.put(digest, bytes);
          } else if (ref.digest() != null && state.assetBytes(ref.digest()) != null) {
            assets.put(key, ref.digest());
          } else {
            status = ASSET_UNAVAILABLE;
          }
        } catch (IOException e) {
          gms.log("wear", "asset " + key + " of " + put.uri().getPath() + " cannot be read: " + e);
          status = ASSET_UNAVAILABLE;
        }
      }
    }
    DataItem item = status == 0
        ? state.put(new DataItem(host, put.uri().getPath(), put.data(), assets), brought) : null;
    int code = status;
    answer(gms, callbacks, 3, out -> {
      out.writeInt(1);
      int start = SafeParcel.beginWrite(out);
      SafeParcel.writeInt(out, 2, code);
      SafeParcel.writeObject(out, 3, item, (p, i) -> Parcels.dataItem(p, i, loader));
      SafeParcel.endWrite(out, start);
    });
  }

  private static void dataItemResponse(Parcel out, DataItem item, ClassLoader loader) {
    out.writeInt(1);
    int start = SafeParcel.beginWrite(out);
    SafeParcel.writeInt(out, 2, 0);
    SafeParcel.writeObject(out, 3, item, (p, i) -> Parcels.dataItem(p, i, loader));
    SafeParcel.endWrite(out, start);
  }

  private void dataItems(Gms gms, IBinder callbacks, List<DataItem> items) {
    answer(gms, callbacks, 5, out -> {
      out.writeInt(1);
      try {
        Parcels.dataHolder(out, items, 0);
      } catch (RuntimeException e) {
        gms.log("wear", "getDataItems fails: " + e);
        Parcels.failedDataHolder(out, ERROR);  // an answer: the app's Task must not wait for good
      }
    });
  }

  private void assetFd(Gms gms, WearState state, IBinder callbacks, Parcels.AssetRef asset) {
    byte[] bytes = asset == null || asset.digest() == null ? null : state.assetBytes(asset.digest());
    ParcelFileDescriptor fd = null;
    if (bytes != null) {
      try {
        File file = File.createTempFile("wear-asset", null, gms.app().getCacheDir());
        Files.write(file.toPath(), bytes);
        fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        file.delete();
      } catch (IOException e) {
        gms.log("wear", "cannot open an asset: " + e);
      }
    }
    ParcelFileDescriptor opened = fd;
    response(gms, callbacks, 8, fd == null ? ASSET_UNAVAILABLE : 0, out -> {
      if (opened == null) return;
      SafeParcel.writeParcelable(out, 3, opened);
      close(opened);  // the reader's: into the Parcel, as PARCELABLE_WRITE_RETURN_VALUE
    });
  }

  private void stream(Gms gms, WearState state, IBinder callbacks, Parcel data, boolean input) {
    IBinder streams = data.readStrongBinder();
    Channel channel = state.channel(data.readString());
    ParcelFileDescriptor fd = null;
    if (channel != null && channel.open()) {
      try {
        fd = input ? channel.inputStream(streams) : channel.outputStream(gms, streams);
      } catch (IOException e) {
        gms.log("wear", "channel stream: " + e);
      }
    }
    ParcelFileDescriptor pipe = fd;
    int status = fd != null ? 0 : channel == null || !channel.open() ? TARGET_NODE_NOT_CONNECTED : ERROR;
    response(gms, callbacks, input ? 17 : 18, status, out -> {
      if (pipe == null) return;
      SafeParcel.writeParcelable(out, 3, pipe);
      close(pipe);
    });
  }

  /** The watch's bytes go on into the app's file. */
  private static void receive(Gms gms, Channel channel, ParcelFileDescriptor file) {
    background(gms, () -> channel.sink(new FileOutputStream(Pipes.passed(file)), true));
  }

  private static void send(Gms gms, Channel channel, ParcelFileDescriptor file, long offset, long length) {
    background(gms, () -> {
      try (InputStream in = new FileInputStream(Pipes.passed(file))) {
        in.skipNBytes(offset);
        byte[] bytes = length < 0 ? in.readAllBytes() : in.readNBytes((int) Math.min(length, Integer.MAX_VALUE - 8));
        channel.received(bytes, bytes.length);
        channel.outputClosed(channel.open());
      }
    });
  }

  private interface IoTask {
    void run() throws IOException;
  }

  private static void background(Gms gms, IoTask task) {
    Thread thread = new Thread(() -> {
      try {
        task.run();
      } catch (IOException e) {
        gms.log("wear", "a channel's file failed: " + e);
      }
    }, "apksim-gms-wear-file");
    thread.setDaemon(true);
    thread.start();
  }

  private static void close(ParcelFileDescriptor fd) {
    try {
      fd.close();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  /** A response with its status at field 2, to the callback's transaction {@code code}. */
  private static void response(Gms gms, IBinder callbacks, int code, int status, Consumer<Parcel> rest) {
    answer(gms, callbacks, code, out -> Parcels.response(out, status, rest));
  }

  private static void answer(Gms gms, IBinder callbacks, int code, Consumer<Parcel> args) {
    gms.reply(() -> {
      Parcel data = Wire.call(CALLBACKS);
      args.accept(data);
      Wire.send(callbacks, code, data);
    });
  }
}
