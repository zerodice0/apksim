package dev.apksim.gmsfixture;

import android.content.Context;
import android.net.Uri;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.Asset;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.ChannelClient;
import com.google.android.gms.wearable.DataClient;
import com.google.android.gms.wearable.DataItem;
import com.google.android.gms.wearable.DataItemBuffer;
import com.google.android.gms.wearable.DataMap;
import com.google.android.gms.wearable.DataMapItem;
import com.google.android.gms.wearable.MessageClient;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.PutDataMapRequest;
import com.google.android.gms.wearable.PutDataRequest;
import com.google.android.gms.wearable.Wearable;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The Wearable Data Layer: the added listeners (the manifest's services report too, WearListenerService and
 * WearPeerService) and a button for each thing a phone app does with its watch. Calls run off the main thread.
 */
final class WearScreen extends Screen {
  private static final String WATCH_CAPABILITY = "fixture_watch";

  private final Context context;
  private final MessageClient.OnMessageReceivedListener messages =
      message -> Report.line("wear.listener.message", WearText.message(message));
  private final DataClient.OnDataChangedListener data = events -> {
    for (var event : events) Report.line("wear.listener.data", WearText.event(event));
  };
  private final CapabilityClient.OnCapabilityChangedListener capability =
      info -> Report.line("wear.listener.capability", WearText.capability(info));
  private final MessageClient.RpcService rpc = (node, path, bytes) -> {
    Report.line("wear.listener.request", path + " " + WearText.text(bytes) + " from=" + node);
    return Tasks.forResult(("listener answers " + WearText.text(bytes)).getBytes(StandardCharsets.UTF_8));
  };
  private final ChannelClient.ChannelCallback channels = new WearChannels("wear.listener.channel");
  /** The channel the watch opened last: what the "Read channel" button reads. */
  private static ChannelClient.Channel fromWatch;

  WearScreen(MainActivity activity) {
    super(activity);
    context = activity.getApplicationContext();
  }

  static void opened(ChannelClient.Channel channel) {
    fromWatch = channel;
  }

  @Override
  void open() {
    activity.columns = 2;
    activity.button("Nodes", () -> run("wear.nodes", this::nodes));
    activity.button("Send message", () -> run("wear.send", this::send));
    activity.button("Send request", () -> run("wear.rpc", this::request));
    activity.button("Put data", () -> run("wear.put", this::put));
    activity.button("Read data", () -> run("wear.get", this::read));
    activity.button("Delete data", () -> run("wear.delete", this::delete));
    activity.button("Capability", () -> run("wear.local", this::localCapability));
    activity.button("Open channel", () -> run("wear.channel", this::channel));
    activity.button("Channel file", () -> run("wear.file", this::file));
    activity.button("Read channel", () -> run("wear.read", this::readChannel));
    activity.button("Write channel", () -> run("wear.write", this::write));
    activity.button("Receive file", () -> run("wear.receive", this::receive));
    activity.button("Close reading", () -> run("wear.selfclose", this::closeReading));
    activity.button("Streams twice", () -> run("wear.twice", this::twice));
    activity.button("Big data", () -> run("wear.big", this::big));
    activity.button("Old asset", () -> run("wear.assets", this::oldAsset));
    activity.button("Remove listeners", () -> run("wear.remove", this::remove));
    run("wear.listen", this::listen);
  }

  private interface Step {
    void run() throws Exception;
  }

  private void run(String item, Step step) {
    new Thread(() -> {
      try {
        step.run();
      } catch (Exception e) {
        Report.failure(item, e);
      }
    }, "fixture-wear").start();
  }

  private static <T> T await(Task<T> task) throws Exception {
    return Tasks.await(task, 20, TimeUnit.SECONDS);
  }

  private void listen() throws Exception {
    await(Wearable.getMessageClient(context).addListener(messages));
    await(Wearable.getDataClient(context).addListener(data));
    await(Wearable.getCapabilityClient(context).addListener(capability, WATCH_CAPABILITY));
    await(Wearable.getMessageClient(context).addRpcService(rpc, "/listener-ask"));
    await(Wearable.getChannelClient(context).registerChannelCallback(channels));
    Report.line("wear.listen", "ok");
  }

  private void remove() throws Exception {
    boolean message = await(Wearable.getMessageClient(context).removeListener(messages));
    boolean items = await(Wearable.getDataClient(context).removeListener(data));
    boolean info = await(Wearable.getCapabilityClient(context).removeListener(capability, WATCH_CAPABILITY));
    boolean request = await(Wearable.getMessageClient(context).removeRpcService(rpc));
    boolean channel = await(Wearable.getChannelClient(context).unregisterChannelCallback(channels));
    Report.line("wear.remove", message + " " + items + " " + info + " " + request + " " + channel);
  }

