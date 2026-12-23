package dev.apksim.gms.location;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import dev.apksim.SimClock;
import dev.apksim.gms.Gms;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The Sleep API (ActivityRecognitionClient.requestSleepSegmentUpdates): nothing is detected, `gms sleep` makes the
 * events, on the app's clock, and each request gets those of the kind it asked for. Registrations are in memory only.
 * Everything runs on the main looper.
 */
final class Sleep {
  /** SleepSegmentRequest's requested data types; 0 is both. */
  private static final int SEGMENTS = 1;
  private static final int CLASSIFICATIONS = 2;
  private static final String SEGMENT_EXTRA = "com.google.android.location.internal.EXTRA_SLEEP_SEGMENT_RESULT";
  private static final String CLASSIFY_EXTRA = "com.google.android.location.internal.EXTRA_SLEEP_CLASSIFY_RESULT";

  private final Gms gms;
  private final Map<PendingIntent, Integer> requests = new LinkedHashMap<>();

  private Sleep(Gms gms) {
    this.gms = gms;
    gms.onClose(requests::clear);
  }

  static Sleep of(Gms gms) {
    return gms.state(Sleep.class, () -> new Sleep(gms));
  }

  String status() {
    return "sleep " + requests.size() + " requests";
  }

  void request(PendingIntent intent, int data, IBinder status) {
    requests.put(intent, data);
    log("updates requested");
    Wire.statusCallback(gms, status, Wire.Status.SUCCESS);
  }

  void remove(PendingIntent intent, IBinder status) {
    requests.remove(intent);
    log("updates removed");
    Wire.statusCallback(gms, status, Wire.Status.SUCCESS);
  }

  void classify(int confidence, int motion, int light) {
    int seconds = (int) (SimClock.currentTimeMillis() / 1000);
    send(CLASSIFICATIONS, CLASSIFY_EXTRA,
        Parcels.bytes(p -> Parcels.writeSleepClassify(p, seconds, confidence, motion, light)));
  }

  /** A segment of {@code minutes} that ends now. */
  void segment(int minutes, int status) {
    long end = SimClock.currentTimeMillis();
    send(SEGMENTS, SEGMENT_EXTRA,
        Parcels.bytes(p -> Parcels.writeSleepSegment(p, end - minutes * 60_000L, end, status)));
  }

  private void send(int kind, String extra, byte[] event) {
    for (Map.Entry<PendingIntent, Integer> each : new ArrayList<>(requests.entrySet())) {
      if (each.getValue() != 0 && each.getValue() != kind) continue;
      ArrayList<byte[]> events = new ArrayList<>(1);
      events.add(event);
      try {
        each.getKey().send(gms.app(), 0, new Intent().putExtra(extra, events));
      } catch (PendingIntent.CanceledException e) {
        requests.remove(each.getKey());
        log("a cancelled PendingIntent was dropped");
      }
    }
  }

  private void log(String what) {
    gms.log("sleep", what);
  }
}
