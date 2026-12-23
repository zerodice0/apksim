package dev.apksim.gmsfixture;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.ads.identifier.AdvertisingIdClient;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Assert;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Two tests in one process read the advertising ID with the same clients: the library's static one behind
 * getAdvertisingIdInfo and one kept here in a static. Neither binds again after onServiceDisconnected, and on a device
 * Play services' process outlives a test, so the second test's reads have to be answered; what the first one set with
 * `gms adsid` has to be gone.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class AdIdTwiceTest {
  private static AdvertisingIdClient own;
  private static String id;

  @Test
  public void first() throws Exception {
    id = read().getId();
    PlayScreensTest.gms("adsid limit on");
    Assert.assertTrue("limited", read().isLimitAdTrackingEnabled());
  }

  @Test
  public void second() throws Exception {
    AdvertisingIdClient.Info info = read();
    Assert.assertEquals("a test run's ID is the same in each test", id, info.getId());
    Assert.assertFalse("the last test's limit is gone", info.isLimitAdTrackingEnabled());
  }

  /** Both clients' answer, which has to be the same. They refuse the main thread, which answers their bind. */
  private static AdvertisingIdClient.Info read() throws Exception {
    Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    AtomicReference<Object> result = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    new Thread(() -> {
      try {
        AdvertisingIdClient.Info info = AdvertisingIdClient.getAdvertisingIdInfo(context);
        if (own == null) {
          own = new AdvertisingIdClient(context);
          own.start();
        }
        Assert.assertEquals("both clients get the same ID", info.getId(), own.getInfo().getId());
        result.set(info);
      } catch (Throwable e) {
        result.set(e);
      }
      done.countDown();
    }, "fixture-adsid-test").start();
    Assert.assertTrue("no answer", done.await(20, TimeUnit.SECONDS));
    if (result.get() instanceof Throwable) throw new AssertionError("no advertising ID: " + result.get(), (Throwable) result.get());
    return (AdvertisingIdClient.Info) result.get();
  }
}
