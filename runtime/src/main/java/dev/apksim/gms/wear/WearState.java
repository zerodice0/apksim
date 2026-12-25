package dev.apksim.gms.wear;

import android.net.Uri;
import android.os.Build;
import android.os.Parcel;
import android.provider.Settings;
import dev.apksim.gms.Gms;
import dev.apksim.gms.RestartState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Data Layer of this phone: its node, the virtual watch `gms wear` connects, data items, assets, capabilities and
 * channels, and the listeners the app added. The data items, assets, both nodes' ids and the phone's added
 * capabilities are in the slot (gms/wear.json, gms/wear-assets), as Play services keeps them; the watch's connection
 * and what it received are memory only and cross an app's restart in {@link RestartState}. Channels end with the
 * process. Guarded by itself; no lock is held while the app is told.
 */
final class WearState implements RestartState.Holder {
  private static final int MAX_LOG = 100;
  private static final int MAX_CHANNELS = 32;

  final Gms gms;
  final Delivery delivery;
  private final String phoneId;
  private final String watchId;
  private final Set<String> addedCapabilities = new LinkedHashSet<>();
  /** By URI, in the order first put. */
  private final Map<String, DataItem> items = new LinkedHashMap<>();
  /** Assets by digest, when there is no slot to keep them in. */
  private final Map<String, byte[]> assets = new HashMap<>();
  /** The connected watch, or null. */
  private Watch watch;
  /** What the app sent the watch, and the answers to the watch's requests, oldest first. */
  private final List<JSONObject> log = new ArrayList<>();
  private final Map<String, Channel> channels = new LinkedHashMap<>();
  private int requests;
  private int channelNumber;
  /** Whether the slot has the nodes' ids. */
  private boolean stored;

  private static final class Watch {
    final String name;
    final Set<String> capabilities = new LinkedHashSet<>();

    Watch(String name) {
      this.name = name;
    }
  }

  static WearState of(Gms gms) {
    return gms.state(WearState.class, () -> new WearState(gms));
  }

  private WearState(Gms gms) {
    this.gms = gms;
    this.delivery = new Delivery(gms);
    JSONObject saved = load();
    SecureRandom random = new SecureRandom();
    String phone = saved.optString("phone");
    String watchNode = saved.optString("watch");
    stored = !phone.isEmpty() && !watchNode.isEmpty();
    phoneId = phone.isEmpty() ? hex(random, 4) : phone;
    watchId = watchNode.isEmpty() ? hex(random, 4) : watchNode;
    JSONArray capabilities = saved.optJSONArray("capabilities");
    if (capabilities != null) {
      for (int i = 0; i < capabilities.length(); i++) addedCapabilities.add(capabilities.optString(i));
    }
    JSONArray data = saved.optJSONArray("items");
    if (data != null) {
      for (int i = 0; i < data.length(); i++) {
        JSONObject o = data.optJSONObject(i);
        Map<String, String> refs = new LinkedHashMap<>();
        JSONObject a = o.optJSONObject("assets");
        if (a != null) a.keys().forEachRemaining(k -> refs.put(k, a.optString(k)));
        DataItem item = new DataItem(o.optString("host"), o.optString("path"),
            o.has("data") ? java.util.Base64.getDecoder().decode(o.optString("data")) : null, refs);
        items.put(item.uri().toString(), item);
      }
    }
    // Constructed by Gms.state with no lock, maybe twice: registering on a dropped copy does no harm.
    gms.onClose(this::close);
  }

  private static String hex(SecureRandom random, int bytes) {
    byte[] b = new byte[bytes];
    random.nextBytes(b);
    return HexFormat.of().formatHex(b);
  }

  // -- the nodes

  /** The phone's node: its id is in the slot from the first time somebody learns it. */
  Node phone() {
    synchronized (this) {
      if (!stored) save();
    }
    String name = Settings.Global.getString(gms.app().getContentResolver(), Settings.Global.DEVICE_NAME);
    return new Node(phoneId, name == null ? Build.MODEL : name, true);
  }

