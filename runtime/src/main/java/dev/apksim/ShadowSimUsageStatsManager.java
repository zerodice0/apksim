package dev.apksim;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.pm.PackageManager;
import java.util.ArrayDeque;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowUsageStatsManager;

/**
 * What a running instance's UsageStatsManager heard: the app's activities resumed, paused and stopped, its started
 * services entering and leaving the foreground, and the screen and the lock screen under `lock`. Noted as they happen
 * (the newest {@value #KEPT}) and handed to Robolectric's store when the app asks, so that an app that never asks pays
 * nothing. A test run notes nothing: its events are those the test adds. As on a device, a running instance's
 * queryEvents has them only for an app with usage access (PACKAGE_USAGE_STATS granted: `permission grant`);
 * queryEventsForSelf needs none.
 */
@Implements(value = UsageStatsManager.class, isInAndroidSdk = false)
public class ShadowSimUsageStatsManager extends ShadowUsageStatsManager {
  private static final int KEPT = 1000;

  private record Noted(int type, String className, long time) {}

  private static final ArrayDeque<Noted> noted = new ArrayDeque<>();

  @RealObject private UsageStatsManager manager;

  /** One event of the app's, or ({@code className} null) of the system's: the screen, the lock screen. */
  static void record(int type, String className) {
    synchronized (noted) {
      if (noted.size() == KEPT) noted.removeFirst();
      noted.addLast(new Noted(type, className, SimClock.currentTimeMillis()));
    }
  }

  private void deliver() {
    ShadowUsageStatsManager store = Shadow.extract(manager);
    synchronized (noted) {
      for (Noted n; (n = noted.pollFirst()) != null; ) {
        EventBuilder event = EventBuilder.buildEvent().setTimeStamp(n.time()).setEventType(n.type())
            .setPackage(n.className() == null ? "android" : RuntimeEnvironment.getApplication().getPackageName());
        if (n.className() != null) event.setClass(n.className());
        store.addEvent(event.build());
      }
    }
  }

  private static boolean access() {
    return TestActivities.testRun() || RuntimeEnvironment.getApplication()
        .checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED;
  }

  @Implementation
  @Override
  protected UsageEvents queryEvents(long begin, long end) {
    if (!access()) return super.queryEvents(Long.MAX_VALUE, Long.MAX_VALUE);  // none
    deliver();
    return super.queryEvents(begin, end);
  }

  @Implementation(minSdk = 35)
  @Override
  protected UsageEvents queryEvents(
      @org.robolectric.annotation.ClassName("android.app.usage.UsageEventsQuery") Object query) {
    if (!access()) return super.queryEvents(Long.MAX_VALUE, Long.MAX_VALUE);
    deliver();
    return super.queryEvents(query);
  }

  @Implementation(minSdk = 28)
  @Override
  protected UsageEvents queryEventsForSelf(long begin, long end) {
    deliver();
    return super.queryEventsForSelf(begin, end);
  }
}
