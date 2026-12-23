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

  /** As ActivityTaskManagerService fills it: from the device's configuration, and the GLES version gl/ gives (3.0). */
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
    info.reqGlEsVersion = 0x00030000;
    return info;
  }

  @Implementation
  @Override
  protected List<ActivityManager.AppTask> getAppTasks() {
    List<ActivityManager.AppTask> set = super.getAppTasks();
    return set.isEmpty() ? AppTasks.get() : set;
  }

  /**
   * The app's one process, with the importance its state has now. Robolectric's entry (one more for each
   * ActivityManager made) stayed IMPORTANCE_FOREGROUND, so Firebase Messaging took an app sent home to be on screen
   * and posted no notification.
   */
  @Implementation
  @Override
  protected List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() {
    ActivityManager.RunningAppProcessInfo p = new ActivityManager.RunningAppProcessInfo();
    describe(p);
    List<ActivityManager.RunningAppProcessInfo> out = new ArrayList<>(1);
    out.add(p);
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
    Object bound = ReflectionHelpers.getField(RuntimeEnvironment.getActivityThread(), "mBoundApplication");
    ApplicationInfo info = ReflectionHelpers.getField(bound, "appInfo");
    p.processName = info.processName != null ? info.processName : info.packageName;
    p.pid = android.os.Process.myPid();
    p.uid = android.os.Process.myUid();
    p.pkgList = new String[] {info.packageName};
    Application app = RuntimeEnvironment.application;
    p.processState = app == null ? ActivityManager.PROCESS_STATE_TOP : processState(app);
    p.importance = ActivityManager.RunningAppProcessInfo.procStateToImportanceForTargetSdk(p.processState, info.targetSdkVersion);
  }

  /**
   * The ActivityManager.PROCESS_STATE_* a device's OomAdjuster would give this process now (the lower, the more
   * important): from what is on screen, or else from its services.
   */
  private static int processState(Application app) {
    boolean activity = false;
    boolean started = false;
    for (Activity a : AppTasks.launched()) {
      // A finishing one that is no longer resumed is leaving: in its onStop a device has it off the screen already.
      if (a == null || a.isDestroyed() || a.isFinishing() && !a.isResumed()) continue;
      activity = true;
      started |= !Host.isStopped(a);
    }
    // A device keeps a process under instrumentation at foreground-service state whatever it shows.
    if (TestActivities.testRun()) {
      return started ? ActivityManager.PROCESS_STATE_TOP : ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE;
    }
    String hidden = Host.hiddenBy();
    // Nothing hides the app: it is in front, unless it has no activity left (or was launched without one). Before the
    // first activity it is starting, as a launched app is on a device.
    if (hidden == null && (activity || !AppInfo.noActivity() && !Host.lastActivityFinished())) {
      return ActivityManager.PROCESS_STATE_TOP;
    }
    int shown = !activity ? ActivityManager.PROCESS_STATE_CACHED_EMPTY
        : "lock".equals(hidden) ? ActivityManager.PROCESS_STATE_TOP_SLEEPING : ActivityManager.PROCESS_STATE_LAST_ACTIVITY;
    return Math.min(shown, Math.min(Host.startedServiceState(), BoundServices.of(app).processState()));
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