  synchronized Node watch() {
    return watch == null ? null : new Node(watchId, watch.name, true);
  }

  List<Node> connected() {
    Node node = watch();
    return node == null ? List.of() : List.of(node);
  }

  /** The nodes that have {@code capability}: the phone's own never. */
  synchronized List<Node> withCapability(String capability) {
    return watch != null && watch.capabilities.contains(capability) ? List.of(watch()) : List.of();
  }

  synchronized Set<String> watchCapabilities() {
    return watch == null ? Set.of() : new LinkedHashSet<>(watch.capabilities);
  }

  /** The app's capabilities, which the watch sees: its res/values/wear.xml ones and those it added. */
  Set<String> phoneCapabilities() {
    Set<String> all = new LinkedHashSet<>(declaredCapabilities());
    synchronized (this) {
      all.addAll(addedCapabilities);
    }
    return all;
  }

  private List<String> declaredCapabilities() {
    var resources = gms.app().getResources();
    int id = resources.getIdentifier("android_wear_capabilities", "array", gms.app().getPackageName());
    return id == 0 ? List.of() : List.of(resources.getStringArray(id));
  }

  /** False if the app has it already. */
  boolean addCapability(String name) {
    if (declaredCapabilities().contains(name)) return false;
    synchronized (this) {
      if (!addedCapabilities.add(name)) return false;
      save();
    }
    return true;
  }

  /** False unless the app added it (a declared one cannot be removed). */
  synchronized boolean removeCapability(String name) {
    if (!addedCapabilities.remove(name)) return false;
    save();
    return true;
  }

  // -- the watch

  /** False if one is connected already. */
  boolean connect(String name) {
    Node node;
    synchronized (this) {
      if (watch != null) return false;
      watch = new Watch(name);
      node = watch();
      if (!stored) save();
    }
    delivery.peers(uri(node.id(), "/"), Delivery.ON_PEER_CONNECTED, p -> {
      p.writeInt(1);
      Parcels.node(p, node);
    });
    connectedNodes(List.of(node));
    return true;
  }

  /** The watch goes: its capabilities with it, and its channels. The data items stay, as the phone keeps them. */
  boolean disconnect() {
    Node node;
    Set<String> capabilities;
    List<Channel> open;
    synchronized (this) {
      if (watch == null) return false;
      node = watch();
      capabilities = new LinkedHashSet<>(watch.capabilities);
      watch = null;
      open = openChannels();
    }
    for (Channel c : open) closeChannel(c, "disconnected", 1, 0);  // CLOSE_REASON_DISCONNECTED
    for (String capability : capabilities) capabilityChanged(capability);
    delivery.peers(uri(node.id(), "/"), Delivery.ON_PEER_DISCONNECTED, p -> {
      p.writeInt(1);
      Parcels.node(p, node);
    });
    connectedNodes(List.of());
    return true;
  }

  private void connectedNodes(List<Node> nodes) {
    delivery.peers(uri(phoneId, "/"), Delivery.ON_CONNECTED_NODES, p -> {
      p.writeInt(nodes.size());
      for (Node n : nodes) {
        p.writeInt(1);
        Parcels.node(p, n);
      }
    });
  }

  /** False if no watch is connected, or it already has or lacks the capability. */
  boolean watchCapability(String name, boolean add) {
    synchronized (this) {
      if (watch == null || !(add ? watch.capabilities.add(name) : watch.capabilities.remove(name))) return false;
    }
    capabilityChanged(name);
    return true;
  }

  private void capabilityChanged(String name) {
    List<Node> nodes = withCapability(name);
    delivery.event(Delivery.CAPABILITY, uri(phoneId, "/" + name), null, Delivery.ON_CAPABILITY, p -> {
      p.writeInt(1);
      Parcels.capability(p, name, nodes);
    });
  }

  private static Uri uri(String host, String path) {
    return new Uri.Builder().scheme("wear").authority(host).path(path).build();
  }

  // -- messages and requests

