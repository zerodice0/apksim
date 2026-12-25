package dev.apksim.gms;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;
import dev.apksim.GmsGate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * The app's binds to Play services and the Play Store (TestActivities.bindService). One the table serves connects on
 * the main thread (or the bind's executor) with the simulation's binder; any other is left alone, finds no service and
 * returns false, as on a device whose Play services lacks that module.
 */
public final class GmsBinds {
  private final Map<ServiceConnection, Map<String, Binding>> bindings = new LinkedHashMap<>();

  /** One connection bound to one service, with what the service's connects were given. */
  static final class Binding {
    private final GmsTable.Service row;
    private final Executor executor;
    private final List<GmsCall> calls = new ArrayList<>();
    private volatile boolean unbound;
    /** Whether onServiceConnected has been called. */
    private volatile boolean connected;

    private Binding(GmsTable.Service row, Executor executor) {
      this.row = row;
      this.executor = executor;
    }

    private ComponentName name() {
      return new ComponentName(row.pkg(), row.component());
    }

    /** A ServiceConnection's callback: on the bind's executor, or else the main thread, at once if this is it. */
    private void callback(Gms gms, Runnable r) {
      if (executor != null) executor.execute(r);
      else if (Looper.getMainLooper().isCurrentThread()) r.run();
      else gms.onMain(r);
    }

    /** Marks it connected, unless it was unbound: one step, so that unbind and a connect on an executor cannot both. */
    private synchronized boolean connect() {
      if (unbound) return false;
      connected = true;
      return true;
    }

    /** False if the binding was unbound while the service connected: the caller disconnects the call itself. */
    synchronized boolean add(GmsCall call) {
      if (unbound) return false;
      calls.add(call);
      return true;
    }

    /** The calls to disconnect; none is added from here on. */
    private synchronized List<GmsCall> unbind() {
      unbound = true;
      return new ArrayList<>(calls);
    }
  }

  private GmsBinds() {}

  private static GmsBinds of(Gms gms) {
    return gms.state(GmsBinds.class, GmsBinds::new);
  }

  /** True if the simulation took the bind. */
  public static boolean bind(Intent intent, int flags, Executor executor, ServiceConnection connection) {
    Gms gms = Gms.current();
    if (gms == null) return false;
    ComponentName component = intent.getComponent();
    String pkg = component != null ? component.getPackageName() : intent.getPackage();
    if (!GmsGate.GMS.equals(pkg) && !GmsGate.VENDING.equals(pkg)) return false;
    GmsTable.Service row = null;
    for (GmsTable.Service s : GmsTable.SERVICES) {
      if (!s.pkg().equals(pkg)) continue;
      if (component != null ? s.component().equals(component.getClassName()) : s.action().equals(intent.getAction())) row = s;
    }
    String asked = component != null ? component.flattenToShortString() : intent.getAction();
    if (row == null || !row.served() || !GmsTable.enabled(gms, row)) {
      if (gms.refused(asked) && row != null && !GmsTable.present(row.impl())) {
        gms.log(row.key(), "no implementation in this build: bind refused");
      }
      return false;
    }
    if (GmsGate.GMS.equals(pkg) && !Availability.runs(gms)) {
      gms.log(row.key(), "bind refused: Play services is missing or disabled");
      return false;
    }
    return of(gms).connect(gms, row, executor, connection);
  }

  private boolean connect(Gms gms, GmsTable.Service row, Executor executor, ServiceConnection connection) {
    Binding binding;
    synchronized (bindings) {
      Map<String, Binding> mine = bindings.computeIfAbsent(connection, c -> new LinkedHashMap<>());
      if (mine.containsKey(row.key())) return true;  // bound already: its callback came, or is on its way
      mine.put(row.key(), binding = new Binding(row, executor));
    }
    IBinder binder;
    if (row.serviceId() == GmsTable.DIRECT) {
      GmsCall call = new GmsCall(gms, gms.app().getPackageName(), 0, null, new String[0], null, Feature.NONE);
      boolean served = false;
      try {
        GmsService service = gms.instance(row.impl(), GmsService.class);
        binder = service.connect(call);
        served = true;
        if (!binding.add(call)) service.disconnected(call);
      } catch (GmsFailure e) {
        gms.log(row.key(), "bind refused (" + e.code() + "): " + e.getMessage());
        return false;
      } finally {
        if (!served) forget(connection, binding);  // a RuntimeException too: the next bind asks the service again
      }
    } else {
      binder = new GmsBroker(gms, row, binding);
    }
    gms.bound(row.key());
    Runnable connected = () -> {
      if (binding.connect()) connection.onServiceConnected(binding.name(), binder);
    };
    // Never at once: a device answers after bindService has returned.
    if (executor != null) executor.execute(connected);
    else gms.onMain(connected);
    return true;
  }

  /**
   * {@code from} was closed: each of its connections, bound to a broker or a direct service, gets onServiceDisconnected,
   * as when the service's process dies. The client libraries' statics outlive a test, so this is what makes them drop
   * the old binder and bind again. {@code to} still knows the connections: unbinding one calls nothing back. A binding
   * whose onServiceConnected has not been called (it waited in a main queue a test's end emptied) is instead bound
   * again, to {@code to}: its client was never given a binder to lose, and would wait for one for ever.
   */
  static void disconnect(Gms from, Gms to) {
    GmsBinds last = of(from);
    GmsBinds next = of(to);
    Map<ServiceConnection, Map<String, Binding>> old;
    synchronized (last.bindings) {
      old = new LinkedHashMap<>(last.bindings);
      last.bindings.clear();
    }
    synchronized (next.bindings) {
      for (ServiceConnection connection : old.keySet()) next.bindings.putIfAbsent(connection, new LinkedHashMap<>());
    }
    old.forEach((connection, mine) -> {
      for (Binding binding : mine.values()) {
        binding.unbind();
        if (!binding.connected) {
          to.log(binding.row.key(), "bound for the last Application and not connected yet: connecting");
          try {
            next.connect(to, binding.row, binding.executor, connection);
          } catch (RuntimeException e) {  // not the new test's Application's failure
            to.log(binding.row.key(), "connecting again failed: " + e);
          }
          continue;
        }
        to.log(binding.row.key(), "disconnected: bound for the last Application");
        disconnected(to, connection, binding);
      }
    });
  }

  /** Play services was replaced or stopped (`gms availability`): its connections drop, as when its process dies. */
  static void drop(Gms gms) {
    GmsBinds binds = of(gms);
    Map<Binding, ServiceConnection> gone = new LinkedHashMap<>();
    synchronized (binds.bindings) {
      binds.bindings.forEach((connection, mine) -> mine.values().removeIf(binding -> {
        if (!GmsGate.GMS.equals(binding.row.pkg())) return false;
        gone.put(binding, connection);
        return true;
      }));
    }
    gone.forEach((binding, connection) -> {
      close(gms, binding);
      gms.log(binding.row.key(), "disconnected: Play services changed");
      disconnected(gms, connection, binding);
    });
  }

  private static void disconnected(Gms gms, ServiceConnection connection, Binding binding) {
    binding.callback(gms, () -> {
      try {
        connection.onServiceDisconnected(binding.name());
      } catch (RuntimeException e) {
        gms.log(binding.row.key(), "onServiceDisconnected failed: " + e);
      }
    });
  }

  /** Ends a binding, telling its service of the calls it had. */
  private static void close(Gms gms, Binding binding) {
    List<GmsCall> calls = binding.unbind();
    if (calls.isEmpty()) return;
    GmsService service = gms.instance(binding.row.impl(), GmsService.class);
    for (GmsCall call : calls) service.disconnected(call);
  }

  private void forget(ServiceConnection connection, Binding binding) {
    synchronized (bindings) {
      Map<String, Binding> mine = bindings.get(connection);
      if (mine != null && mine.remove(binding.row.key(), binding) && mine.isEmpty()) bindings.remove(connection);
    }
  }

  /** Unbinds a connection bound here (no callback, as on a device) and returns true; false if it is not one. */
  public static boolean unbind(ServiceConnection connection) {
    Gms gms = Gms.current();
    if (gms == null) return false;
    GmsBinds binds = of(gms);
    Map<String, Binding> mine;
    synchronized (binds.bindings) {
      mine = binds.bindings.remove(connection);
    }
    if (mine == null) return false;
    for (Binding binding : mine.values()) close(gms, binding);
    return true;
  }
}
