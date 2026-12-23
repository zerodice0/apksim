package dev.apksim;

import android.os.Looper;
import android.os.SystemClock;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ApksimClock;

/**
 * --play-services real, running instances: a main thread that spins on SystemClock.uptimeMillis until it ticks gets a
 * tick. Google Play services does (`long t = uptimeMillis(); while (uptimeMillis() == t) {}` in a service's
 * constructor), and apksim's clock moves only with Host's loop, which that thread is. A device's clock ticks on its own.
 * After {@link #SPINS} reads with no tick the clock moves 1 ms, which Host counts as given, as for a main-thread sleep
 * ({@link ShadowRealSleep}). Registered in place of it only then: every other run keeps a clock that no read moves.
 */
@Implements(SystemClock.class)
public class ShadowGmsClock extends ShadowRealSleep {
  private static final int SPINS = 10_000;
  private static long last = -1;
  private static int same;

  @Implementation
  protected static long uptimeMillis() {
    long now = ApksimClock.uptimeNanos() / 1_000_000L;
    Looper main = Looper.getMainLooper();
    if (main != null && main.isCurrentThread()) {
      if (now != last) {
        last = now;
        same = 0;
      } else if (++same >= SPINS) {
        same = 0;
        sleep(1);
        now = ApksimClock.uptimeNanos() / 1_000_000L;
        last = now;
      }
    }
    return now;
  }
}
