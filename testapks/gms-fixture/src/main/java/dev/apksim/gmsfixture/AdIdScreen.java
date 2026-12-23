package dev.apksim.gmsfixture;

import android.content.Context;
import com.google.android.gms.ads.identifier.AdvertisingIdClient;
import java.util.concurrent.TimeUnit;

/**
 * The advertising ID, both ways an app reads it: play-services-ads-identifier's client of Play services, and
 * androidx.ads.identifier's client of a separate provider. Both block, so they run off the main thread.
 */
final class AdIdScreen extends Screen {
  AdIdScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("Advertising ID", this::read);
    read();
  }

  private void read() {
    Context context = activity.getApplicationContext();
    new Thread(() -> {
      try {
        AdvertisingIdClient.Info info = AdvertisingIdClient.getAdvertisingIdInfo(context);
        Report.line("adsid.info", "ok id=" + info.getId() + " limit=" + info.isLimitAdTrackingEnabled());
        Report.line("adsid.debug", "ok fake=" + AdvertisingIdClient.getIsAdIdFakeForDebugLogging(context));
      } catch (Exception e) {
        Report.failure("adsid.info", e);
      }
      try {
        boolean available = androidx.ads.identifier.AdvertisingIdClient.isAdvertisingIdProviderAvailable(context);
        Report.line("adsid.androidx.available", String.valueOf(available));
        androidx.ads.identifier.AdvertisingIdInfo info =
            androidx.ads.identifier.AdvertisingIdClient.getAdvertisingIdInfo(context).get(30, TimeUnit.SECONDS);
        Report.line("adsid.androidx", "ok id=" + info.getId() + " limit=" + info.isLimitAdTrackingEnabled());
      } catch (Exception e) {
        Report.failure("adsid.androidx", e);
      }
    }, "fixture-adsid").start();
  }
}
