package dev.apksim;

import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ContentResolver;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.robolectric.shadows.ShadowLocationManager;

/**
 * The device's location, as the iOS Simulator's Features > Location sets it: a fixed point, a moving route (run,
 * bicycle ride, freeway drive, or a GPX track), or none. Fixes go to the GPS, network and fused providers once a
 * second while moving. `location off` turns the device's location setting off (as `settings put secure location_mode 0`
 * does): the providers are disabled and no fix is sent until it is on again. `location accuracy off` turns Google
 * Location Accuracy off ({@link #ACCURACY_SETTING}): no network location, so the network provider is disabled. Play services' FusedLocationProviderClient reads the fused provider's with
 * --play-services sim (dev.apksim.gms.location), and nothing of it without.
 */
public final class LocationSim {
  /**
   * Google Location Accuracy, a switch of its own beside the location setting; on when unset. A device keeps it in Play
   * services, which no app can read directly: here it is a secure setting of apksim's, so that it is kept, observed and
   * set (`--setting`, `settings put`) as the location setting is.
   */
  public static final String ACCURACY_SETTING = "apksim_location_accuracy";
  /** Apple Park, as the Simulator's default custom location; routes loop around it. */
  private static final double HOME_LAT = 37.3349;
  private static final double HOME_LNG = -122.0090;
  private static final String[] PROVIDERS = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER};
  private static final long PERIOD_MS = 1000;

  private final LocationManager manager;
  private final ShadowLocationManager shadow;
  private List<double[]> route;  // lat, lng, seconds from start
  private double[] fixed;  // a custom location, reported again every second like a stationary GPS
  private double routeSeconds;
  private long routeStart;
  /**
   * The uptime of the last fix. A new location or route sets it a period back, so that its first fix is sent at once,
   * in the first second of uptime too: a launch with --location has a last known location before the first activity.
   */
  private long lastFix;
  /** After `location none`: the providers stay disabled when the location setting is turned back on. */
  private boolean none;
  private final ContentResolver resolver;
  /** The location setting, and whether there is network location, as the providers last followed them. */
  private boolean enabled = true;
  private boolean networkEnabled = true;

  /** Whether Google Location Accuracy is on, whatever the location setting is. */
  public static boolean accuracy(ContentResolver resolver) {
    return Settings.Secure.getInt(resolver, ACCURACY_SETTING, 1) != 0;
  }

  LocationSim(Application app) {
    manager = app.getSystemService(LocationManager.class);
    shadow = shadowOf(manager);
    resolver = app.getContentResolver();
    // Whoever changes a switch (`location off`, adb's `settings put`, the Play services settings dialog).
    ContentObserver switches = new ContentObserver(new Handler(Looper.getMainLooper())) {
      @Override
      public void onChange(boolean selfChange) {
        switched();
      }

      // Robolectric's instrumented ContentObserver has this, which javac does not see.
      public Object $$robo$getData() {
        try {
          return ContentObserver.class.getField("__robo_data__").get(this);
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(e);
        }
      }
    };
    resolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.LOCATION_MODE), false, switches);
    resolver.registerContentObserver(Settings.Secure.getUriFor(ACCURACY_SETTING), false, switches);
    switched();  // as --setting gave them
    String start = System.getProperty("apksim.location");  // --location LAT,LNG
    if (start != null) run(("location " + start).split(" "));
  }

  void tick() {
    if (route == null && fixed == null) return;
    long now = SystemClock.uptimeMillis();
    if (now - lastFix < PERIOD_MS) return;
    lastFix = now;
    if (fixed != null) {
      send(fix(fixed[0], fixed[1]));
      return;
    }
    double t = ((now - routeStart) / 1000.0) % routeSeconds;
    for (int i = 1; i < route.size(); i++) {
      double[] a = route.get(i - 1);
      double[] b = route.get(i);
      if (t > b[2]) continue;
      double f = b[2] == a[2] ? 0 : (t - a[2]) / (b[2] - a[2]);
      Location l = fix(a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f);
      float[] d = new float[2];
      Location.distanceBetween(a[0], a[1], b[0], b[1], d);
      l.setSpeed((float) (d[0] / Math.max(0.001, b[2] - a[2])));
      l.setBearing(d[1] < 0 ? d[1] + 360 : d[1]);
      send(l);
      return;
    }
  }

  /**
   * The providers follow the switches: all disabled while the location setting is off, the network provider while
   * accuracy is too, and the position back at once when one is turned on.
   */
  private void switched() {
    boolean on = manager.isLocationEnabled();
    boolean network = on && accuracy(resolver);
    if (on == enabled && network == networkEnabled) return;
    enabled = on;
    networkEnabled = network;
    if (none) return;
    for (String p : PROVIDERS) shadow.setProviderEnabled(p, p.equals(LocationManager.NETWORK_PROVIDER) ? network : on);
    if (on) {
      lastFix = -PERIOD_MS;
      tick();
    }
  }

  /**
   * location LAT LNG | location run|bike|drive | location gpx FILE | location none | location off|on |
   * location accuracy [on|off] | location (current).
   */
  String run(String[] a) {
    String op = a.length > 1 ? a[1] : "";
    switch (op) {
      case "" -> {
        if (!manager.isLocationEnabled()) return "off";
        Location l = ShadowSimLocationManager.exactLastKnown(manager, LocationManager.GPS_PROVIDER);
        return l == null ? "none" : String.format(Locale.ROOT, "%.6f, %.6f%s", l.getLatitude(), l.getLongitude(), route == null ? "" : " (moving)");
      }
      case "off", "on" -> {
        shadow.setLocationEnabled(op.equals("on"));
        switched();  // now, not at the observer's turn: the next command sees it
        return "ok";
      }
      case "accuracy" -> {
        if (a.length == 2) return accuracy(resolver) ? "on" : "off";
        if (a.length != 3 || !a[2].equals("on") && !a[2].equals("off")) return "usage: location accuracy [on|off]";
        Settings.Secure.putInt(resolver, ACCURACY_SETTING, a[2].equals("on") ? 1 : 0);
        switched();
        return "ok";
      }
      case "none" -> {
        route = null;
        fixed = null;
        none = true;
        for (String p : PROVIDERS) shadow.setProviderEnabled(p, false);
        shadow.setLastKnownLocation(LocationManager.PASSIVE_PROVIDER, null);
        moving(null);
        return "ok";
      }
      case "run", "bike", "drive" -> {
        // A loop around Apple Park at running (3 m/s), cycling (6 m/s) or freeway (30 m/s) speed.
        double speed = op.equals("run") ? 3 : op.equals("bike") ? 6 : 30;
        double radius = op.equals("drive") ? 4000 : 800;
        List<double[]> points = new ArrayList<>();
        double circumference = 2 * Math.PI * radius;
        for (int i = 0; i <= 72; i++) {
          double ang = 2 * Math.PI * i / 72;
          double lat = HOME_LAT + radius * Math.cos(ang) / 111_320.0;
          double lng = HOME_LNG + radius * Math.sin(ang) / (111_320.0 * Math.cos(Math.toRadians(HOME_LAT)));
          points.add(new double[] {lat, lng, circumference * i / 72 / speed});
        }
        String started = start(points);
        moving(op);
        return started;
      }
      case "gpx" -> {
        if (a.length < 3) return "usage: location gpx FILE";
        try {
          String started = start(readGpx(Path.of(a[2])));
          if (GmsGate.on() && started.startsWith("moving")) dev.apksim.gms.location.ActivityCommand.forgetRoute();
          return started;
        } catch (java.io.IOException | RuntimeException e) {
          return "cannot read " + a[2] + ": " + e.getMessage();
        }
      }
      default -> {
        // location 51.5007 -0.1246, or "51.5007, -0.1246" as the menu's text field gives it
        String[] parts = String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length)).split("[,\\s]+");
        try {
          double[] point = {Double.parseDouble(parts[0]), Double.parseDouble(parts[1])};
          route = null;
          fixed = point;
          none = false;
          lastFix = -PERIOD_MS;
          tick();
          sayIfOff();
          moving(null);
          return "ok";
        } catch (RuntimeException e) {
          return "usage: location LAT LNG | run | bike | drive | gpx FILE | none | off | on | accuracy [on|off]";
        }
      }
    }
  }

  /** A built-in route started ("run", "bike", "drive") or gave way to a position (null): `gms activity routes on`. */
  private static void moving(String route) {
    if (GmsGate.on()) dev.apksim.gms.location.ActivityCommand.route(route);
  }

  private String start(List<double[]> points) {
    if (points.size() < 2) return "a route needs at least two points";
    none = false;
    route = points;
    fixed = null;
    routeSeconds = Math.max(1, points.get(points.size() - 1)[2]);
    routeStart = SystemClock.uptimeMillis();
    lastFix = -PERIOD_MS;
    tick();
    sayIfOff();
    return String.format(Locale.ROOT, "moving: %d points, %.0f s a loop", points.size(), routeSeconds);
  }

  /** A position or route given with the setting off (which the data slot may hold from an earlier run) goes nowhere. */
  private void sayIfOff() {
    if (!manager.isLocationEnabled()) {
      System.err.println("apksim: the location setting is off, so the app gets no location: `location on` turns it on");
    }
  }

  /**
   * `location LAT LNG|off|on` in a test run, where no LocationSim ticks or follows the switches: one fix from every
   * provider, or the setting with the providers at once.
   */
  static String testRun(Application app, String[] a) {
    LocationManager manager = app.getSystemService(LocationManager.class);
    ShadowLocationManager shadow = shadowOf(manager);
    String op = a.length > 1 ? a[1] : "";
    if (op.equals("on") || op.equals("off")) {
      boolean on = op.equals("on");
      shadow.setLocationEnabled(on);
      for (String p : PROVIDERS) {
        shadow.setProviderEnabled(p,
            on && (!p.equals(LocationManager.NETWORK_PROVIDER) || accuracy(app.getContentResolver())));
      }
      return "ok";
    }
    try {
      Location l = fix(Double.parseDouble(op), Double.parseDouble(a[2]));
      if (!manager.isLocationEnabled()) return "ok";
      for (String p : PROVIDERS) {
        shadow.setProviderEnabled(p, true);
        Location copy = new Location(l);
        copy.setProvider(p);
        shadow.simulateLocation(copy);
      }
      return "ok";
    } catch (RuntimeException e) {
      return "usage in a test run: location LAT LNG | off | on";
    }
  }

  private void send(Location l) {
    if (!manager.isLocationEnabled()) return;  // the position is kept for when the setting is on again
    for (String p : PROVIDERS) {
      if (!networkEnabled && p.equals(LocationManager.NETWORK_PROVIDER)) continue;
      shadow.setProviderEnabled(p, true);
      Location copy = new Location(l);
      copy.setProvider(p);
      shadow.simulateLocation(copy);
    }
  }

  private static Location fix(double lat, double lng) {
    Location l = new Location(LocationManager.GPS_PROVIDER);
    l.setLatitude(lat);
    l.setLongitude(lng);
    l.setAccuracy(5);
    l.setTime(System.currentTimeMillis());
    l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
    return l;
  }

  /** Track points with their times (or 1 s apart when the file has none). */
  private static List<double[]> readGpx(Path file) throws java.io.IOException {
    String xml = Files.readString(file);
    Matcher m = Pattern.compile("<trkpt[^>]*lat=\"([-0-9.]+)\"[^>]*lon=\"([-0-9.]+)\"[^>]*>(.*?)</trkpt>|<trkpt[^>]*lon=\"([-0-9.]+)\"[^>]*lat=\"([-0-9.]+)\"[^>]*>(.*?)</trkpt>", Pattern.DOTALL).matcher(xml);
    Pattern time = Pattern.compile("<time>([^<]+)</time>");
    List<double[]> out = new ArrayList<>();
    Long t0 = null;
    while (m.find()) {
      boolean latFirst = m.group(1) != null;
      double lat = Double.parseDouble(latFirst ? m.group(1) : m.group(5));
      double lng = Double.parseDouble(latFirst ? m.group(2) : m.group(4));
      Matcher tm = time.matcher(latFirst ? m.group(3) : m.group(6));
      double seconds = out.size();
      if (tm.find()) {
        long ms = java.time.Instant.parse(tm.group(1)).toEpochMilli();
        if (t0 == null) t0 = ms;
        seconds = (ms - t0) / 1000.0;
      }
      out.add(new double[] {lat, lng, seconds});
    }
    return out;
  }
}
