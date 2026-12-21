package dev.apksim.surface;

import android.hardware.HardwareBuffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * HardwareBuffers with pixels. Robolectric's HardwareBuffer is only a size, a format and a usage; here one that an
 * ImageReader's Image hands out holds that Image's pixels, and the same object is what native code reaches through
 * AHardwareBuffer_fromHardwareBuffer (native/nativewindow.c ties the two by the object's native handle). Pixels native
 * code writes into an AHardwareBuffer it turned into a HardwareBuffer (AHardwareBuffer_toHardwareBuffer) are read back
 * the same way, for {@link android.graphics.Bitmap#wrapHardwareBuffer}.
 */
public final class HardwareBuffers {
  private static final int RGBA_8888 = 1, RGBX_8888 = 2;
  /** USAGE_CPU_READ_OFTEN and USAGE_GPU_SAMPLED_IMAGE: what an Image's buffer may be used for. */
  private static final long IMAGE_USAGE = 3L | 1L << 8;

  private HardwareBuffers() {}

  /** A HardwareBuffer holding w x h pixels of R, G, B, A (tightly packed, as an Image plane has them). */
  public static HardwareBuffer create(ByteBuffer rgba, int width, int height) {
    dev.apksim.WindowLayers.nativeWindows(true);  // HardwareBuffer.close now has an AHardwareBuffer to let go of
    HardwareBuffer buffer = HardwareBuffer.create(width, height, RGBA_8888, 1, IMAGE_USAGE);
    ByteBuffer direct = rgba;
    if (!rgba.isDirect()) {
      direct = ByteBuffer.allocateDirect(width * height * 4);
      direct.put(rgba.duplicate().clear()).clear();
    }
    NativeWindows.setHardwareBufferPixels(buffer, direct, width, height);
    return buffer;
  }

  /** A HardwareBuffer is being closed: the AHardwareBuffer of it that native code asked for is let go with it. */
  static void closing(HardwareBuffer buffer, long handle) {
    NativeWindows.closeHardwareBuffer(handle);
  }

  /**
   * The pixels of a HardwareBuffer as ARGB ints (a Bitmap's), or null when it has none to show: a format with no colour
   * (BLOB, depth) or a buffer native code never made or wrote.
   */
  public static int[] argb(HardwareBuffer buffer) {
    // Linux's loader has no native windows, so no buffers of ours: Robolectric's answer, as before.
    if (!dev.apksim.HostOs.MAC || buffer == null || buffer.isClosed()) return null;
    int format = buffer.getFormat();
    if (format != RGBA_8888 && format != RGBX_8888 && format != 3 && format != 4) return null;
    int width = buffer.getWidth(), height = buffer.getHeight();
    ByteBuffer rgba = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
    if (!NativeWindows.getHardwareBufferPixels(buffer, rgba)) return null;
    int[] argb = new int[width * height];
    for (int i = 0; i < argb.length; i++) {
      int p = i * 4;
      argb[i] = (rgba.get(p + 3) & 0xff) << 24 | (rgba.get(p) & 0xff) << 16 | (rgba.get(p + 1) & 0xff) << 8 | rgba.get(p + 2) & 0xff;
    }
    return argb;
  }
}
