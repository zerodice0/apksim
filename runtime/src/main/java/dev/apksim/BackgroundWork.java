package dev.apksim;

import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.app.Application;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Intent;
import android.app.usage.UsageEvents;
import android.content.pm.ResolveInfo;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowService;

/**
 * Work that runs outside activities, which Robolectric records and a device's system server would run: started
 * services (startService, startForegroundService; stopService ends them), JobScheduler jobs (and so WorkManager's
 * SystemJobService), and alarms (fired by Robolectric itself once {@link #enableAlarms} is on, as the clock reaches
 * them). Jobs run when their delay has passed; network and battery constraints count as met, charging and idle ones
 * wait for `jobs run ID`. As on a device, an app that has been off screen for about a minute has its started services
 * stopped ({@link #stopIdle}).
 */
final class BackgroundWork {
  /** A startService or stopService call, in the order made. Kept here, not in Robolectric's two lists, which lose it. */
  record Request(boolean stop, Intent intent) {}

  static final Queue<Request> requests = new ConcurrentLinkedQueue<>();

  private final Application app;
  // Concurrent, here and runningJobs: ProcessStates reads the services from any thread.
  private final Map<String, ServiceController<? extends Service>> services = new ConcurrentHashMap<>();
  /** When each started service was created, in elapsed real time: RunningServiceInfo.activeSince. */
  private final Map<String, Long> since = new ConcurrentHashMap<>();
  /** The started services in the foreground at the last tick, for UsageStatsManager's events. */
  private final Set<String> foreground = new HashSet<>();
  private final Map<Integer, Long> firstSeen = new java.util.HashMap<>();  // job id -> uptime it was first seen
  private final Map<Integer, Long> lastRun = new java.util.HashMap<>();
  private final Map<Integer, ServiceController<? extends Service>> runningJobs = new ConcurrentHashMap<>();
  private final Set<Integer> userInitiated = ConcurrentHashMap.newKeySet();
  /** What each running job's onStartJob was given, for its onStopJob. */
  private final Map<Integer, JobParameters> parameters = new java.util.HashMap<>();
  private int startId;
  /** The uptime since which the app's uid has been in the background, or 0 while it is not. */
  private long backgroundSince;

  BackgroundWork(Application app) {
    this.app = app;
  }

  /** Before the app runs: Robolectric then fires alarms itself when the clock reaches them. */
  static void enableAlarms() {
    ShadowAlarmManager.setAutoSchedule(true);
  }

  private final Map<String, ServiceController<? extends Service>> bound = new ConcurrentHashMap<>();

  /** Whether a service is in the foreground: it has called startForeground and not stopForeground. */
  static boolean isForeground(Service service) {
    ShadowService s = shadowOf(service);
    return !s.isStoppedBySelf() && s.getLastForegroundNotification() != null && !s.isForegroundStopped();
  }

  /**
   * What the started services and running jobs here give their processes, by class (ProcessStates). A job's is what the
   * system's binding to its service gives: TRANSIENT_BACKGROUND, or IMPORTANT_FOREGROUND for a user-initiated one
   * (JobServiceContext's flags). Any thread.
   */
  void states(BiConsumer<String, Integer> out) {
    services.forEach((name, c) -> {
      if (shadowOf(c.get()).isStoppedBySelf()) return;
      out.accept(name, isForeground(c.get()) ? ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE
          : ActivityManager.PROCESS_STATE_SERVICE);
    });
    runningJobs.forEach((id, c) -> out.accept(c.get().getClass().getName(), userInitiated.contains(id)
        ? ActivityManager.PROCESS_STATE_IMPORTANT_FOREGROUND : ActivityManager.PROCESS_STATE_TRANSIENT_BACKGROUND));
  }

