package dev.apksim.gms;

import android.app.Application;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.robolectric.shadows.ShadowServiceManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * The Play services simulation of one Application (docs/internals/play-services.md). Robolectric's reset between tests
 * does not clear apksim's statics, so a module keeps what it holds in {@link #state}, which goes with the instance:
 * each launch and each test starts empty, as a new process.
 */
public final class Gms {
  private static volatile Gms current;

  private final Application app;
  private final Path deviceDir;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<Class<?>, Object> states = new HashMap<>();
  private final Map<String, Object> instances = new HashMap<>();
  private final List<Runnable> closing = new ArrayList<>();
  /** What `gms` reports, in the order first seen: counts by name. */
  private final Map<String, Integer> binds = new LinkedHashMap<>();
  private final Map<String, Integer> refused = new LinkedHashMap<>();
  private final Map<String, Integer> unknown = new LinkedHashMap<>();
  private ExecutorService replies;
  private boolean closed;

  private Gms(Application app, Path deviceDir) {
    this.app = app;
    this.deviceDir = deviceDir;
  }

  /**
   * Each launch and each test, from InstallState when the switch is on: closes the last Application's instance (its
   * threads and connections) and adds the two packages. Starts nothing.
   */
  public static synchronized void install(Application app, Path deviceDir) {
    if (current != null) current.close();
    current = new Gms(app, deviceDir);
    GmsPackages.add(current);
    // Robolectric has a do-nothing binder for "credential", which never answers a request: out of the way, so that the
    // lookup misses into LazyBinderServices.onMiss and gets the simulation's. Kept while this build has none.
    if (GmsTable.present(GmsTable.systemService("credential"))) {
      java.util.Map<String, ?> services = ReflectionHelpers.getStaticField(ShadowServiceManager.class, "binderServices");
      services.remove("credential");
    }
  }

  /** The instance of the current Application, or null. */
  public static Gms current() {
    return current;
  }

  public Application app() {
    return app;
  }

  /** {@code <slot>.device/gms}, made at first use for this user alone, or null in a test run: state is then in memory only. */
  public Path dir() {
    if (deviceDir == null) return null;
    Path dir = deviceDir.resolve("gms");
    if (!Files.isDirectory(dir)) {
      try {
        Files.createDirectories(dir);
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
      } catch (IOException e) {
        log("state", "cannot make " + dir + ": " + e);
      }
    }
    return dir;
  }

  /**
   * A module's state for this Application: made once, dropped with the instance. One that is Flushable is flushed with
   * the slot's settings (periodically and at exit).
   */
  public synchronized <T> T state(Class<T> key, Supplier<T> make) {
    Object state = states.get(key);
    if (state == null) states.put(key, state = make.get());  // not computeIfAbsent: make may ask for another state
    return key.cast(state);
  }

  /** Runs on the app's main looper, as a binder callback's handler does. */
  public void onMain(Runnable r) {
    main.post(r);
  }

  /**
   * Calls a client's callback binder: on the one apksim-gms-binder thread, in the order asked, never the caller's stack
   * and never the main thread.
   */
  public synchronized void reply(Runnable call) {
    if (closed) return;
    if (replies == null) {
      replies = Executors.newSingleThreadExecutor(task -> {
        Thread t = new Thread(task, "apksim-gms-binder");
        t.setDaemon(true);
        return t;
      });
    }
    try {
      replies.execute(() -> {
        try {
          call.run();
        } catch (RuntimeException e) {
          log("binder", "a callback failed: " + e);
        }
      });
    } catch (RejectedExecutionException e) {
      // closing
    }
  }

  /** Delivers an FCM message as `push` does (the c2dm RECEIVE broadcast, the messaging service bound first). */
  public void deliverPush(Intent receive) {
    onMain(() -> {
      if (!dev.apksim.DeviceControls.receivePush(receive)) {
        log("fcm", "a message was dropped: no running instance, or the app has no FCM receiver");
      }
    });
  }

  /** A module's cleanup when the instance is closed (process death, restart, the next test, quit). */
  public synchronized void onClose(Runnable r) {
    closing.add(r);
  }

  /** "[apksim] gms: MODULE: LINE" on stderr, unless -Dapksim.quiet. */
  public void log(String module, String line) {
    if (!Boolean.getBoolean("apksim.quiet")) System.err.println("[apksim] gms: " + module + ": " + line);
  }

  /** Writes what modules keep lazily. Called by SlotDevice.flush. */
  public static void flush() {
    Gms gms = current;
    if (gms == null) return;
    List<Object> states;
    synchronized (gms) {
      states = new ArrayList<>(gms.states.values());
    }
    for (Object state : states) {
      if (state instanceof java.io.Flushable f) {
        try {
          f.flush();
        } catch (IOException | RuntimeException e) {
          gms.log("state", "not saved: " + e);
        }
      }
    }
  }

  /** The binder of a simulated framework service (LazyBinderServices), or null for one this build does not have. */
  public static IBinder systemService(String name) {
    Gms gms = current;
    String impl = GmsTable.systemService(name);
    if (gms == null || impl == null || !GmsTable.present(impl)) return null;
    return gms.state(SystemBinders.class, SystemBinders::new)
        .computeIfAbsent(name, n -> gms.instance(impl, GmsSystemService.class).binder(gms));
  }

  private static final class SystemBinders extends HashMap<String, IBinder> {}

  /** Lists the services that are served now (after `gms fcm mode` turned FCM on). */
  public void publish() {
    GmsPackages.components(this);
  }

  /** The one instance of a class of the table, loaded and made at first use. */
  synchronized <T> T instance(String impl, Class<T> type) {
    Object made = instances.get(impl);
    if (made == null) {
      try {
        made = Class.forName(impl).getDeclaredConstructor().newInstance();
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(impl, e);
      }
      instances.put(impl, made);
    }
    return type.cast(made);
  }

  synchronized void bound(String key) {
    binds.merge(key, 1, Integer::sum);
  }

  /** True the first time for this name. */
  synchronized boolean refused(String name) {
    return refused.merge(name, 1, Integer::sum) == 1;
  }

  synchronized boolean unknown(String service, int code) {
    return unknown.merge(service + " " + code, 1, Integer::sum) == 1;
  }

  /** `gms`: one line. */
  synchronized String status() {
    return "play services sim, fcm " + dev.apksim.GmsGate.fcm() + "; binds: " + counts(binds) + "; refused: " + counts(refused)
        + "; unknown codes: " + counts(unknown);
  }

  private static String counts(Map<String, Integer> counts) {
    if (counts.isEmpty()) return "none";
    StringBuilder s = new StringBuilder();
    counts.forEach((name, n) -> s.append(s.isEmpty() ? "" : ", ").append(name).append(" x").append(n));
    return s.toString();
  }

  private void close() {
    List<Runnable> run;
    ExecutorService executor;
    synchronized (this) {
      closed = true;
      run = new ArrayList<>(closing);
      closing.clear();
      executor = replies;
      replies = null;
    }
    for (Runnable r : run) {
      try {
        r.run();
      } catch (RuntimeException e) {
        log("close", e.toString());
      }
    }
    if (executor != null) executor.shutdownNow();
  }
}
