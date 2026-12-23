package dev.apksim.gms;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import dev.apksim.GmsGate;
import java.util.ArrayList;
import java.util.HashMap;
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
  private final Map<ServiceConnection, Map<String, Binding>> bindings = new HashMap<>();

  /** One connection bound to one service, with what the service's connects were given. */
  static final class Binding {
    private final GmsTable.Service row;
    private final List<GmsCall> calls = new ArrayList<>();
    private volatile boolean unbound;

    private Binding(GmsTable.Service row) {
      this.row = row;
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
    if (row == null || !row.served()) {
      if (gms.refused(asked) && row != null && !GmsTable.present(row.impl())) {
        gms.log(row.key(), "no implementation in this build: bind refused");
      }
      return false;
    }
    return of(gms).connect(gms, row, executor, connection);
  }

  private boolean connect(Gms gms, GmsTable.Service row, Executor executor, ServiceConnection connection) {
    Binding binding;
    synchronized (bindings) {
      Map<String, Binding> mine = bindings.computeIfAbsent(connection, c -> new LinkedHashMap<>());
      if (mine.containsKey(row.key())) return true;  // bound already: its callback came, or is on its way
      mine.put(row.key(), binding = new Binding(row));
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
    ComponentName name = new ComponentName(row.pkg(), row.component());
    Runnable connected = () -> {
      if (!binding.unbound) connection.onServiceConnected(name, binder);
    };
    if (executor != null) executor.execute(connected);
    else gms.onMain(connected);
    return true;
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
    for (Binding binding : mine.values()) {
      List<GmsCall> calls = binding.unbind();
      if (calls.isEmpty()) continue;
      GmsService service = gms.instance(binding.row.impl(), GmsService.class);
      for (GmsCall call : calls) service.disconnected(call);
    }
    return true;
  }
}