  /** getRunningServices' entries for the started services and the running jobs' (the system's binding). Any thread. */
  void services(Function<String, ActivityManager.RunningServiceInfo> entry) {
    services.forEach((name, c) -> {
      if (shadowOf(c.get()).isStoppedBySelf()) return;
      ActivityManager.RunningServiceInfo s = entry.apply(name);
      s.started = true;
      s.flags |= ActivityManager.RunningServiceInfo.FLAG_STARTED;
      if (isForeground(c.get())) {
        s.foreground = true;
        s.flags |= ActivityManager.RunningServiceInfo.FLAG_FOREGROUND;
      }
      s.activeSince = s.lastActivityTime = since.getOrDefault(name, 0L);
    });
    runningJobs.values().forEach(c -> entry.apply(c.get().getClass().getName()).clientCount++);
  }

  /** What the services made for a fake binding (bindable) give the main process: foreground-service state if so. */
  int fakeBoundState() {
    for (ServiceController<? extends Service> c : bound.values()) {
      if (isForeground(c.get())) return ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE;
    }
    return ActivityManager.PROCESS_STATE_CACHED_EMPTY;
  }

  /** Whether the started service of {@code className} runs: what stopService answers. Any thread. */
  boolean running(String className) {
    return services.containsKey(className);
  }

  /** The services that run: started ones, running jobs' and those made for a fake binding. */
  List<Service> services() {
    List<Service> out = new ArrayList<>();
    services.values().forEach(c -> out.add(c.get()));
    runningJobs.values().forEach(c -> out.add(c.get()));
    bound.values().forEach(c -> out.add(c.get()));
    return out;
  }

  /**
   * Makes bindService(intent) connect to this app service, created now and kept: Robolectric connects a binding only
   * to a binder registered for it. In-process, the binder is the service's own object, as with a local service.
   */
  void bindable(Intent intent, ComponentName c) {
    if (bound.containsKey(c.getClassName())) return;
    try {
      Class<? extends Service> cls = Class.forName(c.getClassName(), true, app.getClassLoader()).asSubclass(Service.class);
      ServiceController<? extends Service> s = Robolectric.buildService(cls, intent).create();
      android.os.IBinder binder = s.get().onBind(intent);
      shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(intent, c, binder);
      bound.put(c.getClassName(), s);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("[apksim] cannot bind " + c.getShortClassName() + ": " + e);
    }
  }

  void tick() {
    startServices();
    if (LazySystemServices.isLoaded("jobscheduler")) runJobs(-1);
    stopIdle();
    foregroundEvents();
  }

  /** The component a service intent names, or null (said on stderr) when it is none of the app's. */
  private ComponentName component(Intent intent) {
    ComponentName c = intent.getComponent();
    if (c == null) {
      ResolveInfo r = app.getPackageManager().resolveService(intent, 0);
      if (r == null || r.serviceInfo == null) {
        System.err.println("[apksim] no service for " + intent);
        return null;
      }
      c = new ComponentName(r.serviceInfo.packageName, r.serviceInfo.name);
    }
    if (!c.getPackageName().equals(app.getPackageName())) {
      System.err.println("[apksim] service outside the app, ignored: " + c.flattenToShortString());
      return null;
    }
    return c;
  }

  private void startServices() {
    // Robolectric records each start too: taken off so that its list does not grow.
    while (shadowOf(app).getNextStartedService() != null) {
      continue;
    }
    for (Request request; (request = requests.poll()) != null; ) {
      ComponentName c = component(request.intent());
      if (c == null) continue;
      if (request.stop()) {
        stop(c.getClassName());
        continue;
      }
      try {
        ServiceController<? extends Service> s = services.get(c.getClassName());
        if (s == null) {
          Class<? extends Service> cls = Class.forName(c.getClassName(), true, app.getClassLoader()).asSubclass(Service.class);
          ProcessStates.ran(cls.getName());
          s = Robolectric.buildService(cls, request.intent()).create();
          services.put(c.getClassName(), s);
          since.put(c.getClassName(), SystemClock.elapsedRealtime());
          System.err.println("[apksim] service started: " + c.getShortClassName());
        }
        s.withIntent(request.intent()).startCommand(0, ++startId);
      } catch (ReflectiveOperationException | RuntimeException e) {
        System.err.println("[apksim] service " + c.getShortClassName() + " failed to start: " + e);
      }
    }
    for (Map.Entry<String, ServiceController<? extends Service>> e : services.entrySet()) {
      if (shadowOf(e.getValue().get()).isStoppedBySelf()) stop(e.getKey());
    }
  }

