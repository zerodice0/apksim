package dev.apksim.gmsfixture;

import android.content.Context;
import android.net.Uri;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.wearable.Asset;
import com.google.android.gms.wearable.ChannelClient;
import com.google.android.gms.wearable.DataItem;
import com.google.android.gms.wearable.DataItemBuffer;
import com.google.android.gms.wearable.DataMapItem;
import com.google.android.gms.wearable.MessageClient;
import com.google.android.gms.wearable.PutDataMapRequest;
import com.google.android.gms.wearable.Wearable;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.Assert;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * The Data Layer under --instrument: each test starts without a watch, connects `gms wear`'s, and gets the watch's
 * messages, data items and channel; the second finds nothing of the first. A test runs on the main thread, which a
 * sleep lets answer.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class WearTest {
  private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

  private static <T> T await(Task<T> task) throws Exception {
    for (int i = 0; i < 600 && !task.isComplete(); i++) Thread.sleep(50);
    Assert.assertTrue("no answer", task.isComplete());
    return task.getResult(Exception.class);
  }

  private static <T> T next(Queue<T> queue) throws InterruptedException {
    for (int i = 0; i < 600 && queue.isEmpty(); i++) Thread.sleep(50);
    return queue.poll();
  }

  @Test
  public void first() throws Exception {
    Assert.assertEquals(0, await(Wearable.getNodeClient(context).getConnectedNodes()).size());
    PlayScreensTest.gms("wear connect Test Watch");
    var nodes = await(Wearable.getNodeClient(context).getConnectedNodes());
    Assert.assertEquals("Test Watch", nodes.get(0).getDisplayName());

    Queue<String> got = new ConcurrentLinkedQueue<>();
    MessageClient.OnMessageReceivedListener listener =
        message -> got.add(message.getPath() + " " + WearText.text(message.getData()));
    await(Wearable.getMessageClient(context).addListener(listener));
    PlayScreensTest.gms("wear message /test from the watch");
    Assert.assertEquals("/test from the watch", next(got));

    PutDataMapRequest request = PutDataMapRequest.create("/test");
    request.getDataMap().putInt("n", 1);
    request.getDataMap().putAsset("a", Asset.createFromBytes("asset".getBytes(StandardCharsets.UTF_8)));
    DataItem put = await(Wearable.getDataClient(context).putDataItem(request.asPutDataRequest()));
    PlayScreensTest.gms("wear put /from-watch {\"n\":2}");
    DataItemBuffer items = await(Wearable.getDataClient(context).getDataItems());
    try {
      Assert.assertEquals(2, items.getCount());
    } finally {
      items.release();
    }
    DataItem read = await(Wearable.getDataClient(context).getDataItem(put.getUri()));
    Asset asset = DataMapItem.fromDataItem(read).getDataMap().getAsset("a");
    try (InputStream in = await(Wearable.getDataClient(context).getFdForAsset(asset)).getInputStream()) {
      Assert.assertEquals("asset", WearText.text(in.readAllBytes()));
    }

    ChannelClient channels = Wearable.getChannelClient(context);
    Queue<ChannelClient.Channel> opened = new ConcurrentLinkedQueue<>();
    await(channels.registerChannelCallback(new ChannelClient.ChannelCallback() {
      @Override
      public void onChannelOpened(ChannelClient.Channel channel) {
        opened.add(channel);
      }
    }));
    PlayScreensTest.gms("wear channel open /stream");
    ChannelClient.Channel channel = next(opened);
    Assert.assertNotNull(channel);
    try (InputStream in = await(channels.getInputStream(channel))) {
      PlayScreensTest.gms("wear channel send ch1 streamed");
      PlayScreensTest.gms("wear channel end ch1");
      Assert.assertEquals("streamed", WearText.text(in.readAllBytes()));
    }
  }

  @Test
  public void second() throws Exception {
    Assert.assertEquals(0, await(Wearable.getNodeClient(context).getConnectedNodes()).size());
    DataItemBuffer items = await(Wearable.getDataClient(context).getDataItems(new Uri.Builder().scheme("wear").build(),
        com.google.android.gms.wearable.DataClient.FILTER_PREFIX));
    try {
      Assert.assertEquals("a test run keeps nothing between tests", 0, items.getCount());
    } finally {
      items.release();
    }
    Assert.assertNotNull(await(Wearable.getNodeClient(context).getLocalNode()).getId());
  }
}
