package dev.apksim;

import java.io.FileDescriptor;
import java.lang.reflect.Field;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * --play-services real: ParcelFileDescriptor.detachFd (Cronet tags its sockets through an adopted descriptor) asks
 * libcore's FileDescriptor for its owner (getOwnerId$), which OpenJDK's lacks: the number alone, unowned.
 */
@Implements(className = "libcore.io.IoUtils", isInAndroidSdk = false)
public class ShadowRealGmsIoUtils extends org.robolectric.shadows.ShadowIoUtils {
  private static final Field FD;

  static {
    try {
      FD = FileDescriptor.class.getDeclaredField("fd");
      FD.setAccessible(true);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @Implementation
  protected static int acquireRawFd(FileDescriptor fd) throws IllegalAccessException {
    return FD.getInt(fd);
  }
}
