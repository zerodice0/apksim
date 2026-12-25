package dev.apksim.gms.wear;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import dev.apksim.GmsGate;
import dev.apksim.gms.Availability;
import dev.apksim.gms.Gms;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.robolectric.shadows.ShadowBinder;

/**
 * Events to the app, as Play services delivers them: the listeners the app added (IWearableListener, filtered by the
 * IntentFilters they were added with) and the services of its manifest whose filters match, bound with the event's
 * action and `wear://node/path` URI. A service stays bound while events come and for {@link #IDLE_MS} after the last.
 */
final class Delivery {
  static final String DATA = "com.google.android.gms.wearable.DATA_CHANGED";
  static final String MESSAGE = "com.google.android.gms.wearable.MESSAGE_RECEIVED";
  static final String REQUEST = "com.google.android.gms.wearable.REQUEST_RECEIVED";
  static final String CAPABILITY = "com.google.android.gms.wearable.CAPABILITY_CHANGED";
  static final String CHANNEL = "com.google.android.gms.wearable.CHANNEL_EVENT";
  private static final String ALL_EVENTS = "com.google.android.gms.wearable.BIND_LISTENER";
  private static final String LISTENER = "com.google.android.gms.wearable.internal.IWearableListener";
  private static final long IDLE_MS = 10_000;

  // IWearableListener's transactions.
  static final int ON_DATA = 1, ON_MESSAGE = 2, ON_PEER_CONNECTED = 3, ON_PEER_DISCONNECTED = 4,
      ON_CONNECTED_NODES = 5, ON_CHANNEL = 7, ON_CAPABILITY = 8, ON_REQUEST = 13;

  /** A listener the app added: {@code channel} limits it to that channel's events (registerChannelCallback). */
  record Listener(IBinder binder, List<IntentFilter> filters, String channel, Object owner) {
    boolean matches(String action, Uri uri, String token) {
      if (channel != null && !channel.equals(token)) return false;
      for (IntentFilter f : filters) {
        if (f.match(action, null, uri.getScheme(), uri, null, "wear") >= 0) return true;
      }
      return false;
    }
  }

  private static final class Service {
    final ServiceConnection connection;
    final List<Consumer<IBinder>> waiting = new ArrayList<>();
    IBinder binder;
    Runnable idle;

    Service(ServiceConnection connection) {
      this.connection = connection;
    }
  }

  private final Gms gms;
  private final List<Listener> listeners = new ArrayList<>();
  private final Handler main = new Handler(Looper.getMainLooper());
  /** Main thread only. */
  private final Map<ComponentName, Service> services = new LinkedHashMap<>();

  Delivery(Gms gms) {
    this.gms = gms;
  }

  synchronized boolean add(Listener listener) {
    for (Listener l : listeners) if (l.binder() == listener.binder()) return false;
    listeners.add(listener);
    return true;
  }

  synchronized boolean remove(IBinder binder) {
    return listeners.removeIf(l -> l.binder() == binder);
  }

  /** The client disconnected: its listeners go with it. */
  synchronized void removeOwner(Object owner) {
    listeners.removeIf(l -> l.owner() == owner);
  }

  synchronized int listeners(String action) {
    int n = 0;
    for (Listener l : listeners) for (IntentFilter f : l.filters()) if (f.hasAction(action)) {
      n++;
      break;
    }
    return n;
  }

  private synchronized List<Listener> matching(String action, Uri uri, String channel) {
    List<Listener> matching = new ArrayList<>();
    for (Listener l : listeners) if (l.matches(action, uri, channel)) matching.add(l);
    return matching;
  }

  /**
   * One event to everyone it matches: {@code args} writes the transaction's arguments, once per receiver. Returns how
   * many were told (added listeners and manifest services).
   */
  int event(String action, Uri uri, String channel, int code, Consumer<Parcel> args) {
    List<Listener> added = matching(action, uri, channel);
    for (Listener l : added) gms.reply(() -> send(l.binder(), code, args));
    List<ComponentName> manifest = services(action, uri);
    for (ComponentName name : manifest) toService(name, action, uri, binder -> send(binder, code, args));
    return added.size() + manifest.size();
  }

