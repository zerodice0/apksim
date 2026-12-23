package dev.apksim.gmsfixture;

import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Assert;
import org.junit.Test;

/** Fails when the run asks (-e fail yes): a check then reads what apksim's failure bundle holds. */
public class FailOnRequestTest {
  @Test
  public void failsWhenAsked() {
    Assert.assertNull("asked to fail", InstrumentationRegistry.getArguments().getString("fail"));
  }
}
