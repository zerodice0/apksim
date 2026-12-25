package dev.apksim.gms;

import android.app.Application;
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
import java.util.concurrent.ConcurrentHashMap;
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
 *
 * <p>This object's lock is never held while a module's code runs: the {@code credential} lookup comes in holding
 * ServiceManager's lock, and a module's constructor may take that one (getSystemService).
 */
public final class Gms {
  private static volatile Gms current;

  private final Application app;
  private final Path deviceDir;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<Class<?>, Object> states = new ConcurrentHashMap<>();
  private final Map<String, Object> instances = new ConcurrentHashMap<>();
  private final List<Runnable> closing = new ArrayList<>();
  /** Who linked to a death of this instance's binders. */
  private final List<Death> deaths = new ArrayList<>();
  /** What `gms` reports, in the order first seen: counts by name. */
  private final Map<String, Integer> binds = new LinkedHashMap<>();
  private final Map<String, Integer> refused = new LinkedHashMap<>();
  private final Map<String, Integer> unknown = new LinkedHashMap<>();
  private ExecutorService replies;
  private volatile boolean closed;

  private Gms(Application app, Path deviceDir) {
    this.app = app;
    this.deviceDir = deviceDir;
  }

  /**
   * Each launch and each test, from InstallState when the switch is on: closes the last Application's instance (its
   * threads and connections), adds the two packages and tells the last one's connections that they are disconnected.
   * Starts nothing, but for real FCM's connection in a slot that holds a registration; writes only a slot's first
   * advertising ID seed.
   */
  public static synchronized void install(Application app, Path deviceDir) {
    Gms last = current;
    if (last != null) last.close();
    Gms gms = new Gms(app, deviceDir);
    current = gms;
    GmsPackages.add(gms);
    // Robolectric has a do-nothing binder for "credential", which never answers a request: out of the way, so that the
    // lookup misses into LazyBinderServices.onMiss and gets the simulation's. Kept while this build has none.
    if (GmsTable.present(GmsTable.systemService("credential"))) {
      java.util.Map<String, ?> services = ReflectionHelpers.getStaticField(ShadowServiceManager.class, "binderServices");
      services.remove("credential");
    }
    if (deviceDir != null) dev.apksim.gms.adid.AdvertisingId.keepSeed(gms);
    // In an app's restart RestartState.restore connects, after what `gms fcm` had set. (A replay connects here. With
    // `apksim replay`'s own --fcm the recorded `gms fcm` lines are taken out; serve's replay runs them, and its
    // checkpoint has no gms/private to connect with.)
    if ("real".equals(dev.apksim.GmsGate.fcm()) && System.getProperty("apksim.restart") == null) {
      dev.apksim.gms.fcm.RealFcm.resume(gms);
    }
    // Last: these are the app's callbacks, and one that binds again at once must find the new instance.
    if (last != null) {
      // Taken first: a client unlinks as it hears of the disconnection, and the death is on its way all the same.
      List<Death> dead = last.takeDeaths();
      GmsBinds.disconnect(last, gms);
      // As BinderProxy tells them: with the binder that died.
      for (Death death : dead) gms.reply(() -> death.recipient().binderDied(death.binder()));
    }
  }

  private record Death(IBinder binder, IBinder.DeathRecipient recipient) {}

  /** False once closed: the binder is dead already. */
  synchronized boolean link(IBinder binder, IBinder.DeathRecipient recipient) {
    if (closed) return false;
    deaths.add(new Death(binder, recipient));
    return true;
  }

  synchronized boolean unlink(IBinder binder, IBinder.DeathRecipient recipient) {
    return deaths.remove(new Death(binder, recipient));
  }

  private synchronized List<Death> takeDeaths() {
    List<Death> taken = new ArrayList<>(deaths);
    deaths.clear();
    return taken;
  }

  /** The instance of the current Application, or null. */
  public static Gms current() {
    return current;
  }

  /** Lists the services the packages have now, after a module changed which there are. */
  public void listServices() {
    GmsPackages.components(this);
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
   * A module's state for this Application: one is kept, dropped with the instance. One that is Flushable is flushed with
   * the slot's settings (periodically and at exit). {@code make} runs with no lock held, so two first calls at once run
   * it twice and one result is dropped: it only builds the object.
   */
  public <T> T state(Class<T> key, Supplier<T> make) {
    Object state = states.get(key);
    if (state == null) {  // not computeIfAbsent: it locks while make runs, and make may ask for another state
      Object made = make.get();
      state = states.putIfAbsent(key, made);
      if (state == null) state = made;
    }
    return key.cast(state);
  }

  /** Runs on the app's main looper, as a binder callback's handler does. */
  public void onMain(Runnable r) {
    main.post(r);
  }

  /**
   * Calls a client's callback binder: on the one apksim-gms-binder thread, in the order asked, never the caller's stack
   * and never the main thread. After close the call is logged and not made: its client was told it is disconnected.
   */
  public synchronized void reply(Runnable call) {
    if (closed) {
      log("binder", "a callback after close was not delivered");
      return;
    }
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
      log("binder", "a callback was not delivered: " + e);
    }
  }

  /** A new Application replaced this one's: its binders are dead. */
  boolean closed() {
    return closed;
  }

  /**
   * A module's cleanup when a new Application replaces this one (the next test). restart and process-death keep the
   * Application, and so the instance; quit just ends the process, without it.
   */
  public synchronized void onClose(Runnable r) {
    closing.add(r);
  }

  /** "[apksim] gms: MODULE: LINE" on stderr, unless -Dapksim.quiet. */
  public void log(String module, String line) {
    if (!Boolean.getBoolean("apksim.quiet")) System.err.println("[apksim] gms: " + module + ": " + line);
  }

  /** The modules' states made so far (RestartState). */
  Iterable<Object> states() {
    return states.values();
  }

  /** Writes what modules keep lazily. Called by SlotDevice.flush. */
  public static void flush() {
    Gms gms = current;
    if (gms == null) return;
    for (Object state : gms.states.values()) {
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

  /** The one instance of a class of the table, loaded and made at first use: with no lock held, as {@link #state}. */
  <T> T instance(String impl, Class<T> type) {
    Object instance = instances.get(impl);
    if (instance == null) {
      Object made;
      try {
        made = Class.forName(impl).getDeclaredConstructor().newInstance();
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(impl, e);
      }
      instance = instances.putIfAbsent(impl, made);
      if (instance == null) instance = made;
    }
    return type.cast(instance);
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
    if (executor != null) {
      int dropped = executor.shutdownNow().size();
      if (dropped > 0) log("binder", dropped + " callbacks still queued at close were not delivered");
    }
  }
}
