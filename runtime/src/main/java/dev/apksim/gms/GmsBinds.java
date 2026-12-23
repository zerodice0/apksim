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

  /** One connection bound to one service; {@code calls}: what the service's connect was given. */
  private static final class Binding {
    final GmsTable.Service row;
    final List<GmsCall> calls = new ArrayList<>();
    volatile boolean unbound;

    Binding(GmsTable.Service row) {
      this.row = row;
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
      try {
        binder = gms.instance(row.impl(), GmsService.class).connect(call);
      } catch (GmsFailure e) {
        gms.log(row.key(), "bind refused (" + e.code() + "): " + e.getMessage());
        synchronized (bindings) {
          Map<String, Binding> mine = bindings.get(connection);
          mine.remove(row.key());
          if (mine.isEmpty()) bindings.remove(connection);
        }
        return false;
      }
      binding.calls.add(call);
    } else {
      binder = new GmsBroker(gms, row, binding.calls);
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
      binding.unbound = true;
      List<GmsCall> calls;
      synchronized (binding.calls) {
        calls = new ArrayList<>(binding.calls);
      }
      if (calls.isEmpty()) continue;
      GmsService service = gms.instance(binding.row.impl(), GmsService.class);
      for (GmsCall call : calls) service.disconnected(call);
    }
    return true;
  }
}