  /** A message from the watch to the app: how many listeners and services were told. */
  int messageToApp(String path, byte[] data) {
    String source;
    int id;
    synchronized (this) {
      source = watchId;
      id = ++requests;
    }
    return delivery.event(Delivery.MESSAGE, uri(source, path), null, Delivery.ON_MESSAGE, p -> {
      p.writeInt(1);
      Parcels.message(p, id, path, data, source);
    });
  }

  /** The app sends the watch a message: its request id, or -1 if the node is not connected. */
  synchronized int messageFromApp(String node, String path, byte[] data) {
    if (watch == null || !watchId.equals(node)) return -1;
    int id = ++requests;
    record("message", path, data, id);
    return id;
  }

  /** The app's request of the watch, which has nothing that answers one. False if the node is not connected. */
  synchronized boolean requestFromApp(String node, String path, byte[] data) {
    if (watch == null || !watchId.equals(node)) return false;
    record("request", path, data, ++requests);
    return true;
  }

  /**
   * The watch asks the app (MessageClient.sendRequest): the request id, or -1 if the app has nothing that takes it. The
   * answer is kept with what the watch received.
   */
  int requestToApp(String path, byte[] data) {
    String source;
    int id;
    synchronized (this) {
      source = watchId;
      id = ++requests;
    }
    boolean taken = delivery.request(uri(source, path), p -> {
      p.writeInt(1);
      Parcels.message(p, id, path, data, source);
      p.writeStrongBinder(new ResponseBinder(this, id, path));
    });
    return taken ? id : -1;
  }

  synchronized void answered(int id, String path, boolean success, byte[] data) {
    record(success ? "response" : "failed", path, data, id);
  }

