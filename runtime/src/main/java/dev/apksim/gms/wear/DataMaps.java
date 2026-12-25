package dev.apksim.gms.wear;

import dev.apksim.Storage;
import dev.apksim.gms.fcm.Proto;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * DataMap's bytes and JSON, for `gms wear put` and `gms wear data`. The wire format is the protobuf the client's
 * DataMap.toByteArray writes (read from play-services-wearable 20.0.1): a map is repeated entries (1 key, 2 value), a
 * value 1 type and 2 the value in the field of its type. An Asset is an index into the DataItem's assets, keyed
 * "0", "1", ... as PutDataMapRequest keys them.
 */
final class DataMaps {
  private DataMaps() {}

  // The value types, which are also the field numbers but for the float array and null.
  private static final int BYTES = 1, STRING = 2, DOUBLE = 3, FLOAT = 4, LONG = 5, INT = 6, BYTE = 7, BOOLEAN = 8,
      MAP = 9, LIST = 10, STRINGS = 11, LONGS = 12, ASSET = 13, NULL = 14, FLOATS = 15;
  private static final int FLOATS_FIELD = 14;

  /** The map's bytes; each asset value's bytes are added to {@code assets}, at the index the map refers to. */
  static byte[] encode(JSONObject map, List<byte[]> assets) throws JSONException, IOException {
    Proto.Writer out = new Proto.Writer();
    TreeSet<String> keys = new TreeSet<>();
    map.keys().forEachRemaining(keys::add);
    for (String key : keys) out.message(1, entry(key, map.get(key), assets));
    return out.toByteArray();
  }

  private static Proto.Writer entry(String key, Object value, List<byte[]> assets) throws JSONException, IOException {
    return new Proto.Writer().string(1, key).message(2, value(value, assets));
  }

  private static Proto.Writer value(Object v, List<byte[]> assets) throws JSONException, IOException {
    Proto.Writer body = new Proto.Writer();
    int type;
    if (v == JSONObject.NULL) {
      type = NULL;
    } else if (v instanceof String s) {
      type = STRING;
      body.string(type, s);
    } else if (v instanceof Boolean b) {
      type = BOOLEAN;
      body.varint(type, b ? 1 : 0);
    } else if (v instanceof Integer i) {
      type = INT;
      body.varint(type, i);
    } else if (v instanceof Long l) {
      type = LONG;
      body.varint(type, l);
    } else if (v instanceof Number n) {
      type = DOUBLE;
      body.fixed64(type, Double.doubleToLongBits(n.doubleValue()));
    } else if (v instanceof JSONArray a) {
      type = LIST;
      for (int i = 0; i < a.length(); i++) {
        Object e = a.get(i);
        boolean wrapper = e instanceof JSONObject o && wrapped(o) != null;
        if (!(e == JSONObject.NULL || e instanceof String || e instanceof Integer || e instanceof JSONObject && !wrapper)) {
          throw new JSONException("an array holds strings, ints, objects or null (an ArrayList); for others use"
              + " {\"$strings\"|\"$longs\"|\"$floats\": [...]}");
        }
        body.message(type, value(e, assets));
      }
    } else if (v instanceof JSONObject o && wrapped(o) != null) {
      String tag = wrapped(o);
      Object x = o.get(tag);
      switch (tag) {
        case "$long" -> {
          type = LONG;
          body.varint(type, o.getLong(tag));
        }
        case "$double" -> {
          type = DOUBLE;
          body.fixed64(type, Double.doubleToLongBits(o.getDouble(tag)));
        }
        case "$float" -> {
          type = FLOAT;
          body.fixed32(type, Float.floatToIntBits((float) o.getDouble(tag)));
        }
        case "$byte" -> {
          type = BYTE;
          int b = (byte) o.getInt(tag);
          body.varint(type, (b << 1) ^ (b >> 31));  // sint32
        }
        case "$bytes" -> {
          type = BYTES;
          body.bytes(type, hex((String) x));
        }
        case "$strings" -> {
          type = STRINGS;
          JSONArray a = o.getJSONArray(tag);
          for (int i = 0; i < a.length(); i++) body.string(type, a.getString(i));
        }
        case "$longs" -> {
          type = LONGS;
          JSONArray a = o.getJSONArray(tag);
          for (int i = 0; i < a.length(); i++) body.varint(type, a.getLong(i));
        }
        case "$floats" -> {
          type = FLOATS;
          JSONArray a = o.getJSONArray(tag);
          for (int i = 0; i < a.length(); i++) body.fixed32(FLOATS_FIELD, Float.floatToIntBits((float) a.getDouble(i)));
        }
        default -> {  // the assets
          type = ASSET;
          assets.add(switch (tag) {
            case "$asset" -> ((String) x).getBytes(StandardCharsets.UTF_8);
            case "$assetHex" -> hex((String) x);
            default -> Files.readAllBytes(Storage.absolute((String) x));
          });
          body.varint(type, assets.size() - 1);
        }
      }
    } else if (v instanceof JSONObject o) {
      type = MAP;
      TreeSet<String> keys = new TreeSet<>();
      o.keys().forEachRemaining(keys::add);
      for (String key : keys) body.message(type, entry(key, o.get(key), assets));
    } else {
      throw new JSONException("cannot put " + v);
    }
    return new Proto.Writer().varint(1, type).message(2, body);
  }

  /**
   * {@code json} with each {"$assetFile": path} as the {"$assetHex": ...} of the file's bytes, or null if it names no
   * file. Written here: org.json writes a double of a whole number as an int.
   */
  static String withoutFiles(String json) throws JSONException, IOException {
    StringBuilder out = new StringBuilder();
    return write(new JSONObject(json), out) ? out.toString() : null;
  }

