package dev.apksim.surface;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.hardware.HardwareBuffer;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowHardwareBuffer;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/**
 * HardwareBuffer on Robolectric's, which keeps a size, a format and a usage and nothing else: closing one also lets go of
 * the AHardwareBuffer native code made of it ({@link HardwareBuffers}, native/nativewindow.c), and the two natives its
 * allocation registry asks for, which Robolectric leaves out, answer as a buffer with no native memory of its own would.
 */
@Implements(value = HardwareBuffer.class, minSdk = 26, isInAndroidSdk = false)
public class ShadowSimHardwareBuffer extends ShadowHardwareBuffer {
  @RealObject private HardwareBuffer real;

  /** Only a buffer that native code (or an Image) tied an AHardwareBuffer to has anything to let go of. */
  @Implementation
  protected void close() {
    if (!real.isClosed() && dev.apksim.WindowLayers.nativeWindows()) {
      HardwareBuffers.closing(real, (long) ReflectionHelpers.getField(real, "mNativeObject"));
    }
    reflector(HardwareBufferReflector.class, real).close();
  }

  @Implementation
  protected static long nGetNativeFinalizer() {
    return 0;
  }

  @Implementation
  protected static long nEstimateSize(long nativeObject) {
    return 0;
  }

  @ForType(HardwareBuffer.class)
  interface HardwareBufferReflector {
    @Direct
    void close();
  }
}