  private void record(String kind, String path, byte[] data, int id) {
    try {
      JSONObject o = new JSONObject().put("kind", kind).put("path", path).put("requestId", id);
      bytes(o, data);
      log.add(o);
      if (log.size() > MAX_LOG) log.removeFirst();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** {@code data} as "text" if it is UTF-8 without control characters, else "hex", with its length. */
  static void bytes(JSONObject into, byte[] data) throws JSONException {
    int length = data == null ? 0 : data.length;
    into.put("bytes", length);
    if (length == 0) return;
    String text = new String(data, StandardCharsets.UTF_8);
    boolean printable = java.util.Arrays.equals(text.getBytes(StandardCharsets.UTF_8), data)
        && text.codePoints().allMatch(c -> !Character.isISOControl(c) || c == '\n' || c == '\t');
    if (printable) into.put("text", text);
    else into.put("hex", HexFormat.of().formatHex(data));
  }

  synchronized String messages() {
    return new JSONArray(log).toString();
  }

  synchronized void clearMessages() {
    log.clear();
  }

  // -- data items

  /** DataApi's size limit: an item's own bytes, without its assets. */
  static final int MAX_DATA = 100 * 1024;

  /**
   * Puts an item, with the bytes of the assets it brings by digest, and tells the app's listeners, unless nothing
   * changed: the Data Layer says nothing of that.
   */
  DataItem put(DataItem item, Map<String, byte[]> brought) {
    synchronized (this) {
      brought.forEach(this::keep);
      DataItem old = items.put(item.uri().toString(), item);
      if (old != null && old.sameContent(item)) return item;
      if (old != null) release(List.of(old));
      save();
    }
    changed(item, 1);  // TYPE_CHANGED
    return item;
  }

  synchronized DataItem get(Uri uri) {
    for (DataItem item : items.values()) if (matches(item, uri, false)) return item;
    return null;
  }

  synchronized List<DataItem> items(Uri uri, boolean prefix) {
    List<DataItem> found = new ArrayList<>();
    for (DataItem item : items.values()) if (uri == null || matches(item, uri, prefix)) found.add(item);
    return found;
  }

  /** Deletes the items {@code uri} names, on every node when it names none; returns how many. */
  int delete(Uri uri, boolean prefix) {
    List<DataItem> gone;
    synchronized (this) {
      gone = items(uri, prefix);
      if (gone.isEmpty()) return 0;
      for (DataItem item : gone) items.remove(item.uri().toString());
      release(gone);
      save();
    }
    for (DataItem item : gone) changed(new DataItem(item.host(), item.path(), null, Map.of()), 2);  // TYPE_DELETED
    return gone.size();
  }

  /** A DataClient filter: the node if the URI names one, the path literally or as a prefix if it has one. */
  private static boolean matches(DataItem item, Uri uri, boolean prefix) {
    String host = uri.getAuthority();
    if (host != null && !host.isEmpty() && !host.equals("*") && !host.equals(item.host())) return false;
    String path = uri.getPath();
    if (path == null || path.isEmpty()) return true;
    return prefix ? item.path().startsWith(path) : item.path().equals(path);
  }

  private void changed(DataItem item, int type) {
    delivery.event(Delivery.DATA, item.uri(), null, Delivery.ON_DATA, p -> {
      p.writeInt(1);
      Parcels.dataHolder(p, List.of(item), type);
    });
  }

  /** The nodes' ids, to say whose item a put is. */
  synchronized boolean node(String id) {
    return id.equals(phoneId) || id.equals(watchId);
  }

  String watchId() {
    return watchId;
  }

  /** The digest items refer to an asset's bytes by. */
  static String digest(byte[] bytes) {
    try {
      return "asset-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** In the slot when there is one, in memory otherwise (a test run). */
  private void keep(String digest, byte[] bytes) {
    Path dir = assetDir();
    if (dir == null) assets.put(digest, bytes);
    else if (!Files.exists(dir.resolve(digest))) write(dir.resolve(digest), bytes);
  }

  /** Drops the assets of {@code gone} items that no item left names. */
  private void release(List<DataItem> gone) {
    Path dir = assetDir();
    for (DataItem item : gone) {
      for (String digest : item.assets().values()) {
        if (items.values().stream().anyMatch(i -> i.assets().containsValue(digest))) continue;
        assets.remove(digest);
        if (dir == null) continue;
        try {
          Files.deleteIfExists(dir.resolve(digest));
        } catch (IOException e) {
          gms.log("wear", "cannot delete " + dir.resolve(digest) + ": " + e);
        }
      }
    }
  }

  /** An asset's bytes, or null if there is none of that digest. */
  byte[] assetBytes(String digest) {
    synchronized (this) {
      byte[] bytes = assets.get(digest);
      if (bytes != null) return bytes;
    }
    Path dir = assetDir();
    if (dir == null || !digest.matches("asset-[0-9a-f]{40}")) return null;
    try {
      return Files.readAllBytes(dir.resolve(digest));
    } catch (IOException e) {
      return null;
    }
  }

  // -- channels

  synchronized Channel openChannel(String node, String path, String by) {
    if (watch == null || !watchId.equals(node)) return null;
    Channel c = new Channel("ch" + ++channelNumber, node, path, by, this::channelEvent);
    channels.put(c.token, c);
    while (channels.size() > MAX_CHANNELS) {
      Channel oldest = channels.values().stream().filter(x -> !x.open()).findFirst().orElse(null);
      if (oldest == null) break;
      channels.remove(oldest.token);
    }
    return c;
  }

  /** The watch opens a channel: the app's channel callbacks and services hear of it. */
  Channel watchOpens(String path) {
    Channel c = openChannel(watchId, path, "watch");
    if (c != null) channelEvent(c, Channel.OPENED, 0, 0);
    return c;
  }

  synchronized Channel channel(String token) {
    return channels.get(token);
  }

  synchronized List<Channel> channels() {
    return new ArrayList<>(channels.values());
  }

  private synchronized List<Channel> openChannels() {
    return channels.values().stream().filter(Channel::open).toList();
  }

  /** The watch ends its output: the app's input reaches its end. */
  boolean watchEnds(Channel c) {
    return c.end();
  }

  /** Closes a channel: {@code reason} is what the app's callbacks are told (ChannelCallback's CLOSE_REASON_*). */
  void closeChannel(Channel c, String by, int reason, int code) {
    c.close(gms, by, reason, code, () -> channelEvent(c, Channel.CLOSED, reason, code));
  }

  private void channelEvent(Channel c, int type, int reason, int code) {
    delivery.event(Delivery.CHANNEL, uri(c.nodeId, c.path), c.token, Delivery.ON_CHANNEL, p -> {
      p.writeInt(1);
      Parcels.channelEvent(p, c, type, reason, code);
    });
  }

  private void close() {
    for (Channel c : channels()) c.shutdown();
  }

  // -- what outlives the process

  @Override
  public synchronized List<String> restartCommands() {
    List<String> lines = new ArrayList<>();
    if (watch == null && log.isEmpty()) return lines;
    RestartState.registration(lines, gms, Restore.class, p -> {
      p.writeString(watch == null ? null : watch.name);
      p.writeStringList(watch == null ? List.of() : new ArrayList<>(watch.capabilities));
      p.writeString(new JSONArray(log).toString());
      p.writeInt(requests);
    });
    return lines;
  }

  /**
   * A replay's next channel has the id the recording's had, which its `gms wear channel` commands name. The channels
   * themselves end with the process.
   */
  @Override
  public synchronized List<String> checkpointCommands() {
    List<String> lines = new ArrayList<>();
    int number = channelNumber;
    if (number > 0) RestartState.registration(lines, gms, RestoreChannels.class, p -> p.writeInt(number));
    return lines;
  }

  public static final class RestoreChannels implements RestartState.Restorer {
    @Override
    public void restore(Gms gms, Parcel in) {
      WearState state = of(gms);
      int number = in.readInt();
      synchronized (state) {
        state.channelNumber = number;
      }
    }
  }

  /** Puts back the connection and the watch's inbox, telling the app nothing: an app's restart reconnects nothing. */
  public static final class Restore implements RestartState.Restorer {
    @Override
    public void restore(Gms gms, Parcel in) {
      WearState state = of(gms);
      String name = in.readString();
      List<String> capabilities = in.createStringArrayList();
      String log = in.readString();
      int requests = in.readInt();
      synchronized (state) {
        if (name != null) {
          state.watch = new Watch(name);
          state.watch.capabilities.addAll(capabilities);
        }
        try {
          JSONArray a = new JSONArray(log);
          for (int i = 0; i < a.length(); i++) state.log.add(a.getJSONObject(i));
        } catch (JSONException e) {
          gms.log("wear", "the watch's messages are not restored: " + e);
        }
        state.requests = requests;
      }
    }
  }

  // -- the slot

  private Path assetDir() {
    Path dir = gms.dir();
    if (dir == null) return null;
    Path assetDir = dir.resolve("wear-assets");
    try {
      Files.createDirectories(assetDir);
    } catch (IOException e) {
      gms.log("wear", "cannot make " + assetDir + ": " + e);
      return null;
    }
    return assetDir;
  }

  private JSONObject load() {
    Path dir = gms.dir();
    Path file = dir == null ? null : dir.resolve("wear.json");
    if (file == null || !Files.exists(file)) return new JSONObject();
    try {
      return new JSONObject(Files.readString(file));
    } catch (IOException | JSONException e) {
      gms.log("wear", "cannot read " + file + ", starting empty: " + e);
      return new JSONObject();
    }
  }

  synchronized void save() {
    Path dir = gms.dir();
    if (dir == null) return;
    stored = true;
    try {
      JSONArray data = new JSONArray();
      for (DataItem item : items.values()) {
        JSONObject o = new JSONObject().put("host", item.host()).put("path", item.path());
        if (item.data() != null) o.put("data", java.util.Base64.getEncoder().encodeToString(item.data()));
        if (!item.assets().isEmpty()) o.put("assets", new JSONObject(item.assets()));
        data.put(o);
      }
      JSONObject saved = new JSONObject().put("phone", phoneId).put("watch", watchId)
          .put("capabilities", new JSONArray(addedCapabilities)).put("items", data);
      write(dir.resolve("wear.json"), saved.toString().getBytes(StandardCharsets.UTF_8));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private void write(Path file, byte[] bytes) {
    try {
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.write(tmp, bytes);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      gms.log("wear", "cannot write " + file + ": " + e);
    }
  }
}
