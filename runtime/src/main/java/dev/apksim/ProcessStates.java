package dev.apksim;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;

/**
 * The ActivityManager.PROCESS_STATE_* a device's OomAdjuster would give each of the app's processes now (the lower, the
 * more important): from what is on screen, or else from its services, running jobs and receivers, and another app's
 * bindings. A component with an android:process has that process's state, not the main one's, though it runs in this
 * JVM like the rest; an activity counts for the main process wherever the manifest puts it (its code asks
 * getMyMemoryState and must find itself in front). Any thread. Behind ShadowSimActivityManager.
 */
final class ProcessStates {
  private ProcessStates() {}

  /** Context.BIND_IMPORTANT_BACKGROUND, hidden in the SDK. */
  private static final int BIND_IMPORTANT_BACKGROUND = 0x00800000;

  /** The classes of the services, jobs and receivers that have run: a device has started their processes. */
  private static final Set<String> ran = ConcurrentHashMap.newKeySet();
  /** The classes of the receivers in onReceive now, or holding what goAsync gave them; one entry a delivery. */
  private static final Queue<String> receiving = new ConcurrentLinkedQueue<>();
  /** The level the `memory` command last sent: RunningAppProcessInfo.lastTrimLevel. */
  static volatile int trimLevel;

  /** The application whose manifest {@link #elsewhere} was read from, and its components' processes. */
  private static Application mapped;
  private static Map<String, String> elsewhere = Map.of();
  private static final Map<String, Integer> pids = new HashMap<>();

  static void ran(String className) {
    ran.add(className);
  }

  static void receiving(String className) {
    ran.add(className);
    receiving.add(className);
  }

  static void received(String className) {
    receiving.remove(className);
  }

  /** A new test is a new process. */
  static void reset() {
    ran.clear();
    receiving.clear();
    trimLevel = 0;
  }

  /** The components with a process of their own, by class: read once per application, when a component has run. */
  private static synchronized Map<String, String> elsewhere(Application app) {
    if (mapped != app) {
      Map<String, String> found = new HashMap<>();
      try {
        PackageInfo info = app.getPackageManager().getPackageInfo(app.getPackageName(),
            PackageManager.GET_SERVICES | PackageManager.GET_RECEIVERS | PackageManager.MATCH_DISABLED_COMPONENTS);
        String main = mainName(app.getApplicationInfo());
        for (ComponentInfo[] components : new ComponentInfo[][] {info.services, info.receivers}) {
          if (components == null) continue;
          for (ComponentInfo c : components) {
            if (c.processName != null && !c.processName.equals(main)) found.put(c.name, c.processName);
          }
        }
      } catch (PackageManager.NameNotFoundException e) {
        throw new IllegalStateException(e);  // the app's own package
      }
      mapped = app;
      elsewhere = found;
    }
    return elsewhere;
  }

  private static String mainName(ApplicationInfo info) {
    return info.processName != null ? info.processName : info.packageName;
  }

  /** The process a component of the app runs in on a device. */
  static String processName(Application app, String className) {
    String own = elsewhere(app).get(className);
    return own != null ? own : mainName(app.getApplicationInfo());
  }

  /** The pid a process answers with: this one's for the main process, a number no host process has for another. */
  static int pid(Application app, String process) {
    if (process.equals(mainName(app.getApplicationInfo()))) return Process.myPid();
    synchronized (pids) {
      return pids.computeIfAbsent(process, p -> 0x40000000 + pids.size());
    }
  }

  /** The main process's state. */
  static int main(Application app) {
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
    int state = !activity ? ActivityManager.PROCESS_STATE_CACHED_EMPTY
        : "lock".equals(hidden) ? ActivityManager.PROCESS_STATE_TOP_SLEEPING : ActivityManager.PROCESS_STATE_LAST_ACTIVITY;
    BackgroundWork work = Host.backgroundWork();
    if (work != null) state = Math.min(state, work.fakeBoundState());
    Map<String, Integer> running = running(app, null);
    if (running.isEmpty()) return state;
    for (var component : running.entrySet()) {
      if (component.getValue() < state && !elsewhere(app).containsKey(component.getKey())) state = component.getValue();
    }
    return state;
  }

  /** The most important state any of the app's processes has: its uid's. */
  static int uid(Application app) {
    int state = main(app);
    if (ran.isEmpty()) return state;
    for (ActivityManager.RunningAppProcessInfo p : others(app, state)) state = Math.min(state, p.processState);
    return state;
  }

