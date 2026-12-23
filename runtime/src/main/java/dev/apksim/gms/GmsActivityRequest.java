package dev.apksim.gms;

public interface GmsActivityRequest {
  Gms gms();

  /** The activity that started the screen. */
  android.app.Activity requester();

  /** The intent the app started. */
  android.content.Intent intent();

  /** The result the requester's onActivityResult gets, on the main thread after this returns. Once; later calls are ignored. */
  void finish(int resultCode, android.content.Intent data);
}
