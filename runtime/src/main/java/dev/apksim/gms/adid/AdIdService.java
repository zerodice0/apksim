package dev.apksim.gms.adid;

import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;

/**
 * IAdvertisingIdService as com.google.android.gms:play-services-ads-identifier 18.3.0's proxy calls it: a direct
 * service, each call two-way. androidx.ads.identifier asks another action (androidx.ads.identifier.provider.GET_AD_ID),
 * which Play services does not serve, so it is not answered here either.
 */
public final class AdIdService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.ads.identifier.internal.IAdvertisingIdService";

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        AdvertisingId id = AdvertisingId.of(gms);
        switch (code) {
          case 1 -> {  // getId
            String given = id.given();
            reply.writeNoException();
            reply.writeString(given);
          }
          case 2 -> {  // isLimitAdTrackingEnabled, with a default the client passes
            boolean limit = id.limit();
            reply.writeNoException();
            reply.writeInt(limit ? 1 : 0);
          }
          case 6 -> {  // isAdIdFakeForDebugLogging
            reply.writeNoException();
            reply.writeInt(0);
          }
          default -> {
            return false;
          }
        }
        return true;
      }
    };
  }
}