  private static boolean write(Object v, StringBuilder out) throws JSONException, IOException {
    boolean files = false;
    if (v instanceof JSONObject o && "$assetFile".equals(wrapped(o))) {
      byte[] bytes = Files.readAllBytes(Storage.absolute(o.getString("$assetFile")));
      out.append("{\"$assetHex\":\"").append(HexFormat.of().formatHex(bytes)).append("\"}");
      return true;
    } else if (v instanceof JSONObject o) {
      out.append('{');
      String comma = "";
      for (var keys = o.keys(); keys.hasNext(); comma = ",") {
        String key = keys.next();
        out.append(comma);
        write(key, out);
        out.append(':');
        files |= write(o.get(key), out);
      }
      out.append('}');
    } else if (v instanceof JSONArray a) {
      out.append('[');
      for (int i = 0; i < a.length(); i++) {
        if (i > 0) out.append(',');
        files |= write(a.get(i), out);
      }
      out.append(']');
    } else if (v instanceof String s) {
      out.append('"');
      for (char c : s.toCharArray()) {
        if (c == '"' || c == '\\') out.append('\\').append(c);
        else if (c < ' ') out.append(String.format("\\u%04x", (int) c));
        else out.append(c);
      }
      out.append('"');
    } else {
      out.append(v);  // a number, a boolean or null, as Java writes it: a double stays one
    }
    return files;
  }

  private static String wrapped(JSONObject o) {
    if (o.length() != 1) return null;
    String key = o.keys().next();
    return switch (key) {
      case "$long", "$double", "$float", "$byte", "$bytes", "$strings", "$longs", "$floats", "$asset", "$assetHex",
          "$assetFile" -> key;
      default -> null;
    };
  }

  private static byte[] hex(String s) throws JSONException {
    try {
      return HexFormat.of().parseHex(s);
    } catch (IllegalArgumentException e) {
      throw new JSONException("not hex: " + s);
    }
  }

  /**
   * The map as JSON, in the forms {@link #encode} takes (an asset as {"$asset": its key in the item's assets}); null if
   * {@code data} is not a DataMap, as an item put with its own bytes need not be.
   */
  static JSONObject decode(byte[] data) {
    if (data == null || data.length == 0) return null;
    try {
      JSONObject map = new JSONObject();
      for (Proto.Reader r = new Proto.Reader(data); r.next(); ) {
        if (r.field() != 1) return null;
        decodeEntry(r.message(), map);
      }
      return map;
    } catch (IOException | JSONException | RuntimeException e) {
      return null;
    }
  }

  private static void decodeEntry(Proto.Reader entry, JSONObject into) throws IOException, JSONException {
    String key = null;
    Object value = null;
    while (entry.next()) {
      if (entry.field() == 1) key = entry.string();
      else if (entry.field() == 2) value = decodeValue(entry.message());
      else throw new IOException("not an entry");
    }
    if (key == null || value == null) throw new IOException("not an entry");
    into.put(key, value);
  }

  private static Object decodeValue(Proto.Reader r) throws IOException, JSONException {
    int type = 0;
    Proto.Reader body = null;
    while (r.next()) {
      if (r.field() == 1) type = (int) r.varint();
      else if (r.field() == 2) body = r.message();
      else throw new IOException("not a value");
    }
    if (body == null) body = new Proto.Reader(new byte[0]);
    JSONObject map = new JSONObject();
    JSONArray list = new JSONArray();
    Object scalar = null;
    while (body.next()) {
      switch (type) {
        case MAP -> decodeEntry(body.message(), map);
        case LIST -> list.put(decodeValue(body.message()));
        case STRINGS -> list.put(body.string());
        case LONGS -> list.put(body.varint());
        case FLOATS -> list.put((double) Float.intBitsToFloat(body.fixed32()));
        case BYTES -> scalar = new JSONObject().put("$bytes", HexFormat.of().formatHex(body.bytes()));
        case STRING -> scalar = body.string();
        case DOUBLE -> scalar = new JSONObject().put("$double", Double.longBitsToDouble(body.fixed64()));
        case FLOAT -> scalar = new JSONObject().put("$float", (double) Float.intBitsToFloat(body.fixed32()));
        case LONG -> scalar = new JSONObject().put("$long", body.varint());
        case INT -> scalar = (int) body.varint();
        case BYTE -> {
          long z = body.varint();
          scalar = new JSONObject().put("$byte", (int) ((z >>> 1) ^ -(z & 1)));
        }
        case BOOLEAN -> scalar = body.varint() != 0;
        case ASSET -> scalar = new JSONObject().put("$asset", Long.toString(body.varint()));
        default -> throw new IOException("unknown value type " + type);
      }
    }
    // A field left out holds its default.
    return switch (type) {
      case MAP -> map;
      case LIST -> list;
      case STRINGS -> new JSONObject().put("$strings", list);
      case LONGS -> new JSONObject().put("$longs", list);
      case FLOATS -> new JSONObject().put("$floats", list);
      case NULL -> JSONObject.NULL;
      case STRING -> scalar == null ? "" : scalar;
      case INT -> scalar == null ? 0 : scalar;
      case BOOLEAN -> scalar == null ? false : scalar;
      case LONG -> scalar == null ? new JSONObject().put("$long", 0) : scalar;
      case ASSET -> scalar == null ? new JSONObject().put("$asset", "0") : scalar;
      case BYTES -> scalar == null ? new JSONObject().put("$bytes", "") : scalar;
      case DOUBLE -> scalar == null ? new JSONObject().put("$double", 0.0) : scalar;
      case FLOAT -> scalar == null ? new JSONObject().put("$float", 0.0) : scalar;
      case BYTE -> scalar == null ? new JSONObject().put("$byte", 0) : scalar;
      default -> throw new IOException("unknown value type " + type);
    };
  }
}