  /** Destroys a started service, if it runs. A bound one of the same class is another instance (BoundServices). */
  private void stop(String className) {
    ServiceController<? extends Service> s = services.remove(className);
    if (s == null) return;
    since.remove(className);
    s.destroy();
    SystemLimits.destroyed(s.get());
    System.err.println("[apksim] service stopped: " + className);
  }

  /**
   * As ActivityManagerService does when a uid goes idle (ActiveServices.stopInBackgroundLocked): once the app has been
   * in the background for BACKGROUND_SETTLE_TIME (60 s; the `activity_manager_constants` global setting's
   * background_settle_time, as on a device) of its own clock, its started services are stopped. Only for an app
   * targeting API 26 or later that is not exempt from battery optimizations. A foreground service keeps the uid out of
   * the background, so then none stops.
   */
  private void stopIdle() {
    if (services.isEmpty() || app.getApplicationInfo().targetSdkVersion < 26
        || ProcessStates.uid(app) < ActivityManager.PROCESS_STATE_TRANSIENT_BACKGROUND) {
      backgroundSince = 0;
      return;
    }
    long now = SystemClock.uptimeMillis();
    if (backgroundSince == 0) backgroundSince = now;
    if (now - backgroundSince < settleTime()
        || app.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(app.getPackageName())) {
      return;
    }
    backgroundSince = 0;
    for (String name : new ArrayList<>(services.keySet())) {
      System.err.println("[apksim] stopping " + name + ": the app is idle in the background");
      stop(name);
    }
  }

  private long settleTime() {
    String constants = Settings.Global.getString(app.getContentResolver(), "activity_manager_constants");
    if (constants != null) {
      for (String pair : constants.split(",")) {
        int eq = pair.indexOf('=');
        if (eq > 0 && pair.substring(0, eq).trim().equals("background_settle_time")) {
          try {
            return Long.parseLong(pair.substring(eq + 1).trim());
          } catch (NumberFormatException e) {
            break;  // as KeyValueListParser: the default
          }
        }
      }
    }
    return 60_000;
  }

  /** UsageStatsManager's FOREGROUND_SERVICE_START and _STOP, looked for once a tick. */
  private void foregroundEvents() {
    if (services.isEmpty() && foreground.isEmpty()) return;
    for (var e : services.entrySet()) {
      if (isForeground(e.getValue().get()) && foreground.add(e.getKey())) {
        ShadowSimUsageStatsManager.record(UsageEvents.Event.FOREGROUND_SERVICE_START, e.getKey());
      }
    }
    foreground.removeIf(name -> {
      ServiceController<? extends Service> s = services.get(name);
      if (s != null && isForeground(s.get())) return false;
      ShadowSimUsageStatsManager.record(UsageEvents.Event.FOREGROUND_SERVICE_STOP, name);
      return true;
    });
  }

  /** Runs due jobs, or with force >= 0 that job now whatever its constraints. */
  private String runJobs(int force) {
    JobScheduler js = app.getSystemService(JobScheduler.class);
    long now = SystemClock.uptimeMillis();
    String result = force >= 0 ? "no pending job " + force : null;
    runningJobs.entrySet().removeIf(e -> {
      if (!shadowOf((JobService) e.getValue().get()).getIsJobFinished()) {
        if (js.getPendingJob(e.getKey()) != null) return false;
        JobParameters p = parameters.get(e.getKey());  // cancelled while it ran, by the app
        p.setStopReason(JobParameters.STOP_REASON_CANCELLED_BY_APP, JobParameters.INTERNAL_STOP_REASON_CANCELED,
            "cancelled by the app");
        ((JobService) e.getValue().get()).onStopJob(p);
      }
      finished(js, e.getKey(), e.getValue());
      return true;
    });
    for (JobInfo j : js.getAllPendingJobs()) {
      if (runningJobs.containsKey(j.getId())) continue;
      long seen = firstSeen.computeIfAbsent(j.getId(), id -> now);
      Long last = lastRun.get(j.getId());
      boolean due = j.isPeriodic() ? last == null || now - last >= j.getIntervalMillis() : last == null && now - seen >= j.getMinLatencyMillis();
      boolean waits = j.isRequireCharging() || j.isRequireDeviceIdle();
      if (j.getId() == force || (due && !waits)) result = run(js, j);
    }
    return result;
  }