  /**
   * A request is answered by one handler: the first RpcService added for it, else the first manifest service that takes
   * it. False if the app has none.
   */
  boolean request(Uri uri, Consumer<Parcel> args) {
    List<Listener> added = matching(REQUEST, uri, null);
    if (!added.isEmpty()) {
      gms.reply(() -> send(added.getFirst().binder(), ON_REQUEST, args));
      return true;
    }
    List<ComponentName> manifest = services(REQUEST, uri);
    if (manifest.isEmpty()) return false;
    toService(manifest.getFirst(), REQUEST, uri, binder -> send(binder, ON_REQUEST, args));
    return true;
  }

  /** The node events, which only the old catch-all BIND_LISTENER filter receives. */
  void peers(Uri uri, int code, Consumer<Parcel> args) {
    for (ComponentName name : query(new Intent(ALL_EVENTS))) {
      toService(name, ALL_EVENTS, uri, binder -> send(binder, code, args));
    }
  }

  private List<ComponentName> services(String action, Uri uri) {
    List<ComponentName> names = query(new Intent(action, uri));
    for (ComponentName name : query(new Intent(ALL_EVENTS))) if (!names.contains(name)) names.add(name);
    return names;
  }

  private List<ComponentName> query(Intent intent) {
    if (!Availability.runs(gms)) return List.of();  // `gms availability`: Play services binds nobody
    PackageManager pm = gms.app().getPackageManager();
    List<ComponentName> names = new ArrayList<>();
    for (ResolveInfo info : pm.queryIntentServices(intent.setPackage(gms.app().getPackageName()), 0)) {
      names.add(new ComponentName(info.serviceInfo.packageName, info.serviceInfo.name));
    }
    return names;
  }

  private void toService(ComponentName name, String action, Uri uri, Consumer<IBinder> call) {
    gms.onMain(() -> {
      Service service = services.get(name);
      if (service == null) {
        Service made = new Service(new ServiceConnection() {
          @Override
          public void onServiceConnected(ComponentName component, IBinder binder) {
            Service s = services.get(name);
            if (s == null || s.connection != this) return;
            s.binder = binder;
            for (Consumer<IBinder> c : s.waiting) gms.reply(() -> c.accept(binder));
            s.waiting.clear();
          }

          @Override
          public void onServiceDisconnected(ComponentName component) {
            Service s = services.get(name);
            if (s != null && s.connection == this) unbind(name);
          }

          @Override
          public void onNullBinding(ComponentName component) {
            gms.log("wear", name.getShortClassName() + " returns no binder for " + action + ": the event is dropped");
            unbind(name);
          }
        });
        Intent intent = new Intent(action, ALL_EVENTS.equals(action) ? null : uri).setComponent(name);
        if (!gms.app().bindService(intent, made.connection, Context.BIND_AUTO_CREATE)) {
          gms.log("wear", "cannot bind " + name.getShortClassName() + " for " + action);
          return;
        }
        services.put(name, service = made);
      }
      if (service.binder != null) {
        IBinder binder = service.binder;
        gms.reply(() -> call.accept(binder));
      } else {
        service.waiting.add(call);
      }
      if (service.idle != null) main.removeCallbacks(service.idle);
      service.idle = () -> unbind(name);
      main.postDelayed(service.idle, IDLE_MS);
    });
  }

  private void unbind(ComponentName name) {
    Service service = services.remove(name);
    if (service == null) return;
    if (service.idle != null) main.removeCallbacks(service.idle);
    gms.app().unbindService(service.connection);
  }

  /** As a call from Play services: WearableListenerService answers its uid alone. */
  private void send(IBinder to, int code, Consumer<Parcel> args) {
    Parcel data = Wire.call(LISTENER);
    args.accept(data);
    int uid;
    try {
      uid = gms.app().getPackageManager().getPackageUid(GmsGate.GMS, 0);
    } catch (PackageManager.NameNotFoundException e) {
      gms.log("wear", "Play services is missing: an event was not delivered");
      data.recycle();
      return;
    }
    ShadowBinder.CallingIdentity before = ShadowBinder.setCallingIdentityForCurrentThread(
        ShadowBinder.CallingIdentity.newBuilder().setUid(uid).build());
    try {
      Wire.send(to, code, data);
    } finally {
      ShadowBinder.setCallingIdentityForCurrentThread(before);
    }
  }
}
