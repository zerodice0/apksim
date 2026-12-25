package dev.apksim.gms;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import java.util.ArrayList;
import java.util.List;

/**
 * The SafeParcelable wire format of Google's client libraries, read and written as their SafeParcelReader and Writer
 * do: an object is a header (id 0x4F45) and its fields, each a header (id in the low 16 bits, payload size in the high
 * 16) and a payload; a size of 0xFFFF means the size is the next int. Robolectric's Parcel is a list of typed values,
 * not bytes: a value must be read as the type it was written, so these use the same Parcel calls in the same order as
 * the client, and skip a field only by moving past its size.
 *
 * <pre>
 * reading:  int end = beginRead(p);
 *           while (p.dataPosition() < end) { int h = header(p); switch (id(h)) { case 1 -> x = readInt(p, h); ...
 *             default -> skip(p, h); } }
 * writing:  int start = beginWrite(p); writeInt(p, 1, x); ... endWrite(p, start);
 * </pre>
 *
 * A null value is not written, as the client's writers leave it out; a field written empty reads as null.
 */
public final class SafeParcel {
  private SafeParcel() {}

  private static final int OBJECT = 20293;
  private static final int VARIABLE = 0xFFFF0000;

  public interface Reader<T> {
    T read(Parcel p);
  }

  public interface Writer<T> {
    void write(Parcel p, T value);
  }

  // reading

  /** Reads an object's header; returns the position its fields end at. */
  public static int beginRead(Parcel p) {
    int header = p.readInt();
    if (id(header) != OBJECT) throw new IllegalStateException("not a SafeParcelable: header " + Integer.toHexString(header));
    int size = size(p, header);
    return p.dataPosition() + size;
  }

  public static int header(Parcel p) {
    return p.readInt();
  }

  public static int id(int header) {
    return header & 0xFFFF;
  }

  private static int size(Parcel p, int header) {
    return (header & VARIABLE) == VARIABLE ? p.readInt() : header >>> 16;
  }

  public static void skip(Parcel p, int header) {
    int size = size(p, header);
    p.setDataPosition(p.dataPosition() + size);
  }

  public static int readInt(Parcel p, int header) {
    size(p, header);
    return p.readInt();
  }

  public static long readLong(Parcel p, int header) {
    size(p, header);
    return p.readLong();
  }

  public static boolean readBoolean(Parcel p, int header) {
    return readInt(p, header) != 0;
  }

  public static float readFloat(Parcel p, int header) {
    size(p, header);
    return p.readFloat();
  }

  public static double readDouble(Parcel p, int header) {
    size(p, header);
    return p.readDouble();
  }

  /** A boxed field: null when written empty. */
  public static Long readLongObject(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.readLong();
  }

  public static Double readDoubleObject(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.readDouble();
  }

  public static String readString(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.readString();
  }

  public static byte[] readBytes(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.createByteArray();
  }

  public static IBinder readBinder(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.readStrongBinder();
  }

  public static Bundle readBundle(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.readBundle();
  }

  /** A Parcelable field of a framework type (Account, PendingIntent, Location...). */
  public static <T extends Parcelable> T readParcelable(Parcel p, int header, Parcelable.Creator<T> c) {
    return size(p, header) == 0 ? null : c.createFromParcel(p);
  }

  /** A nested SafeParcelable field: {@code r} reads the whole object, from {@link #beginRead}. */
  public static <T> T readObject(Parcel p, int header, Reader<T> r) {
    return size(p, header) == 0 ? null : r.read(p);
  }

  /** A typed array or list of objects (each with its length before it); null elements are left out. */
  public static <T> List<T> readList(Parcel p, int header, Reader<T> r) {
    if (size(p, header) == 0) return null;
    int n = p.readInt();
    List<T> list = new ArrayList<>(Math.max(0, n));
    for (int i = 0; i < n; i++) {
      if (p.readInt() != 0) list.add(r.read(p));
    }
    return list;
  }

  public static List<String> readStringList(Parcel p, int header) {
    return size(p, header) == 0 ? null : p.createStringArrayList();
  }

  // writing

  /** Writes an object's header; give the result to {@link #endWrite}. */
  public static int beginWrite(Parcel p) {
    return begin(p, OBJECT);
  }

  public static void endWrite(Parcel p, int start) {
    int end = p.dataPosition();
    p.setDataPosition(start - 4);
    p.writeInt(end - start);
    p.setDataPosition(end);
  }

  private static int begin(Parcel p, int id) {
    p.writeInt(id | VARIABLE);
    p.writeInt(0);  // the size, patched by endWrite
    return p.dataPosition();
  }

  private static void fixed(Parcel p, int id, int size) {
    p.writeInt(id | size << 16);
  }

  public static void writeInt(Parcel p, int id, int v) {
    fixed(p, id, 4);
    p.writeInt(v);
  }

  public static void writeLong(Parcel p, int id, long v) {
    fixed(p, id, 8);
    p.writeLong(v);
  }

  public static void writeBoolean(Parcel p, int id, boolean v) {
    writeInt(p, id, v ? 1 : 0);
  }

  public static void writeFloat(Parcel p, int id, float v) {
    fixed(p, id, 4);
    p.writeFloat(v);
  }

  public static void writeDouble(Parcel p, int id, double v) {
    fixed(p, id, 8);
    p.writeDouble(v);
  }

  public static void writeLongObject(Parcel p, int id, Long v) {
    if (v != null) writeLong(p, id, v);
  }

  public static void writeDoubleObject(Parcel p, int id, Double v) {
    if (v != null) writeDouble(p, id, v);
  }

  public static void writeFloats(Parcel p, int id, float[] v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeFloatArray(v);
    endWrite(p, start);
  }

  public static void writeString(Parcel p, int id, String v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeString(v);
    endWrite(p, start);
  }

  public static void writeBytes(Parcel p, int id, byte[] v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeByteArray(v);
    endWrite(p, start);
  }

  public static void writeStringArray(Parcel p, int id, String[] v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeStringArray(v);
    endWrite(p, start);
  }

  /** A typed array of framework Parcelables, as {@code Parcel.createTypedArray} reads it. */
  public static <T extends Parcelable> void writeTypedArray(Parcel p, int id, T[] v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeTypedArray(v, 0);
    endWrite(p, start);
  }

  public static void writeStringList(Parcel p, int id, List<String> v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeStringList(v);
    endWrite(p, start);
  }

  public static void writeBinder(Parcel p, int id, IBinder v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeStrongBinder(v);
    endWrite(p, start);
  }

  public static void writeBundle(Parcel p, int id, Bundle v) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeBundle(v);
    endWrite(p, start);
  }

  public static void writeParcelable(Parcel p, int id, Parcelable v) {
    if (v == null) return;
    int start = begin(p, id);
    v.writeToParcel(p, 0);
    endWrite(p, start);
  }

  public static <T> void writeObject(Parcel p, int id, T v, Writer<T> w) {
    if (v == null) return;
    int start = begin(p, id);
    w.write(p, v);
    endWrite(p, start);
  }

  /** A typed array or list of objects; {@code w} writes one, from {@link #beginWrite} to {@link #endWrite}. */
  public static <T> void writeList(Parcel p, int id, List<T> v, Writer<T> w) {
    if (v == null) return;
    int start = begin(p, id);
    p.writeInt(v.size());
    for (T element : v) {
      if (element == null) {
        p.writeInt(0);
        continue;
      }
      p.writeInt(1);  // the element's length, patched below
      int from = p.dataPosition();
      w.write(p, element);
      endWrite(p, from);
    }
    endWrite(p, start);
  }
}
