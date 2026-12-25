package dev.apksim;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ConfigurationInfo;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.util.Size;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivityManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * What a device's ActivityManager knows and Robolectric answers with zeros or nothing: the memory (an app divided
 * availMem by totalMem 0), the GLES version and input devices of getDeviceConfigurationInfo (reqGlEsVersion 0: "OpenGL
 * ES not supported"), the app's task ({@link AppTasks}), and the importance of the app's process (it stayed FOREGROUND
 * for its whole life). Each is worked out in the call; what a test set through ShadowActivityManager wins, except for
 * the process: the list setProcesses fills is not read.
 */
@Implements(ActivityManager.class)
public class ShadowSimActivityManager extends ShadowActivityManager {
  private static final long MB = 1L << 20;
  // A phone sold with 8 GB: what the kernel leaves of it, what the system and other apps use, what the launcher and
  // low-memory killer keep. The host's own memory is not shown: an app on a 64 GB Mac must not pick tablet-sized caches.
  private static final long ADVERTISED = 8192 * MB;
  private static final long TOTAL = 7600 * MB;
  private static final long OTHERS = 3000 * MB;
  private static final long CACHED = 2600 * MB;
  private static final long THRESHOLD = 216 * MB;
  /** What gl/ gives (3.0). */
  static final int GLES_VERSION = 0x00030000;

  @Implementation(minSdk = 34, methodName = "getMemoryInfo")
  @Override
  protected void getMemoryInfoU(ActivityManager.MemoryInfo out) {
    if (ReflectionHelpers.getStaticField(ShadowActivityManager.class, "memoryInfo") != null) {
      super.getMemoryInfoU(out);
      return;
    }
    Runtime r = Runtime.getRuntime();
    long available = Math.max(2 * THRESHOLD, TOTAL - OTHERS - (r.totalMemory() - r.freeMemory()));
    out.advertisedMem = ADVERTISED;
    out.totalMem = TOTAL;
    out.availMem = available;
    out.freeMem = Math.max(THRESHOLD, available - CACHED);  // without what could be reclaimed
    out.threshold = THRESHOLD;
    out.lowMemory = false;
  }

  /** As ActivityTaskManagerService fills it: from the device's configuration, and {@link #GLES_VERSION}. */
  @Implementation
  @Override
  protected ConfigurationInfo getDeviceConfigurationInfo() {
    if (ReflectionHelpers.getField(this, "configurationInfo") != null) return super.getDeviceConfigurationInfo();
    Configuration c = Device.configuration();
    ConfigurationInfo info = new ConfigurationInfo();
    info.reqTouchScreen = c.touchscreen;
    info.reqKeyboardType = c.keyboard;
    info.reqNavigation = c.navigation;
    if (c.navigation == Configuration.NAVIGATION_DPAD || c.navigation == Configuration.NAVIGATION_TRACKBALL) {
      info.reqInputFeatures |= ConfigurationInfo.INPUT_FEATURE_FIVE_WAY_NAV;
    }
    if (c.keyboard != Configuration.KEYBOARD_UNDEFINED && c.keyboard != Configuration.KEYBOARD_NOKEYS) {
      info.reqInputFeatures |= ConfigurationInfo.INPUT_FEATURE_HARD_KEYBOARD;
    }
    info.reqGlEsVersion = GLES_VERSION;
    return info;
  }

  @Implementation
  @Override
  protected List<ActivityManager.AppTask> getAppTasks() {
    List<ActivityManager.AppTask> set = super.getAppTasks();
    return set.isEmpty() ? AppTasks.get() : set;
  }

  /**
   * The app's processes, each with the importance its state has now ({@link ProcessStates}): the main one, and those of
   * components with an android:process that have run. Robolectric's entry (one more for each ActivityManager made)
   * stayed IMPORTANCE_FOREGROUND, so Firebase Messaging took an app sent home to be on screen and posted no notification.
   */
  @Implementation
  @Override
  protected List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() {
    ActivityManager.RunningAppProcessInfo p = new ActivityManager.RunningAppProcessInfo();
    describe(p);
    List<ActivityManager.RunningAppProcessInfo> out = new ArrayList<>(1);
    out.add(p);
    Application app = RuntimeEnvironment.application;
    if (app != null) out.addAll(ProcessStates.others(app, p.processState));
    return out;
  }

  @Implementation
  protected static void getMyMemoryState(ActivityManager.RunningAppProcessInfo out) {
    describe(out);
  }

  /**
   * Apps ask from the first line of their start, before there is an Application to ask: its constructor, and its
   * attachBaseContext before super. So the names and the targetSdk are the bind's, set before the Application is made,
   * and the Application is only looked at, never asked for: getApplication() made another one from inside its
   * constructor.
   */
  private static void describe(ActivityManager.RunningAppProcessInfo p) {
    ApplicationInfo info = ProcessStates.bound();
    p.processName = info.processName != null ? info.processName : info.packageName;
    p.pid = android.os.Process.myPid();
    p.uid = android.os.Process.myUid();
    p.pkgList = new String[] {info.packageName};
    Application app = RuntimeEnvironment.application;
    p.processState = app == null ? ActivityManager.PROCESS_STATE_TOP : ProcessStates.main(app);
    p.importance = ActivityManager.RunningAppProcessInfo.procStateToImportanceForTargetSdk(p.processState, info.targetSdkVersion);
    p.lastTrimLevel = ProcessStates.trimLevel;
  }

  /**
   * The state of the app's uid, and of its package: its most important process's. Other uids and packages, and an
   * importance a test set through ShadowActivityManager, are Robolectric's.
   */
  @Implementation
  @Override
  protected int getUidImportance(int uid) {
    Application app = RuntimeEnvironment.application;
    android.util.SparseIntArray set = ReflectionHelpers.getStaticField(ShadowActivityManager.class, "uidImportances");
    if (app == null || uid != android.os.Process.myUid() && uid != app.getApplicationInfo().uid || set.indexOfKey(uid) >= 0) {
      return super.getUidImportance(uid);
    }
    return ActivityManager.RunningAppProcessInfo.procStateToImportanceForTargetSdk(ProcessStates.uid(app),
        app.getApplicationInfo().targetSdkVersion);
  }

  @Implementation
  @Override
  protected int getPackageImportance(String packageName) {
    Application app = RuntimeEnvironment.application;
    if (app == null || !app.getPackageName().equals(packageName)) return super.getPackageImportance(packageName);
    return getUidImportance(app.getApplicationInfo().uid);
  }

  /** The app's running services; those a test set through ShadowActivityManager instead, if it set any. */
  @Implementation
  @Override
  protected List<ActivityManager.RunningServiceInfo> getRunningServices(int max) {
    List<ActivityManager.RunningServiceInfo> set = super.getRunningServices(max);
    Application app = RuntimeEnvironment.application;
    return !set.isEmpty() || app == null ? set : ProcessStates.services(app, max);
  }

  /** The system's own dimensions for it (192 dp square on a phone). */
  @Implementation
  protected Size getAppTaskThumbnailSize() {
    Resources r = Resources.getSystem();
    return new Size(r.getDimensionPixelSize(com.android.internal.R.dimen.thumbnail_width),
        r.getDimensionPixelSize(com.android.internal.R.dimen.thumbnail_height));
  }

  /** There are no Recents to add an entry to: -1, the documented "the add failed". */
  @Implementation
  protected int addAppTask(Activity activity, Intent intent, ActivityManager.TaskDescription description, Bitmap thumbnail) {
    return -1;
  }
}