  private List<Node> connected() throws Exception {
    return await(Wearable.getNodeClient(context).getConnectedNodes());
  }

  private void nodes() throws Exception {
    Node local = await(Wearable.getNodeClient(context).getLocalNode());
    Report.line("wear.local.node", local.getId() + " " + local.getDisplayName() + " nearby=" + local.isNearby());
    Report.line("wear.nodes", WearText.nodes(connected()));
    CapabilityClient client = Wearable.getCapabilityClient(context);
    Report.line("wear.capability",
        WearText.capability(await(client.getCapability(WATCH_CAPABILITY, CapabilityClient.FILTER_REACHABLE))));
    var all = await(client.getAllCapabilities(CapabilityClient.FILTER_ALL));
    StringBuilder s = new StringBuilder();
    for (var name : new java.util.TreeSet<>(all.keySet())) s.append(WearText.capability(all.get(name))).append("; ");
    Report.line("wear.capabilities", all.size() + " " + s);
  }

  private void send() throws Exception {
    List<Node> nodes = connected();
    String node = nodes.isEmpty() ? "nobody" : nodes.get(0).getId();
    int id = await(Wearable.getMessageClient(context).sendMessage(node, "/from-phone", "hello watch".getBytes(StandardCharsets.UTF_8)));
    Report.line("wear.send", "ok id=" + (id > 0));
  }

  private void request() throws Exception {
    List<Node> nodes = connected();
    String node = nodes.isEmpty() ? "nobody" : nodes.get(0).getId();
    byte[] answer = await(Wearable.getMessageClient(context).sendRequest(node, "/ask-watch", new byte[] {1}));
    Report.line("wear.rpc", "ok " + WearText.text(answer));
  }

  private void put() throws Exception {
    PutDataMapRequest request = PutDataMapRequest.create("/phone/state");
    DataMap map = request.getDataMap();
    map.putString("name", "phone");
    map.putInt("count", 3);
    map.putLong("big", 5_000_000_000L);
    map.putFloat("ratio", 1.5f);
    map.putDouble("precise", -2.25);
    map.putBoolean("on", true);
    map.putByte("small", (byte) -7);
    map.putByteArray("raw", new byte[] {1, 2, 3});
    map.putStringArray("strings", new String[] {"a", "b"});
    map.putLongArray("longs", new long[] {1, -1});
    map.putFloatArray("floats", new float[] {0.5f});
    ArrayList<Integer> ints = new ArrayList<>();
    ints.add(4);
    ints.add(-4);
    map.putIntegerArrayList("ints", ints);
    DataMap nested = new DataMap();
    nested.putString("k", "v");
    map.putDataMap("nested", nested);
    ArrayList<DataMap> maps = new ArrayList<>();
    maps.add(nested);
    map.putDataMapArrayList("maps", maps);
    map.putAsset("picture", Asset.createFromBytes("asset bytes of the phone".getBytes(StandardCharsets.UTF_8)));
    DataItem item = await(Wearable.getDataClient(context).putDataItem(request.asPutDataRequest().setUrgent()));
    Report.line("wear.put", "ok " + item.getUri().getPath() + " assets=" + item.getAssets().keySet()
        + " host=" + (item.getUri().getHost().length() > 0));
    // An item of the app's own bytes, without a DataMap.
    PutDataRequest raw = PutDataRequest.create("/phone/raw");
    raw.setData("plain".getBytes(StandardCharsets.UTF_8));
    await(Wearable.getDataClient(context).putDataItem(raw));
    Report.line("wear.put.raw", "ok");
    PutDataRequest large = PutDataRequest.create("/phone/large");
    large.setData(new byte[101 * 1024]);
    try {
      await(Wearable.getDataClient(context).putDataItem(large));
      Report.line("wear.put.large", "ok");
    } catch (Exception e) {
      Report.failure("wear.put.large", e);
    }
  }

  private void read() throws Exception {
    DataClient client = Wearable.getDataClient(context);
    DataItemBuffer items = await(client.getDataItems());
    try {
      Report.line("wear.get", items.getCount() + " items");
      for (DataItem item : items) report(client, "wear.item", item);
    } finally {
      items.release();
    }
    Uri prefix = new Uri.Builder().scheme("wear").path("/watch").build();
    DataItemBuffer some = await(client.getDataItems(prefix, DataClient.FILTER_PREFIX));
    try {
      Report.line("wear.get.watch", some.getCount() + " items");
      if (some.getCount() > 0) {
        DataItem one = await(client.getDataItem(some.get(0).getUri()));
        report(client, "wear.one", one);
      }
    } finally {
      some.release();
    }
  }

