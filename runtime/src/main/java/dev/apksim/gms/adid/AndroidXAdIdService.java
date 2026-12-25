package dev.apksim.gms.adid;

import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;

/**
 * androidx.ads.identifier.provider.IAdvertisingIdService as ads-identifier 1.0.0-alpha05 calls it, on a device that has
 * a provider (`gms adsid provider on`): a direct service of Play services, answering the same ID and setting as
 * {@link AdIdService}. The binder outlives a test, as that one's does.
 */
public final class AndroidXAdIdService implements GmsService {
  private static final String DESCRIPTOR = "androidx.ads.identifier.provider.IAdvertisingIdService";

  @Override
  public IBinder connect(GmsCall call) {
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean outlivesInstance() {
        return true;
      }

      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        AdvertisingId id = AdvertisingId.of(Gms.current());
        switch (code) {
          case 1 -> {  // getId
            String given = id.given();
            reply.writeNoException();
            reply.writeString(given);
          }
          case 2 -> {  // isLimitAdTrackingEnabled
            boolean limit = id.limit();
            reply.writeNoException();
            reply.writeInt(limit ? 1 : 0);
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
