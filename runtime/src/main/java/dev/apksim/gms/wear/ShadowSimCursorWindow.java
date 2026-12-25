package dev.apksim.gms.wear;

import android.database.Cursor;
import android.database.CursorWindow;
import android.os.Parcel;
import android.os.Parcelable;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * CursorWindow across a Parcel, which the Wearable client's DataHolder crosses in: the native window has no
 * implementation for a Java Parcel (UnsatisfiedLinkError). The window's rows are written out and read into a new window;
 * its natives run as they are otherwise. Registered with --play-services sim only.
 */
@Implements(value = CursorWindow.class, isInAndroidSdk = false, callNativeMethodsByDefault = true)
public class ShadowSimCursorWindow {
  private static final long SIZE = 4 * 1024 * 1024;

  @RealObject private CursorWindow window;
  /** The column count, which CursorWindow cannot be asked for. */
  private int columns;

  @Implementation
  protected boolean setNumColumns(int number) {
    boolean set = Shadow.directlyOn(window, CursorWindow.class, "setNumColumns", ClassParameter.from(int.class, number));
    if (set) columns = number;
    return set;
  }

  @Implementation
  protected void writeToParcel(Parcel out, int flags) {
    int rows = window.getNumRows();
    // A window SQLite's native code filled set its column count there, past this shadow.
    if (rows > 0 && columns == 0) {
      throw new UnsupportedOperationException("a CursorWindow filled by native code cannot cross a Parcel here");
    }
    int start = window.getStartPosition();
    out.writeString(window.getName());
    out.writeInt(columns);
    out.writeInt(start);
    out.writeInt(rows);
    for (int row = start; row < start + rows; row++) {
      for (int column = 0; column < columns; column++) {
        int type = window.getType(row, column);
        out.writeInt(type);
        switch (type) {
          case Cursor.FIELD_TYPE_INTEGER -> out.writeLong(window.getLong(row, column));
          case Cursor.FIELD_TYPE_FLOAT -> out.writeDouble(window.getDouble(row, column));
          case Cursor.FIELD_TYPE_STRING -> out.writeString(window.getString(row, column));
          case Cursor.FIELD_TYPE_BLOB -> out.writeByteArray(window.getBlob(row, column));
          default -> { }
        }
      }
    }
    // As a device's: the caller gave its window away.
    if ((flags & Parcelable.PARCELABLE_WRITE_RETURN_VALUE) != 0) window.close();
  }

  @Implementation
  protected void __constructor__(Parcel in) {
    Shadow.invokeConstructor(CursorWindow.class, window, ClassParameter.from(String.class, in.readString()),
        ClassParameter.from(long.class, SIZE));
    window.setNumColumns(in.readInt());
    int start = in.readInt();
    window.setStartPosition(start);
    int rows = in.readInt();
    for (int row = start; row < start + rows; row++) {
      window.allocRow();
      for (int column = 0; column < columns; column++) {
        switch (in.readInt()) {
          case Cursor.FIELD_TYPE_INTEGER -> window.putLong(in.readLong(), row, column);
          case Cursor.FIELD_TYPE_FLOAT -> window.putDouble(in.readDouble(), row, column);
          case Cursor.FIELD_TYPE_STRING -> window.putString(in.readString(), row, column);
          case Cursor.FIELD_TYPE_BLOB -> window.putBlob(in.createByteArray(), row, column);
          default -> window.putNull(row, column);
        }
      }
    }
  }
}
