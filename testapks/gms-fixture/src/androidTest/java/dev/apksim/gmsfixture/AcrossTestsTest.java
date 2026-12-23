package dev.apksim.gmsfixture;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.tasks.Task;
import com.google.android.play.core.integrity.IntegrityManager;
import com.google.android.play.core.integrity.IntegrityManagerFactory;
import com.google.android.play.core.integrity.IntegrityTokenRequest;
import com.google.android.play.core.integrity.IntegrityTokenResponse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Assert;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * Requests a test leaves under way, with one client kept for the process as an app keeps it: the next test's Application
 * replaces the stand-in, and each request still comes to an end. For apksim with --play-services sim; the tests run in
 * order of their names.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class AcrossTestsTest {
  private static IntegrityManager classic;
  private static Task<IntegrityTokenResponse> unconnected, unanswered;

  /** Ends before the connection's callback has run: the reset between tests empties the main queue it waits in. */
  @Test
  public void a_leavesARequestBeingConnected() throws Exception {
    classic = IntegrityManagerFactory.create(ApplicationProvider.<Context>getApplicationContext());
    unconnected = request();
    TimeUnit.MILLISECONDS.sleep(500);  // the library's thread binds; unlike Thread.sleep, the main queue is not run
    Assert.assertFalse("done already: " + outcome(unconnected), unconnected.isComplete());
  }

  /** Leaves a request the stand-in has read, its answer waiting behind a listener that holds the stand-in's thread. */
  @Test
  public void b_leavesARequestBeingAnswered() throws Exception {
    await(unconnected);
    Assert.assertTrue("the request left connecting: " + unconnected.getException(), unconnected.isSuccessful());
    CountDownLatch held = new CountDownLatch(1);
    request().addOnCompleteListener(Runnable::run, done -> {  // on the thread the answer came on
      held.countDown();
      try {
        TimeUnit.SECONDS.sleep(60);
      } catch (InterruptedException e) {
        // the next Application's stand-in ends it
      }
    });
    Assert.assertTrue("the stand-in's thread is held", held.await(10, TimeUnit.SECONDS));
    unanswered = request();
    Thread.sleep(500);  // runs the main queue: the request is sent, and cannot be answered
    Assert.assertFalse("done already: " + outcome(unanswered), unanswered.isComplete());
  }

  /** As a device whose Play Store died: the library fails what it waited on, and the next request connects again. */
  @Test
  public void c_bothCameToAnEnd() throws Exception {
    await(unanswered);
    Assert.assertFalse(unanswered.isSuccessful());
    Assert.assertTrue(String.valueOf(unanswered.getException()),
        String.valueOf(unanswered.getException()).contains("Binder has died"));
    Task<IntegrityTokenResponse> again = request();
    await(again);
    Assert.assertTrue("a new request: " + again.getException(), again.isSuccessful());
  }

  private static String outcome(Task<?> task) {
    return !task.isComplete() ? "not done" : task.isSuccessful() ? "succeeded" : String.valueOf(task.getException());
  }

  private static Task<IntegrityTokenResponse> request() {
    return classic.requestIntegrityToken(IntegrityTokenRequest.builder()
        .setNonce("YWNyb3NzLXRlc3RzLWludGVncml0eS1ub25jZQ==")
        .setCloudProjectNumber(1L)
        .build());
  }

  /** Runs the main queue, where the library's callbacks land, until the task is done: at most 10 s. */
  private static void await(Task<?> task) throws InterruptedException {
    for (int i = 0; i < 1000 && !task.isComplete(); i++) {
      InstrumentationRegistry.getInstrumentation().waitForIdleSync();
      Thread.sleep(10);
    }
    Assert.assertTrue("the request never ended", task.isComplete());
  }
}
