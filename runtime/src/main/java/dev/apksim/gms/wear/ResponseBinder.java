package dev.apksim.gms.wear;

import android.os.Parcel;
import dev.apksim.gms.GmsBinder;

/** IRpcResponseCallback: the app's answer to a request of the watch (1: success, bytes), kept with what it received. */
final class ResponseBinder extends GmsBinder {
  private final WearState state;
  private final int id;
  private final String path;

  ResponseBinder(WearState state, int id, String path) {
    super("com.google.android.gms.wearable.internal.IRpcResponseCallback");
    this.state = state;
    this.id = id;
    this.path = path;
  }

  @Override
  protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
    if (code != 1) return false;
    boolean success = data.readInt() != 0;
    state.answered(id, path, success, data.createByteArray());
    if (!oneway) reply.writeNoException();
    return true;
  }
}
