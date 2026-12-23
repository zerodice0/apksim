package dev.apksim.gms.fcm;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The part of the protobuf wire format the checkin and MCS messages need, by field number. Hand written so that no
 * protobuf library joins the runtime's class path, where an app that brings its own would get apksim's copy.
 */
final class Proto {
  private static final int VARINT = 0;
  private static final int FIXED64 = 1;
  private static final int BYTES = 2;
  private static final int FIXED32 = 5;

  private Proto() {}

  static void writeVarint(ByteArrayOutputStream out, long value) {
    while ((value & ~0x7FL) != 0) {
      out.write((int) (value & 0x7F) | 0x80);
      value >>>= 7;
    }
    out.write((int) value);
  }

  /** A varint from a stream, as the MCS framing has one before each message. */
  static long readVarint(InputStream in) throws IOException {
    long value = 0;
    for (int shift = 0; shift < 64; shift += 7) {
      int b = in.read();
      if (b < 0) throw new EOFException("stream ended inside a varint");
      value |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) return value;
    }
    throw new IOException("varint longer than 64 bits");
  }

  /** One message, written field by field. A null string or byte array leaves its field out. */
  static final class Writer {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private void tag(int field, int wire) {
      writeVarint(out, (long) field << 3 | wire);
    }

    /** int32, int64, bool and enum fields. */
    Writer varint(int field, long value) {
      tag(field, VARINT);
      writeVarint(out, value);
      return this;
    }

    Writer fixed64(int field, long value) {
      tag(field, FIXED64);
      for (int i = 0; i < 64; i += 8) out.write((int) (value >>> i));
      return this;
    }

    Writer bytes(int field, byte[] value) {
      if (value == null) return this;
      tag(field, BYTES);
      writeVarint(out, value.length);
      out.write(value, 0, value.length);
      return this;
    }

    Writer string(int field, String value) {
      return value == null ? this : bytes(field, value.getBytes(StandardCharsets.UTF_8));
    }

    Writer message(int field, Writer value) {
      return bytes(field, value.toByteArray());
    }

    byte[] toByteArray() {
      return out.toByteArray();
    }
  }

  /**
   * Reads a message: {@code while (r.next())}, then for the field numbers it wants one typed getter, and
   * {@link #skip} for the rest. Truncated or mistyped input is an IOException.
   */
  static final class Reader {
    private final byte[] data;
    private final int end;
    private int pos;
    private int field;
    private int wire;

    Reader(byte[] data) {
      this(data, 0, data.length);
    }

    private Reader(byte[] data, int start, int end) {
      this.data = data;
      this.pos = start;
      this.end = end;
    }

    boolean next() throws IOException {
      if (pos >= end) return false;
      long tag = rawVarint();
      field = (int) (tag >>> 3);
      wire = (int) (tag & 7);
      return true;
    }

    int field() {
      return field;
    }

    private long rawVarint() throws IOException {
      long value = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        if (pos >= end) throw new EOFException("truncated protobuf varint");
        byte b = data[pos++];
        value |= (long) (b & 0x7F) << shift;
        if (b >= 0) return value;
      }
      throw new IOException("varint longer than 64 bits");
    }

    private void expect(int type) throws IOException {
      if (wire != type) throw new IOException("protobuf field " + field + " has wire type " + wire + ", not " + type);
    }

    private int length() throws IOException {
      long n = rawVarint();
      if (n < 0 || n > end - pos) throw new EOFException("truncated protobuf field " + field);
      return (int) n;
    }

    long varint() throws IOException {
      expect(VARINT);
      return rawVarint();
    }

    long fixed64() throws IOException {
      expect(FIXED64);
      if (end - pos < 8) throw new EOFException("truncated protobuf fixed64");
      long value = 0;
      for (int i = 0; i < 64; i += 8) value |= (data[pos++] & 0xFFL) << i;
      return value;
    }

    byte[] bytes() throws IOException {
      expect(BYTES);
      int n = length();
      byte[] value = new byte[n];
      System.arraycopy(data, pos, value, 0, n);
      pos += n;
      return value;
    }

    String string() throws IOException {
      expect(BYTES);
      int n = length();
      String value = new String(data, pos, n, StandardCharsets.UTF_8);
      pos += n;
      return value;
    }

    /** A nested message, read in place. */
    Reader message() throws IOException {
      expect(BYTES);
      int n = length();
      Reader nested = new Reader(data, pos, pos + n);
      pos += n;
      return nested;
    }

    void skip() throws IOException {
      switch (wire) {
        case VARINT -> rawVarint();
        case FIXED64 -> advance(8);
        case BYTES -> advance(length());
        case FIXED32 -> advance(4);
        default -> throw new IOException("unsupported protobuf wire type " + wire);
      }
    }

    private void advance(int n) throws IOException {
      if (end - pos < n) throw new EOFException("truncated protobuf field " + field);
      pos += n;
    }
  }
}
