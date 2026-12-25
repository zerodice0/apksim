package dev.apksim.gms.wear;

import android.net.Uri;
import dev.apksim.Storage;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * `gms wear`: the virtual watch's side of the Data Layer (docs/play-services.md "Wear OS watch"). One line per answer;
 * what goes to the app is delivered after the answer.
 */
public final class WearCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms wear [connect [NAME] | disconnect | capability add|remove NAME"
      + " | message PATH [TEXT|hex:HEX] | request PATH [TEXT|hex:HEX] | put PATH JSON|TEXT|hex:HEX | delete PATH"
      + " | data [PATH] | asset PATH KEY FILE | messages [clear] | channel open PATH|send ID TEXT|hex:HEX|end ID|"
      + "close ID [CODE]|list]";
  private static final String NOT_CONNECTED = "error: gms wear: no watch is connected (gms wear connect)";

  @Override
  public String run(Gms gms, String[] args) {
    WearState state = WearState.of(gms);
    if (args.length == 1) return status(state);
    String[] rest = Arrays.copyOfRange(args, 2, args.length);
    try {
      return switch (args[1]) {
        case "connect" -> {
          String name = rest.length == 0 ? "Virtual watch" : String.join(" ", rest);
          yield state.connect(name) ? "ok: watch " + state.watch().id() + " connected"
              : "error: gms wear: a watch is connected already (gms wear disconnect)";
        }
        case "disconnect" -> rest.length != 0 ? USAGE : state.disconnect() ? "ok: watch disconnected" : NOT_CONNECTED;
        case "capability" -> capability(state, rest);
        case "message", "request" -> message(state, args[1].equals("request"), rest);
        case "put" -> put(state, rest);
        case "delete" -> delete(state, rest);
        case "data" -> rest.length > 1 ? USAGE : data(state, rest.length == 0 ? null : rest[0]);
        case "asset" -> asset(state, rest);
        case "messages" -> {
          if (rest.length == 0) yield state.messages();
          if (rest.length != 1 || !rest[0].equals("clear")) yield USAGE;
          state.clearMessages();
          yield "ok: messages cleared";
        }
        case "channel" -> channel(state, rest);
        default -> USAGE;
      };
    } catch (JSONException | IOException | IllegalArgumentException e) {
      return "error: gms wear: " + String.valueOf(e.getMessage()).replace('\n', ' ');
    }
  }

  /**
   * A `gms wear put` as a flight recording keeps it: with the bytes of the files it names ($assetHex for $assetFile), so
   * that a replay reads no file of the recording computer's and the recording names none. Null to keep nothing: the
   * command fails the same way.
   */
  public static String[] recorded(String[] a) {
    String text = String.join(" ", Arrays.copyOfRange(a, 4, a.length));
    if (!text.startsWith("{")) return a;
    try {
      String portable = DataMaps.withoutFiles(text);
      return portable == null ? a : new String[] {a[0], a[1], a[2], a[3], portable};
    } catch (JSONException | IOException | RuntimeException e) {
      return null;
    }
  }

  private static String status(WearState state) {
    Node phone = state.phone();
    Node watch = state.watch();
    String connected = watch == null ? "no watch connected"
        : "watch " + watch.id() + " \"" + watch.name() + "\", capabilities " + state.watchCapabilities();
    long open = state.channels().stream().filter(Channel::open).count();
    return "wear: " + connected + "; phone " + phone.id() + " \"" + phone.name() + "\", capabilities "
        + state.phoneCapabilities() + "; data items " + state.items(null, false).size() + "; listeners: message "
        + state.delivery.listeners(Delivery.MESSAGE) + ", data " + state.delivery.listeners(Delivery.DATA)
        + ", capability " + state.delivery.listeners(Delivery.CAPABILITY) + ", channel "
        + state.delivery.listeners(Delivery.CHANNEL) + "; open channels " + open;
  }

  private static String capability(WearState state, String[] rest) {
    if (rest.length != 2 || !rest[0].equals("add") && !rest[0].equals("remove")) return USAGE;
    if (state.watch() == null) return NOT_CONNECTED;
    boolean add = rest[0].equals("add");
    if (!state.watchCapability(rest[1], add)) {
      return "error: gms wear: the watch " + (add ? "has " : "does not have ") + rest[1];
    }
    return "ok: watch capabilities " + state.watchCapabilities();
  }

  private static String path(String path) {
    if (!path.startsWith("/")) throw new IllegalArgumentException("a path starts with / (got " + path + ")");
    return path;
  }

  /** The words as text, or the bytes of a single hex:... word. */
  private static byte[] payload(String[] words) {
    if (words.length == 1 && words[0].startsWith("hex:")) return HexFormat.of().parseHex(words[0].substring(4));
    return String.join(" ", words).getBytes(StandardCharsets.UTF_8);
  }

  private static String message(WearState state, boolean request, String[] rest) {
    if (rest.length == 0) return USAGE;
    String path = path(rest[0]);
    if (state.watch() == null) return NOT_CONNECTED;
    byte[] data = payload(Arrays.copyOfRange(rest, 1, rest.length));
    if (request) {
      int id = state.requestToApp(path, data);
      return id < 0 ? "error: gms wear: the app has no service or RpcService for " + path
          : "ok: request " + id + " sent: the answer is in gms wear messages";
    }
    int told = state.messageToApp(path, data);
    return "ok: message " + path + " sent to " + told + (told == 1 ? " receiver" : " receivers");
  }

  private static String put(WearState state, String[] rest) throws JSONException, IOException {
    if (rest.length < 2) return USAGE;
    String path = path(rest[0]);
    if (state.watch() == null) return NOT_CONNECTED;
    String[] words = Arrays.copyOfRange(rest, 1, rest.length);
    String text = String.join(" ", words);
    Map<String, String> assets = new LinkedHashMap<>();
    Map<String, byte[]> brought = new LinkedHashMap<>();
    byte[] data;
    if (text.startsWith("{")) {
      List<byte[]> bytes = new ArrayList<>();
      data = DataMaps.encode(new JSONObject(text), bytes);
      for (int i = 0; i < bytes.size(); i++) {
        String digest = WearState.digest(bytes.get(i));
        assets.put(Integer.toString(i), digest);
        brought.put(digest, bytes.get(i));
      }
    } else {
      data = payload(words);
    }
    if (data.length > WearState.MAX_DATA) return "error: gms wear: a data item's bytes are at most 100 KB";
    DataItem item = state.put(new DataItem(state.watchId(), path, data, assets), brought);
    return "ok: put " + item.uri();
  }

  private static String delete(WearState state, String[] rest) {
    if (rest.length != 1) return USAGE;
    int deleted = state.delete(Uri.parse("wear://*" + path(rest[0])), false);
    return "ok: deleted " + deleted + (deleted == 1 ? " item" : " items");
  }

  private static String data(WearState state, String path) throws JSONException {
    Uri uri = path == null ? null : Uri.parse("wear://*" + path(path));
    JSONArray all = new JSONArray();
    for (DataItem item : state.items(uri, false)) {
      JSONObject o = new JSONObject().put("uri", item.uri().toString());
      JSONObject map = DataMaps.decode(item.data());
      if (map != null) o.put("map", map);
      else WearState.bytes(o, item.data());
      if (!item.assets().isEmpty()) {
        JSONObject assets = new JSONObject();
        for (Map.Entry<String, String> e : item.assets().entrySet()) {
          byte[] bytes = state.assetBytes(e.getValue());
          JSONObject asset = new JSONObject().put("digest", e.getValue());
          if (bytes != null) WearState.bytes(asset, bytes);
          assets.put(e.getKey(), asset);
        }
        o.put("assets", assets);
      }
      all.put(o);
    }
    return all.toString();
  }

  private static String asset(WearState state, String[] rest) throws IOException {
    if (rest.length != 3) return USAGE;
    for (DataItem item : state.items(Uri.parse("wear://*" + path(rest[0])), false)) {
      String digest = item.assets().get(rest[1]);
      byte[] bytes = digest == null ? null : state.assetBytes(digest);
      if (bytes == null) continue;
      Files.write(Storage.absolute(rest[2]), bytes);
      return "ok: wrote " + bytes.length + " bytes to " + Storage.absolute(rest[2]);
    }
    return "error: gms wear: no asset " + rest[1] + " at " + rest[0];
  }

  private static String channel(WearState state, String[] rest) throws JSONException {
    if (rest.length == 0) return USAGE;
    if (rest[0].equals("list") && rest.length == 1) return channels(state);
    if (rest.length < 2) return USAGE;
    if (rest[0].equals("open")) {
      if (rest.length != 2) return USAGE;
      Channel c = state.watchOpens(path(rest[1]));
      return c == null ? NOT_CONNECTED : "ok: channel " + c.token + " opened";
    }
    Channel c = state.channel(rest[1]);
    if (c == null) return "error: gms wear: no channel " + rest[1] + " (gms wear channel list)";
    if (!c.open()) return "error: gms wear: channel " + c.token + " is closed";
    return switch (rest[0]) {
      case "send" -> {
        byte[] data = payload(Arrays.copyOfRange(rest, 2, rest.length));
        yield rest.length < 3 ? USAGE : c.send(data) ? "ok: sent " + data.length + " bytes on " + c.token
            : "error: gms wear: the watch ended " + c.token + "'s stream";
      }
      case "end" -> rest.length != 2 ? USAGE : state.watchEnds(c) ? "ok: ended " + c.token + "'s stream"
          : "error: gms wear: the watch ended " + c.token + "'s stream";
      case "close" -> {
        if (rest.length > 3) yield USAGE;
        state.closeChannel(c, "watch", 2, rest.length == 3 ? Integer.parseInt(rest[2]) : 0);  // REMOTE_CLOSE
        yield "ok: closed " + c.token;
      }
      default -> USAGE;
    };
  }

  private static String channels(WearState state) throws JSONException {
    JSONArray all = new JSONArray();
    for (Channel c : state.channels()) {
      JSONObject fromApp = new JSONObject();
      WearState.bytes(fromApp, c.fromApp());
      JSONObject o = new JSONObject().put("id", c.token).put("path", c.path).put("openedBy", c.openedBy)
          .put("open", c.open()).put("fromApp", fromApp).put("appOutputEnded", c.appOutputEnded());
      if (!c.open()) o.put("closedBy", c.closedBy()).put("errorCode", c.errorCode());
      all.put(o);
    }
    return all.toString();
  }
}
