package dev.apksim.gmsfixture;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.tasks.Task;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Assert;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Two tests in one process use the client libraries' location connection, which outlives a test (they keep it in a
 * static). The second test's calls have to be answered too. Needs a location permission.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class LocationTwiceTest {
  @Test
  public void first() throws Exception {
    use("first");
  }

  @Test
  public void second() throws Exception {
    use("second");
  }

  private static void use(String test) throws Exception {
    Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    FusedLocationProviderClient client = LocationServices.getFusedLocationProviderClient(context);
    await(client.getLastLocation());
    // Left registered: the next test must not inherit it.
    PendingIntent intent = PendingIntent.getBroadcast(context, 2,
        new Intent("dev.apksim.gmsfixture.TEST_LOCATION").setPackage(context.getPackageName()),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    await(client.requestLocationUpdates(new LocationRequest.Builder(1000).build(), intent));
    // A geofence of this test's own ID: the second test's would be the second one, had the first one's stayed.
    GeofencingRequest fence = new GeofencingRequest.Builder()
        .addGeofence(new Geofence.Builder()
            .setRequestId(test)
            .setCircularRegion(37.5665, 126.9780, 200)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
            .build())
        .build();
    await(LocationServices.getGeofencingClient(context).addGeofences(fence, PendingIntent.getBroadcast(context, 3,
        new Intent("dev.apksim.gmsfixture.TEST_FENCE").setPackage(context.getPackageName()),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)));
    Log.i("gms-fixture", "location.test " + test + " answered");
  }

  /** A latch, not Tasks.await: it also waits where the test body is the main thread (apksim's test runs). */
  private static void await(Task<?> task) throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    task.addOnCompleteListener(t -> done.countDown());
    Assert.assertTrue("the task never completed", done.await(20, TimeUnit.SECONDS));
    Assert.assertTrue("the task failed: " + task.getException(), task.isSuccessful());
  }
}