  private String run(JobScheduler js, JobInfo j) {
    try {
      Class<? extends Service> cls = Class.forName(j.getService().getClassName(), true, app.getClassLoader()).asSubclass(Service.class);
      ServiceController<? extends Service> c = Robolectric.buildService(cls).create();
      JobParameters p = new JobParameters(null, null, j.getId(), j.getExtras(), j.getTransientExtras(), j.getClipData(), 0, false,
          j.isExpedited(), j.isUserInitiated(), null, null, null);
      lastRun.put(j.getId(), SystemClock.uptimeMillis());
      System.err.println("[apksim] job " + j.getId() + " runs in " + j.getService().getShortClassName());
      // Running from here on, for what onStartJob reads of its own process.
      ProcessStates.ran(cls.getName());
      if (j.isUserInitiated()) userInitiated.add(j.getId());
      else userInitiated.remove(j.getId());
      parameters.put(j.getId(), p);
      runningJobs.put(j.getId(), c);
      boolean more = ((JobService) c.get()).onStartJob(p);
      if (!more) {
        runningJobs.remove(j.getId());
        finished(js, j.getId(), c);
      }
      return "ran job " + j.getId();
    } catch (ReflectiveOperationException | RuntimeException e) {
      runningJobs.remove(j.getId());
      System.err.println("[apksim] job " + j.getId() + " failed: " + e);
      return "job " + j.getId() + " failed: " + e;
    }
  }

  private void finished(JobScheduler js, int id, ServiceController<? extends Service> c) {
    c.destroy();
    SystemLimits.destroyed(c.get());
    JobInfo j = js.getPendingJob(id);
    if (j != null && !j.isPeriodic()) {
      js.cancel(id);  // a one-off job is done once it finishes
      firstSeen.remove(id);
      lastRun.remove(id);
    }
    System.err.println("[apksim] job " + id + " finished");
  }

  /** jobs | jobs run ID | services | alarms */
  String run(String[] a) {
    switch (a[0]) {
      case "jobs" -> {
        if (a.length > 2 && a[1].equals("run")) return runJobs(Integer.parseInt(a[2]));
        List<String> out = new ArrayList<>();
        for (JobInfo j : app.getSystemService(JobScheduler.class).getAllPendingJobs()) {
          out.add(j.getId() + ": " + j.getService().getShortClassName() + (j.isPeriodic() ? " every " + j.getIntervalMillis() / 1000 + " s" : "")
              + (j.isRequireCharging() || j.isRequireDeviceIdle() ? " (waits for charging/idle)" : "")
              + (runningJobs.containsKey(j.getId()) ? " running" : ""));
        }
        return out.isEmpty() ? "none" : String.join(" ; ", out);
      }
      case "services" -> {
        return services.isEmpty() ? "none" : String.join(", ", services.keySet());
      }
      default -> {
        List<String> out = new ArrayList<>();
        android.app.AlarmManager am = app.getSystemService(android.app.AlarmManager.class);
        for (ShadowAlarmManager.ScheduledAlarm s : shadowOf(am).getScheduledAlarms()) {
          out.add("type " + s.getType() + " at " + s.getTriggerAtMs() + (s.getIntervalMs() > 0 ? " every " + s.getIntervalMs() + " ms" : ""));
        }
        return out.isEmpty() ? "none" : String.join(" ; ", out);
      }
    }
  }
}