  private void report(DataClient client, String line, DataItem item) throws Exception {
    Uri uri = item.getUri();
    String value;
    if (uri.getPath().equals("/phone/raw")) {
      value = WearText.text(item.getData());
    } else {
      DataMap map = DataMapItem.fromDataItem(item).getDataMap();
      value = WearText.map(map);
      for (String key : map.keySet()) {
        if (map.get(key) instanceof Asset asset) value += " " + key + "=" + assetText(client, asset);
      }
    }
    Report.line(line, uri.getPath() + " " + value);
  }

  private static String assetText(DataClient client, Asset asset) throws Exception {
    try (InputStream in = await(client.getFdForAsset(asset)).getInputStream()) {
      return "'" + WearText.text(in.readAllBytes()) + "'";
    }
  }

  private void delete() throws Exception {
    Uri uri = new Uri.Builder().scheme("wear").path("/phone").build();
    int deleted = await(Wearable.getDataClient(context).deleteDataItems(uri, DataClient.FILTER_PREFIX));
    Report.line("wear.delete", deleted + " deleted");
  }

  private void localCapability() throws Exception {
    CapabilityClient client = Wearable.getCapabilityClient(context);
    await(client.addLocalCapability("fixture_added"));
    Report.line("wear.local.add", "ok");
    attempt("wear.local.again", client.addLocalCapability("fixture_added"));
    await(client.removeLocalCapability("fixture_added"));
    Report.line("wear.local.removed", "ok");
    attempt("wear.local.missing", client.removeLocalCapability("fixture_added"));
  }

  private static void attempt(String item, Task<?> task) {
    try {
      await(task);
      Report.line(item, "ok");
    } catch (Exception e) {
      Report.failure(item, e);
    }
  }

  private ChannelClient.Channel toWatch() throws Exception {
    List<Node> nodes = connected();
    String node = nodes.isEmpty() ? "nobody" : nodes.get(0).getId();
    return await(Wearable.getChannelClient(context).openChannel(node, "/to-watch"));
  }

  private void channel() throws Exception {
    ChannelClient client = Wearable.getChannelClient(context);
    ChannelClient.Channel channel = toWatch();
    Report.line("wear.channel", "opened " + channel.getPath() + " node=" + !channel.getNodeId().isEmpty());
    try (OutputStream out = await(client.getOutputStream(channel))) {
      out.write("bytes to the watch".getBytes(StandardCharsets.UTF_8));
    }
    await(client.close(channel, 7));
    Report.line("wear.channel", "closed");
  }

  private void file() throws Exception {
    ChannelClient client = Wearable.getChannelClient(context);
    java.io.File file = new java.io.File(context.getFilesDir(), "to-watch.txt");
    java.nio.file.Files.write(file.toPath(), "a file for the watch".getBytes(StandardCharsets.UTF_8));
    ChannelClient.Channel channel = toWatch();
    await(client.sendFile(channel, Uri.fromFile(file)));
    Report.line("wear.file", "sent");
    ChannelClient.Channel back = fromWatch;
    if (back == null) return;
    java.io.File received = new java.io.File(context.getFilesDir(), "from-watch.txt");
    await(client.receiveFile(back, Uri.fromFile(received), false));
    for (int i = 0; i < 200 && received.length() < "kept in a file".length(); i++) Thread.sleep(50);
    Report.line("wear.file.received", WearText.text(java.nio.file.Files.readAllBytes(received.toPath())));
  }

  /** Writes to the watch until a write fails: the watch closes the channel meanwhile. */
  private void write() throws Exception {
    OutputStream out = await(Wearable.getChannelClient(context).getOutputStream(toWatch()));
    out.write("first".getBytes(StandardCharsets.UTF_8));
    Report.line("wear.write", "open");
    for (int i = 0; i < 400; i++) {
      Thread.sleep(50);
      out.write('.');
    }
    Report.line("wear.write", "never failed");
  }

  /** receiveFile, before or after the watch ends: the file is whole once the input is reported closed. */
  private void receive() throws Exception {
    ChannelClient client = Wearable.getChannelClient(context);
    ChannelClient.Channel channel = fromWatch;
    java.io.File file = new java.io.File(context.getCacheDir(), "wear-received-" + channel.getPath().substring(1));
    file.delete();
    await(client.registerChannelCallback(channel, new ChannelClient.ChannelCallback() {
      @Override
      public void onInputClosed(ChannelClient.Channel closed, int reason, int error) {
        String text;
        try {
          text = WearText.text(java.nio.file.Files.readAllBytes(file.toPath()));
        } catch (java.io.IOException e) {
          text = e.getClass().getSimpleName();
        }
        Report.line("wear.receive", "closed " + channel.getPath() + " reason=" + reason + " '" + text + "'");
        client.unregisterChannelCallback(channel, this);
      }
    }));
    await(client.receiveFile(channel, Uri.fromFile(file), false));
    Report.line("wear.receive", "asked " + channel.getPath());
  }