  /** The app's processes besides the main one, {@code main} being that one's state: those a component has run in. */
  static List<ActivityManager.RunningAppProcessInfo> others(Application app, int main) {
    if (ran.isEmpty()) return List.of();
    Map<String, String> map = elsewhere(app);
    if (map.isEmpty()) return List.of();
    Map<String, Integer> states = new LinkedHashMap<>();
    for (String className : ran) {
      String process = map.get(className);
      if (process != null) states.put(process, ActivityManager.PROCESS_STATE_CACHED_EMPTY);
    }
    running(app, main).forEach((className, state) -> {
      String process = map.get(className);
      if (process != null) states.merge(process, state, Math::min);
    });
    ApplicationInfo info = app.getApplicationInfo();
    List<ActivityManager.RunningAppProcessInfo> out = new ArrayList<>(states.size());
    states.forEach((process, state) -> {
      ActivityManager.RunningAppProcessInfo p = new ActivityManager.RunningAppProcessInfo();
      p.processName = process;
      p.pid = pid(app, process);
      p.uid = Process.myUid();
      p.pkgList = new String[] {info.packageName};
      p.processState = state;
      p.importance = ActivityManager.RunningAppProcessInfo.procStateToImportanceForTargetSdk(state, info.targetSdkVersion);
      p.lastTrimLevel = trimLevel;
      out.add(p);
    });
    return out;
  }

  /**
   * What each running component gives its process, by class. {@code main}: the main process's state, which a binding
   * from it hands a service in another process; null while working that state out (a binding within a process raises
   * nothing).
   */
  private static Map<String, Integer> running(Application app, Integer main) {
    Map<String, Integer> out = new HashMap<>();
    BackgroundWork work = Host.backgroundWork();
    if (work != null) work.states((className, state) -> out.merge(className, state, Math::min));
    BoundServices.of(app).states((className, record) -> {
      int state = record.foreground() ? ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE
          : ActivityManager.PROCESS_STATE_CACHED_EMPTY;
      for (BoundServices.Client c : record.clients()) {
        if (c.otherApp() != null) state = Math.min(state, fromClient(c.otherApp(), c.flags()));
        else if (main != null && elsewhere(app).containsKey(className)) state = Math.min(state, fromClient(main, c.flags()));
      }
      out.merge(className, state, Math::min);
    });
    for (String className : receiving) out.merge(className, ActivityManager.PROCESS_STATE_RECEIVER, Math::min);
    return out;
  }

  /** What a binding hands the service's process from a client in another one (OomAdjuster.computeServiceHostOomAdj). */
  private static int fromClient(int client, int flags) {
    if ((flags & Context.BIND_WAIVE_PRIORITY) != 0 || client >= ActivityManager.PROCESS_STATE_CACHED_ACTIVITY) {
      return ActivityManager.PROCESS_STATE_CACHED_EMPTY;
    }
    if ((flags & BIND_IMPORTANT_BACKGROUND) != 0) return Math.max(client, ActivityManager.PROCESS_STATE_IMPORTANT_BACKGROUND);
    if ((flags & Context.BIND_NOT_FOREGROUND) != 0) return Math.max(client, ActivityManager.PROCESS_STATE_TRANSIENT_BACKGROUND);
    return client == ActivityManager.PROCESS_STATE_TOP ? ActivityManager.PROCESS_STATE_BOUND_TOP : client;
  }

  /** getRunningServices: the app's own that run, as a device lists them for a caller without the permission. */
  static List<ActivityManager.RunningServiceInfo> services(Application app, int max) {
    Map<String, ActivityManager.RunningServiceInfo> out = new LinkedHashMap<>();
    java.util.function.Function<String, ActivityManager.RunningServiceInfo> entry = className -> out.computeIfAbsent(className, c -> {
      ActivityManager.RunningServiceInfo s = new ActivityManager.RunningServiceInfo();
      s.service = new ComponentName(app.getPackageName(), c);
      s.process = processName(app, c);
      s.pid = pid(app, s.process);
      s.uid = Process.myUid();
      return s;
    });
    BackgroundWork work = Host.backgroundWork();
    if (work != null) work.services(entry);
    BoundServices.of(app).states((className, record) -> {
      ActivityManager.RunningServiceInfo s = entry.apply(className);
      s.clientCount += record.clients().length;
      if (record.foreground()) {
        s.foreground = true;
        s.flags |= ActivityManager.RunningServiceInfo.FLAG_FOREGROUND;
      }
      if (s.activeSince == 0) s.activeSince = record.since();
      s.lastActivityTime = Math.max(s.lastActivityTime, record.since());
    });
    List<ActivityManager.RunningServiceInfo> all = new ArrayList<>(out.values());
    return all.size() > max ? new ArrayList<>(all.subList(0, Math.max(0, max))) : all;
  }

  /** The main process's name and the targetSdk as the bind has them, before there is an Application to ask. */
  static ApplicationInfo bound() {
    Object bound = ReflectionHelpers.getField(RuntimeEnvironment.getActivityThread(), "mBoundApplication");
    return ReflectionHelpers.getField(bound, "appInfo");
  }
}
