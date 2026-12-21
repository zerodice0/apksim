package dev.apksim.surface;

import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNativeBitmap;

/**
 * Bitmap.wrapHardwareBuffer over the HardwareBuffers this runtime fills ({@link HardwareBuffers}): an Image's, and the
 * one native code made from an AHardwareBuffer it wrote (AHardwareBuffer_toHardwareBuffer). Robolectric's native Bitmap
 * wraps only a real AHardwareBuffer and answers null for these, whose pixels live in native/nativewindow.c. The Bitmap
 * made here is an ARGB_8888 copy of them, which draws as a hardware Bitmap does (its config is not HARDWARE, and later
 * writes to the buffer are not seen). Every other Bitmap call is Robolectric's, unchanged.
 */
@Implements(value = Bitmap.class, minSdk = 26, isInAndroidSdk = false, callNativeMethodsByDefault = true)
public class ShadowSimBitmap extends ShadowNativeBitmap {
  @Implementation(minSdk = 29)
  protected static Bitmap nativeWrapHardwareBufferBitmap(HardwareBuffer buffer, long colorSpacePtr) {
    int[] argb = HardwareBuffers.argb(buffer);
    if (argb == null) return ShadowNativeBitmap.nativeWrapHardwareBufferBitmap(buffer, colorSpacePtr);
    return Bitmap.createBitmap(argb, buffer.getWidth(), buffer.getHeight(), Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, false);
  }
}
