package dev.apksim.gms.fcm;

import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.GmsGate;
import dev.apksim.gms.Feature;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;

/**
 * ICloudMessagingService (play-services-cloud-messaging 17.4.0, read with javap): a broker service, serviceId 457,
 * firebase-messaging 25.1's registration by installation ID, which only an app whose manifest sets
 * {@code firebase_messaging_installation_id_enabled} takes, and only with Play services 26.12.00 or later. Every other
 * token request goes through {@link IidService}'s Messenger. Answered with {@code --fcm local}; with
 * {@code --fcm real} Play services reports an older version (GmsPackages), so the library keeps to the Messenger.
 */
public final class CloudMessagingService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.cloudmessaging.internal.ICloudMessagingService";
  private static final String REGISTER_CALLBACK = "com.google.android.gms.cloudmessaging.internal.IRegisterCallback";
  /** CommonStatusCodes.ERROR. */
  private static final int ERROR = 13;

  @Override
  public Feature[] features() {
    return new Feature[] {new Feature("register", 1), new Feature("unregister", 1)};
  }

  @Override
  public IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        if (code != 1 && code != 2) return false;
        IBinder callback = data.readStrongBinder();
        if (code == 1) {
          register(gms, callback, data.readInt() == 0 ? null : request(data));
        } else {  // unregister(IStatusCallback, UnregisterRequest, ApiMetadata)
          Wire.statusCallback(gms, callback, status());
        }
        if (!oneway) reply.writeNoException();
        return true;
      }
    };
  }

  private static Wire.Status status() {
    return "local".equals(GmsGate.fcm()) ? Wire.Status.SUCCESS
        : new Wire.Status(ERROR, "MISSING_INSTANCEID_SERVICE", null);  // --fcm off
  }

  private record Request(String sender, String installation) {}

  /** RegisterRequest: 1 sender ID, 4 installation ID; the app ID, API key, auth token and version are not read. */
  private static Request request(Parcel p) {
    String sender = null;
    String installation = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int header = SafeParcel.header(p);
      switch (SafeParcel.id(header)) {
        case 1 -> sender = SafeParcel.readString(p, header);
        case 4 -> installation = SafeParcel.readString(p, header);
        default -> SafeParcel.skip(p, header);
      }
    }
    return new Request(sender, installation);
  }

  /**
   * IRegisterCallback.onResult (code 1): a Status and the registration's name, which the library requires to end in
   * the installation ID, its token from then on.
   */
  private static void register(Gms gms, IBinder callback, Request request) {
    Wire.Status status = status();
    String name = status == Wire.Status.SUCCESS && request != null
        ? "projects/" + request.sender() + "/registrations/" + request.installation() : null;
    if (name != null) LocalTokens.of(gms).registered(request.installation());
    gms.reply(() -> {
      Parcel out = Wire.call(REGISTER_CALLBACK);
      out.writeInt(1);
      Wire.writeStatus(out, status);
      out.writeString(name);
      out.writeInt(0);  // ApiMetadata
      Wire.send(callback, 1, out);
    });
  }
}
