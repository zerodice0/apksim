package dev.apksim.gms.analytics;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.gms.GmsBinder;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;
import dev.apksim.gms.SafeParcel;
import java.util.List;

/**
 * IMeasurementService as Firebase Analytics' library calls it (play-services-measurement-impl 23.0.0, read with javap):
 * a broker service, serviceId 93, every call two-way. The app's own measurement code collects the events and hands each
 * to Play services; what is kept of them is {@link Analytics}'s. Nothing is sent anywhere.
 */
public final class MeasurementService implements GmsService {
  private static final String DESCRIPTOR = "com.google.android.gms.measurement.internal.IMeasurementService";

  @Override
  public IBinder connect(GmsCall call) {
    Analytics analytics = Analytics.of(call.gms());
    return new GmsBinder(DESCRIPTOR) {
      @Override
      protected boolean call(int code, Parcel data, Parcel reply, boolean oneway) {
        switch (code) {
          case 1 -> {  // logEvent(EventParcel, AppMetadata)
            Analytics.Event event = object(data, MeasurementService::event);
            analytics.seen(object(data, MeasurementService::metadata));
            analytics.log(event);
          }
          case 2 -> {  // setUserProperty(UserAttributeParcel, AppMetadata)
            Analytics.Property property = object(data, MeasurementService::property);
            analytics.seen(object(data, MeasurementService::metadata));
            analytics.set(property);
          }
          // appLaunched, measurementEnabled changed, consent sent, app backgrounded: AppMetadata alone.
          case 4, 6, 20, 25, 26, 27 -> analytics.seen(object(data, MeasurementService::metadata));
          case 5, 9 -> {  // logEventAndBundle(EventParcel, packageName[, ...]); 9 asks for the bundle
            analytics.log(object(data, MeasurementService::event));
          }
          case 7 -> {  // getAllUserProperties(AppMetadata, includeInternal)
            analytics.seen(object(data, MeasurementService::metadata));
            list(reply, analytics.properties("", data.readInt() != 0));
            return true;
          }
          case 10 -> {  // setCurrentScreen: its screen_view comes as an event
          }
          case 11 -> {  // getAppInstanceId(AppMetadata)
            analytics.seen(object(data, MeasurementService::metadata));
            reply.writeNoException();
            reply.writeString(analytics.instanceId());
            return true;
          }
          case 12, 13 -> analytics.note("a conditional user property was set; conditions are not simulated");
          case 14 -> {  // getUserProperties(origin, namePrefix, includeInternal, AppMetadata)
            data.readString();
            String prefix = data.readString();
            list(reply, analytics.properties(prefix, data.readInt() != 0));
            return true;
          }
          case 15, 16, 17, 24 -> {  // properties of another app, conditional properties, trigger URIs: none
            reply.writeNoException();
            reply.writeInt(0);
            return true;
          }
          case 18 -> {  // resetAnalyticsData(AppMetadata)
            analytics.seen(object(data, MeasurementService::metadata));
            analytics.reset();
          }
          case 19 -> {  // setDefaultEventParameters(Bundle, AppMetadata)
            Bundle defaults = data.readInt() == 0 ? null : data.readBundle();
            analytics.seen(object(data, MeasurementService::metadata));
            analytics.defaults(defaults);
          }
          case 21 -> {  // getConsentSettings: none of its own
            reply.writeNoException();
            reply.writeInt(0);
            return true;
          }
          case 29, 30, 31 -> {  // server-side tagging's uploads and trigger URIs, with callbacks: nothing to upload
          }
          default -> {
            return false;
          }
        }
        reply.writeNoException();
        if (code == 9) reply.writeByteArray(null);
        return true;
      }
    };
  }

  /** A generated argument: writeInt(1) then the object, or writeInt(0). */
  private static <T> T object(Parcel data, SafeParcel.Reader<T> reader) {
    return data.readInt() == 0 ? null : reader.read(data);
  }

  /** zzbg: 2 name, 3 parameters (an object whose field 2 is the Bundle), 4 origin, 5 timestamp. */
  private static Analytics.Event event(Parcel p) {
    String name = null;
    String origin = null;
    Bundle params = null;
    long time = 0;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int header = SafeParcel.header(p);
      switch (SafeParcel.id(header)) {
        case 2 -> name = SafeParcel.readString(p, header);
        case 3 -> params = SafeParcel.readObject(p, header, MeasurementService::params);
        case 4 -> origin = SafeParcel.readString(p, header);
        case 5 -> time = SafeParcel.readLong(p, header);
        default -> SafeParcel.skip(p, header);
      }
    }
    return new Analytics.Event(name, origin, params, time);
  }

  private static Bundle params(Parcel p) {
    Bundle params = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int header = SafeParcel.header(p);
      if (SafeParcel.id(header) == 2) params = SafeParcel.readBundle(p, header);
      else SafeParcel.skip(p, header);
    }
    return params;
  }

  /** zzpl: 2 name, 4 long, 6 string, 7 origin, 8 double; no value removes the property. */
  private static Analytics.Property property(Parcel p) {
    String name = null;
    String origin = null;
    Object value = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int header = SafeParcel.header(p);
      switch (SafeParcel.id(header)) {
        case 2 -> name = SafeParcel.readString(p, header);
        case 4 -> {  // a Long object: empty when there is none
          Long number = SafeParcel.readLongObject(p, header);
          if (number != null) value = number;
        }
        case 6 -> {
          String text = SafeParcel.readString(p, header);
          if (text != null) value = text;
        }
        case 7 -> origin = SafeParcel.readString(p, header);
        case 8 -> {
          Double number = SafeParcel.readDoubleObject(p, header);
          if (number != null) value = number;
        }
        default -> SafeParcel.skip(p, header);
      }
    }
    return new Analytics.Property(name, value, origin);
  }

  /** zzr (AppMetadata): 9 measurement enabled, 25 the storage consent string, 31 the DMA consent string. */
  private static Analytics.Metadata metadata(Parcel p) {
    boolean enabled = true;
    String consent = null;
    String dma = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int header = SafeParcel.header(p);
      switch (SafeParcel.id(header)) {
        case 9 -> enabled = SafeParcel.readBoolean(p, header);
        case 25 -> consent = SafeParcel.readString(p, header);
        case 31 -> dma = SafeParcel.readString(p, header);
        default -> SafeParcel.skip(p, header);
      }
    }
    return new Analytics.Metadata(enabled, consent, dma);
  }

  private static void list(Parcel reply, List<Analytics.Property> properties) {
    reply.writeNoException();
    reply.writeInt(properties.size());
    for (Analytics.Property property : properties) {
      reply.writeInt(1);
      int start = SafeParcel.beginWrite(reply);
      SafeParcel.writeInt(reply, 1, 2);  // the object's version
      SafeParcel.writeString(reply, 2, property.name());
      if (property.value() instanceof Long number) SafeParcel.writeLongObject(reply, 4, number);
      if (property.value() instanceof String text) SafeParcel.writeString(reply, 6, text);
      SafeParcel.writeString(reply, 7, property.origin());
      if (property.value() instanceof Double number) SafeParcel.writeDoubleObject(reply, 8, number);
      SafeParcel.endWrite(reply, start);
    }
  }
}