  /** The app closes a channel whose input it has not read to the end: the next read says so. */
  private void closeReading() throws Exception {
    ChannelClient client = Wearable.getChannelClient(context);
    ChannelClient.Channel channel = fromWatch;
    try (InputStream in = await(client.getInputStream(channel))) {
      await(client.close(channel));
      byte[] buffer = new byte[256];
      for (int n; (n = in.read(buffer)) >= 0; ) Report.line("wear.selfclose", "read " + n);
    }
    Report.line("wear.selfclose", "end");
  }

  /** A channel gives its input once and its output once, as a stream or as a file. */
  private void twice() throws Exception {
    ChannelClient client = Wearable.getChannelClient(context);
    ChannelClient.Channel channel = fromWatch;
    java.io.File file = new java.io.File(context.getCacheDir(), "wear-twice");
    java.nio.file.Files.write(file.toPath(), new byte[] {'x'});
    InputStream in = await(client.getInputStream(channel));
    OutputStream out = await(client.getOutputStream(channel));
    Report.line("wear.twice", "input=" + asked(client.getInputStream(channel))
        + " receive=" + asked(client.receiveFile(channel, Uri.fromFile(file), false))
        + " output=" + asked(client.getOutputStream(channel))
        + " send=" + asked(client.sendFile(channel, Uri.fromFile(file))));
    out.close();
    in.close();
  }

  private static String asked(Task<?> task) {
    try {
      await(task);
      return "given";
    } catch (Exception e) {
      return "refused";
    }
  }

  /** More items than one CursorWindow holds, and an item with many assets. */
  private void big() throws Exception {
    DataClient client = Wearable.getDataClient(context);
    byte[] bytes = new byte[90 * 1024];
    for (int i = 0; i < 25; i++) {
      PutDataRequest request = PutDataRequest.create("/big/" + i);
      request.setData(bytes);
      await(client.putDataItem(request));
    }
    PutDataMapRequest many = PutDataMapRequest.create("/big/assets");
    many.getDataMap().putByteArray("raw", bytes);
    for (int i = 0; i < 25; i++) {
      many.getDataMap().putAsset("a" + i, Asset.createFromBytes(("asset " + i).getBytes(StandardCharsets.UTF_8)));
    }
    await(client.putDataItem(many.asPutDataRequest()));
    Uri prefix = new Uri.Builder().scheme("wear").path("/big").build();
    DataItemBuffer items = await(client.getDataItems(prefix, DataClient.FILTER_PREFIX));
    int whole = 0;
    int assets = 0;
    try {
      for (DataItem item : items) {
        if (item.getData().length >= bytes.length) whole++;
        assets += item.getAssets().size();
      }
      Report.line("wear.big", items.getCount() + " items " + whole + " whole " + assets + " assets");
    } finally {
      items.release();
    }
    Report.line("wear.big", "deleted " + await(client.deleteDataItems(prefix, DataClient.FILTER_PREFIX)));
  }

  /** An asset no item refers to any more is gone. */
  private void oldAsset() throws Exception {
    DataClient client = Wearable.getDataClient(context);
    Asset first = putAsset(client, "one");
    Asset second = putAsset(client, "two");
    String old = asked(client.getFdForAsset(first));
    String now = assetText(client, second);
    await(client.deleteDataItems(new Uri.Builder().scheme("wear").path("/gc").build()));
    Report.line("wear.assets", "replaced=" + old + " current=" + now + " deleted=" + asked(client.getFdForAsset(second)));
  }

  /** Puts /gc with an asset of {@code text}; returns the stored item's reference to it. */
  private static Asset putAsset(DataClient client, String text) throws Exception {
    PutDataMapRequest request = PutDataMapRequest.create("/gc");
    request.getDataMap().putAsset("a", Asset.createFromBytes(text.getBytes(StandardCharsets.UTF_8)));
    DataItem item = await(client.putDataItem(request.asPutDataRequest()));
    return DataMapItem.fromDataItem(item).getDataMap().getAsset("a");
  }

  private void readChannel() throws Exception {
    ChannelClient.Channel channel = fromWatch;
    if (channel == null) {
      Report.line("wear.read", "no channel");
      return;
    }
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    try (InputStream in = await(Wearable.getChannelClient(context).getInputStream(channel))) {
      Report.line("wear.read", "stream open");
      byte[] buffer = new byte[256];
      for (int n; (n = in.read(buffer)) >= 0; ) all.write(buffer, 0, n);
    }
    Report.line("wear.read", "end " + WearText.text(all.toByteArray()));
  }
}
