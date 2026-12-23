package dev.apksim.gms;

/** A connection refused with a ConnectionResult code, as the client library reads it. */
public final class GmsFailure extends Exception {
  private final int code;

  public GmsFailure(int connectionResultCode, String message) {
    super(message);
    this.code = connectionResultCode;
  }

  public int code() {
    return code;
  }
}
