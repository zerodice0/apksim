package dev.apksim.gmsfixture;

import android.Manifest;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Looper;
import android.os.SystemClock;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.ResolvableApiException;
import com.google.android.gms.location.ActivityRecognition;
import com.google.android.gms.location.ActivityRecognitionClient;
import com.google.android.gms.location.ActivityRecognitionResult;
import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionEvent;
import com.google.android.gms.location.ActivityTransitionRequest;
import com.google.android.gms.location.ActivityTransitionResult;
import com.google.android.gms.location.CurrentLocationRequest;
import com.google.android.gms.location.DetectedActivity;
import com.google.android.gms.location.DeviceOrientation;
import com.google.android.gms.location.DeviceOrientationListener;
import com.google.android.gms.location.DeviceOrientationRequest;
import com.google.android.gms.location.FusedOrientationProviderClient;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingClient;
import com.google.android.gms.location.GeofencingEvent;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.Granularity;
import com.google.android.gms.location.LocationAvailability;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationListener;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.LocationSettingsRequest;
import com.google.android.gms.location.LocationSettingsStates;
import com.google.android.gms.location.Priority;
import com.google.android.gms.location.SleepClassifyEvent;
import com.google.android.gms.location.SleepSegmentEvent;
import com.google.android.gms.location.SleepSegmentRequest;
import com.google.android.gms.tasks.CancellationTokenSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Asks for the permission if it is missing, then calls the three reads whatever the answer. The settings check and its
 * dialog, the other forms of the API, geofences, activity recognition, sleep, device orientation and mock mode are
 * buttons of their own.
 */
final class LocationScreen extends Screen {
  private static final int PERMISSION = 1;
  private static final int UPDATES = 2;
  private static final int SETTINGS = 3;
  private static final String PENDING = "dev.apksim.gmsfixture.LOCATION";
  private static final String FENCE = "dev.apksim.gmsfixture.GEOFENCE";
  private static final String ACTIVITY = "dev.apksim.gmsfixture.ACTIVITY";
  private static final String TRANSITION = "dev.apksim.gmsfixture.TRANSITION";
  private static final String SLEEP = "dev.apksim.gmsfixture.SLEEP";

  private final FusedLocationProviderClient client;
  private final GeofencingClient geofencing;
  private final ActivityRecognitionClient recognition;
  private final List<BroadcastReceiver> events = new ArrayList<>();
  private final CancellationTokenSource cancel = new CancellationTokenSource();
  private LocationCallback callback;
  private final LocationListener listener = counted("location.listener");
  private final LocationListener balanced = counted("location.balanced");
  private android.location.LocationListener framework;
  private final LocationListener[] limited = {
    counted("location.max"), counted("location.duration"), counted("location.interval")
  };
  private final List<LocationListener> subscribed = new ArrayList<>();
  private BroadcastReceiver receiver;
  private final FusedOrientationProviderClient orientation;
  private DeviceOrientationListener orientationListener;
  private boolean sleepReceiver;

  LocationScreen(MainActivity activity) {
    super(activity);
    client = LocationServices.getFusedLocationProviderClient(activity);
    geofencing = LocationServices.getGeofencingClient(activity);
    recognition = ActivityRecognition.getClient(activity);
    orientation = LocationServices.getFusedOrientationProviderClient(activity);
  }

  @Override
  void open() {
    activity.columns = 3;
    activity.button("run location", this::run);
    activity.button("request permission", this::request);
    activity.button("check settings",
        () -> checkSettings("location.settings", Priority.PRIORITY_HIGH_ACCURACY));
    activity.button("listen", () -> subscribe(builder(1000).build(), listener));
    activity.button("limited", this::limited);
    activity.button("availability", this::availability);
    activity.button("flush", this::flush);
    activity.button("pending intent", this::startPending);
    activity.button("remove pending", this::stopPending);
    activity.button("geofence", this::addGeofences);
    activity.button("remove fence ids", () -> report("location.geofence removed",
        geofencing.removeGeofences(List.of("home"))));
    activity.button("remove fences", () -> report("location.geofence removed",
        geofencing.removeGeofences(broadcast(FENCE, 3))));
    activity.button("activity updates", this::activityUpdates);
    activity.button("activity transitions", this::activityTransitions);
    activity.button("remove activity", this::removeActivity);
    activity.button("mock", this::mock);
    activity.button("mock off", this::mockOff);
    activity.button("granularity", this::granularity);
    activity.button("lasting geofence", this::addLastingGeofence);
    activity.button("location state", this::locationState);
    activity.button("resolve settings", this::resolveSettings);
    activity.button("sleep on", () -> sleep(SleepSegmentRequest.getDefaultSleepSegmentRequest()));
    activity.button("classify only", () -> sleep(new SleepSegmentRequest(SleepSegmentRequest.CLASSIFY_EVENTS_ONLY)));
    activity.button("sleep off", () -> report("sleep.removed ok",
        recognition.removeSleepSegmentUpdates(broadcast(SLEEP, 7))));
    activity.button("orientation on", this::startOrientation);
    activity.button("orientation off", this::stopOrientation);
    activity.button("balanced", this::balanced);
    activity.button("framework", this::framework);
    activity.button("slow geofence", this::addSlowGeofence);
    activity.button("dwell geofence", this::addDwellGeofence);
    for (int metres : new int[] {150, 90, 230, 320}) {
      activity.button("mock " + metres + "m", () -> mockNorth(metres, 100));
    }
    activity.button("mock sharp", () -> mockNorth(150, 3));
    activity.button("check passive", () -> checkSettings("location.passive", Priority.PRIORITY_PASSIVE));
    activity.button("slow updates", this::slowUpdates);
    activity.button("cancelled geofence", this::addCancelledGeofence);
    activity.button("later cancelled geofence", this::addLaterCancelledGeofence);
    activity.button("changed extras", this::addChangedGeofence);
    activity.button("brief lasting geofence", this::addBriefGeofence);
    activity.button("receiver activity", this::receiverActivity);
    activity.button("unsaved geofences", this::addUnsavedGeofences);
    activity.button("binder intent", () -> activity.getIntent().putExtra("binder", binder()));
    activity.button("restart app", this::restart);
    if (granted()) run();
    else request();
  }

  private boolean granted() {
    return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        || activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
  }

  private void request() {
    activity.requestPermissions(
        new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION},
        PERMISSION);
  }

  @Override
  void onPermissions(int requestCode, int[] grantResults) {
    if (requestCode == PERMISSION) run();
  }

  private void run() {
    Report.line("location.permission", granted() ? "granted" : "denied");
    stop();
    try {
      client.getLastLocation()
          .addOnSuccessListener(location -> Report.line("location.last", describe(location)))
          .addOnFailureListener(e -> Report.failure("location.last", e));
    } catch (RuntimeException e) {
      Report.failure("location.last", e);
    }
    try {
      client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancel.getToken())
          .addOnSuccessListener(location -> Report.line("location.current", describe(location)))
          .addOnFailureListener(e -> Report.failure("location.current", e));
    } catch (RuntimeException e) {
      Report.failure("location.current", e);
    }
    updates();
  }

  private static LocationSettingsRequest settingsRequest(int priority) {
    return new LocationSettingsRequest.Builder()
        .addLocationRequest(new LocationRequest.Builder(priority, 1000).build())
        .build();
  }

  /** Updates and one current location at balanced priority, which rely on network location. */
  private void balanced() {
    subscribe(new LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 1000).build(), balanced);
    client.getCurrentLocation(new CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY).setDurationMillis(2000).build(), null)
        .addOnSuccessListener(location -> Report.line("location.balancedCurrent", describe(location)))
        .addOnFailureListener(e -> Report.failure("location.balancedCurrent", e));
  }

  /** The settings check, and with what it offers when it fails, the dialog. */
  private void resolveSettings() {
    LocationServices.getSettingsClient(activity)
        .checkLocationSettings(settingsRequest(Priority.PRIORITY_HIGH_ACCURACY))
        .addOnSuccessListener(response -> Report.line("location.resolve", "not needed"))
        .addOnFailureListener(e -> {
          if (!(e instanceof ResolvableApiException)) {
            Report.failure("location.resolve", e);
            return;
          }
          Report.line("location.resolve", "required code=" + ((ApiException) e).getStatusCode());
          try {
            ((ResolvableApiException) e).startResolutionForResult(activity, SETTINGS);
          } catch (IntentSender.SendIntentException failed) {
            Report.failure("location.resolve", failed);
          }
        });
  }

  @Override
  void onResult(int requestCode, int resultCode, Intent data) {
    if (requestCode != SETTINGS) return;
    LocationSettingsStates states = data == null ? null : LocationSettingsStates.fromIntent(data);
    Report.line("location.resolved", (resultCode == android.app.Activity.RESULT_OK ? "ok" : "canceled")
        + (states == null ? "" : " location=" + states.isLocationUsable() + " gps=" + states.isGpsUsable()
            + " network=" + states.isNetworkLocationUsable() + " present=" + states.isLocationPresent()));
  }

  /** What the framework's LocationManager says of the switch, and what Play services says of accuracy. */
  private void locationState() {
    LocationManager manager = activity.getSystemService(LocationManager.class);
    Location last = null;
    try {
      last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
    } catch (RuntimeException e) {
      Report.failure("location.framework", e);
    }
    Report.line("location.state", "enabled=" + manager.isLocationEnabled()
        + " gps=" + manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        + " network=" + manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        + " fused=" + manager.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        + " last=" + (last == null ? "null" : "set"));
    LocationServices.getSettingsClient(activity).isGoogleLocationAccuracyEnabled()
        .addOnSuccessListener(v -> Report.line("location.accuracy", String.valueOf(v)))
        .addOnFailureListener(e -> Report.failure("location.accuracy", e));
  }

  private void sleep(SleepSegmentRequest request) {
    if (!sleepReceiver) {
      sleepReceiver = true;
      on(SLEEP, intent -> {
        for (SleepSegmentEvent each : SleepSegmentEvent.extractEvents(intent)) {
          Report.line("sleep.segment", "minutes=" + each.getSegmentDurationMillis() / 60_000 + " status="
              + each.getStatus() + " recent=" + recent(each.getEndTimeMillis()));
        }
        for (SleepClassifyEvent each : SleepClassifyEvent.extractEvents(intent)) {
          Report.line("sleep.classify", "confidence=" + each.getConfidence() + " motion=" + each.getMotion()
              + " light=" + each.getLight() + " recent=" + recent(each.getTimestampMillis()));
        }
      });
    }
    try {
      report("sleep.updates requested", recognition.requestSleepSegmentUpdates(broadcast(SLEEP, 7), request));
    } catch (RuntimeException e) {
      Report.failure("sleep.updates", e);
    }
  }

  private static boolean recent(long millis) {
    return Math.abs(System.currentTimeMillis() - millis) < 60_000;
  }

  /** A line for each new pose, and one once five orientations came. */
  private void startOrientation() {
    stopOrientation();
    orientationListener = new DeviceOrientationListener() {
      private String last;
      private int count;
      private long lastNanos;

      @Override
      public void onDeviceOrientationChanged(DeviceOrientation o) {
        float[] q = o.getAttitude();
        String pose = String.format(Locale.US, "heading=%.0f attitude=%.2f,%.2f,%.2f,%.2f error=%.0f",
            o.getHeadingDegrees(), q[0], q[1], q[2], q[3], o.getHeadingErrorDegrees());
        if (!pose.equals(last)) Report.line("orientation.value", pose);
        last = pose;
        if (o.getElapsedRealtimeNs() > lastNanos && ++count == 5) Report.line("orientation.stream", "5");
        lastNanos = o.getElapsedRealtimeNs();
      }
    };
    report("orientation.updates requested", orientation.requestOrientationUpdates(
        new DeviceOrientationRequest.Builder(DeviceOrientationRequest.OUTPUT_PERIOD_DEFAULT).build(),
        activity.getMainExecutor(), orientationListener));
  }

  private void stopOrientation() {
    if (orientationListener == null) return;
    report("orientation.removed ok", orientation.removeOrientationUpdates(orientationListener));
    orientationListener = null;
  }

  private void checkSettings(String item, int priority) {
    LocationSettingsRequest request = settingsRequest(priority);
    try {
      LocationServices.getSettingsClient(activity).checkLocationSettings(request)
          .addOnSuccessListener(response -> {
            LocationSettingsStates states = response.getLocationSettingsStates();
            Report.line(item, "ok location=" + states.isLocationUsable()
                + " network=" + states.isNetworkLocationUsable());
          })
          .addOnFailureListener(e -> {
            if (e instanceof ResolvableApiException) {  // R8 renames the class: said by the fixture
              Report.line(item, "resolvable code=" + ((ApiException) e).getStatusCode());
            } else {
              Report.failure(item, e);
            }
          });
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void updates() {
    LocationCallback first = new LocationCallback() {
      private int count;

      @Override
      public void onLocationAvailability(LocationAvailability availability) {
        Report.line("location.callbackAvailability", String.valueOf(availability.isLocationAvailable()));
      }

      @Override
      public void onLocationResult(LocationResult result) {
        for (Location location : result.getLocations()) {
          if (count == UPDATES) return;
          Report.line("location.update", ++count + " " + describe(location));
        }
        if (count == UPDATES) stop();
      }
    };
    callback = first;
    try {
      client.requestLocationUpdates(
              new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000).build(), first,
              Looper.getMainLooper())
          .addOnSuccessListener(v -> Report.line("location.updates", "requested"))
          .addOnFailureListener(e -> Report.failure("location.updates", e));
    } catch (RuntimeException e) {
      Report.failure("location.updates", e);
    }
  }

  private static LocationRequest.Builder builder(long intervalMillis) {
    return new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMillis)
        .setMinUpdateIntervalMillis(Math.min(intervalMillis, 500));
  }

  /** "ITEM N t=MILLIS ok lat=... lng=...", MILLIS the fix's own time since boot. */
  private static LocationListener counted(String item) {
    int[] count = {0};
    return location -> Report.line(item, ++count[0] + " " + at(location));
  }

  private static String at(Location location) {
    return "t=" + location.getElapsedRealtimeNanos() / 1_000_000 + " " + describe(location);
  }

  private void subscribe(LocationRequest request, LocationListener to) {
    subscribed.add(to);
    client.requestLocationUpdates(request, to, Looper.getMainLooper())
        .addOnFailureListener(e -> Report.failure("location.subscribe", e));
  }

  /** Three listeners: at most 2 updates, for 4.5 seconds, and at least 3 seconds apart. */
  private void limited() {
    subscribe(builder(1000).setMaxUpdates(2).build(), limited[0]);
    subscribe(builder(1000).setDurationMillis(4500).build(), limited[1]);
    subscribe(builder(3000).build(), limited[2]);
  }

  private void availability() {
    client.getLocationAvailability()
        .addOnSuccessListener(a -> Report.line("location.availability", String.valueOf(a.isLocationAvailable())))
        .addOnFailureListener(e -> Report.failure("location.availability", e));
  }

  private void flush() {
    client.flushLocations()
        .addOnSuccessListener(v -> Report.line("location.flush", "ok"))
        .addOnFailureListener(e -> Report.failure("location.flush", e));
  }

  private PendingIntent broadcast(String action, int code) {
    return PendingIntent.getBroadcast(activity.getApplicationContext(), code,
        new Intent(action).setPackage(activity.getPackageName()),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  private void on(String action, java.util.function.Consumer<Intent> received) {
    BroadcastReceiver each = new BroadcastReceiver() {
      @Override
      public void onReceive(Context context, Intent intent) {
        received.accept(intent);
      }
    };
    events.add(each);
    activity.registerReceiver(each, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
  }

  private static <T> void report(String line, com.google.android.gms.tasks.Task<T> task) {
    String item = line.substring(0, line.indexOf(' '));
    task.addOnSuccessListener(v -> Report.line(item, line.substring(item.length() + 1)))
        .addOnFailureListener(e -> Report.failure(item, e));
  }

  private boolean fenceReceiver;

  private static Geofence.Builder fence(String id) {
    return new Geofence.Builder().setRequestId(id).setCircularRegion(37.5665, 126.9780, 200);
  }

  private void listenForFences() {
    if (!fenceReceiver) {
      fenceReceiver = true;
      on(FENCE, intent -> {
        GeofencingEvent event = GeofencingEvent.fromIntent(intent);
        if (event == null || event.hasError()) {
          Report.line("location.fence", "error " + (event == null ? "no event" : event.getErrorCode()));
          return;
        }
        int transition = event.getGeofenceTransition();
        StringBuilder ids = new StringBuilder();
        for (Geofence each : event.getTriggeringGeofences()) {
          if (ids.length() > 0) ids.append(',');
          ids.append(each.getRequestId());
        }
        Report.line("location.fence", (transition == Geofence.GEOFENCE_TRANSITION_ENTER ? "ENTER "
            : transition == Geofence.GEOFENCE_TRANSITION_EXIT ? "EXIT "
            : transition == Geofence.GEOFENCE_TRANSITION_DWELL ? "DWELL " : transition + " ")
            + ids + " " + describe(event.getTriggeringLocation()));
      });
    }
  }

  private void add(String item, GeofencingRequest request) {
    listenForFences();
    try {
      report(item + " added", geofencing.addGeofences(request, broadcast(FENCE, 3)));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  /** "slow", entered and left as "home" is, but reported 3 s after the fix. */
  private void addSlowGeofence() {
    add("location.slow", new GeofencingRequest.Builder()
        .addGeofence(fence("slow")
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT)
            .setNotificationResponsiveness(3000)
            .build())
        .build());
  }

  /** "dwell", whose initial trigger is DWELL alone: added inside, its first event is DWELL after 1.5 s. */
  private void addDwellGeofence() {
    add("location.dwell", new GeofencingRequest.Builder()
        .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_DWELL)
        .addGeofence(fence("dwell")
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_DWELL)
            .setLoiteringDelay(1500)
            .build())
        .build());
  }

  /** A mock location this far north of the fences' centre, with this accuracy. */
  private void mockNorth(int metres, float accuracy) {
    Location there = new Location("mock");
    there.setLatitude(37.5665 + metres / 111_000.0);
    there.setLongitude(126.9780);
    there.setAccuracy(accuracy);
    report("location.mockMode on", client.setMockMode(true));
    report("location.mockSet ok", client.setMockLocation(there));
  }

  /** The framework's own last location, one current location, and updates of the GPS provider. */
  private void framework() {
    LocationManager manager = activity.getSystemService(LocationManager.class);
    attempt("framework.last", () ->
        Report.line("framework.last", describe(manager.getLastKnownLocation(LocationManager.GPS_PROVIDER))));
    attempt("framework.current", () -> manager.getCurrentLocation(LocationManager.GPS_PROVIDER, null,
        activity.getMainExecutor(), location -> Report.line("framework.current", describe(location))));
    if (framework != null) return;
    int[] count = {0};
    android.location.LocationListener updates =
        location -> Report.line("framework.update", ++count[0] + " " + at(location));
    attempt("framework.update", () -> {
      manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, updates, Looper.getMainLooper());
      framework = updates;
    });
  }

  /** What a call without the permission throws, as a line. */
  private static void attempt(String item, Runnable call) {
    try {
      call.run();
    } catch (SecurityException e) {
      Report.failure(item, e);
    }
  }

  /** "home" for good, and "brief" for 1.5 s, at the same place. */
  private void addGeofences() {
    listenForFences();
    GeofencingRequest request = new GeofencingRequest.Builder()
        .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
        .addGeofence(fence("home")
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT
                | Geofence.GEOFENCE_TRANSITION_DWELL)
            .setLoiteringDelay(2000)
            .build())
        .addGeofence(fence("brief")
            .setExpirationDuration(1500)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
            .build())
        .build();
    try {
      report("location.geofence added", geofencing.addGeofences(request, broadcast(FENCE, 3)));
    } catch (RuntimeException e) {
      Report.failure("location.geofence", e);
    }
  }

  /** To a manifest receiver, so events arrive after the activities were rebuilt too. */
  private PendingIntent toReceiver(int code, Intent intent) {
    return PendingIntent.getBroadcast(activity.getApplicationContext(), code,
        intent.setClass(activity.getApplicationContext(), FenceReceiver.class),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  /** A geofence of its own, kept when the screen closes: entering it is its one event. */
  private void receiverGeofence(String id, PendingIntent to, Runnable added) {
    GeofencingRequest request = new GeofencingRequest.Builder()
        .addGeofence(fence(id)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
            .build())
        .build();
    String item = "location." + id;
    try {
      geofencing.addGeofences(request, to)
          .addOnSuccessListener(v -> {
            added.run();
            Report.line(item, "added");
          })
          .addOnFailureListener(e -> Report.failure(item, e));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void addLastingGeofence() {
    receiverGeofence("lasting", toReceiver(6, new Intent()), () -> {});
  }

  /** Ended by cancelling its PendingIntent rather than by removing the geofence. */
  private void addCancelledGeofence() {
    PendingIntent to = toReceiver(8, new Intent());
    receiverGeofence("cancelled", to, to::cancel);
  }

  /** Cancelled two seconds after it was added: after apksim has kept it. */
  private void addLaterCancelledGeofence() {
    PendingIntent to = toReceiver(12, new Intent());
    receiverGeofence("later", to, () -> later(() -> {
      to.cancel();
      Report.line("location.later", "cancelled");
    }));
  }

  /** Its extras changed two seconds after it was added, as FLAG_UPDATE_CURRENT does for every holder. */
  private void addChangedGeofence() {
    receiverGeofence("changed", toReceiver(13, new Intent().putExtra("note", "first")), () -> later(() -> {
      toReceiver(13, new Intent().putExtra("note", "second"));
      Report.line("location.changed", "updated");
    }));
  }

  private static void later(Runnable r) {
    new android.os.Handler(Looper.getMainLooper()).postDelayed(r, 2000);
  }

  /** A geofence that expires after three seconds. */
  private void addBriefGeofence() {
    GeofencingRequest request = new GeofencingRequest.Builder()
        .addGeofence(fence("expiring")
            .setExpirationDuration(3000)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
            .build())
        .build();
    geofencing.addGeofences(request, toReceiver(14, new Intent()))
        .addOnSuccessListener(v -> Report.line("location.expiring", "added"))
        .addOnFailureListener(e -> Report.failure("location.expiring", e));
  }

  /** Activity updates a minute apart, transitions and sleep events, all to the manifest receiver. */
  private void receiverActivity() {
    try {
      report("activity.receiver updates", recognition.requestActivityUpdates(60_000, toReceiver(15, new Intent())));
      List<ActivityTransition> wanted = new ArrayList<>();
      wanted.add(new ActivityTransition.Builder().setActivityType(DetectedActivity.RUNNING)
          .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build());
      report("activity.receiver transitions", recognition.requestActivityTransitionUpdates(
          new ActivityTransitionRequest(wanted), toReceiver(16, new Intent())));
      report("activity.receiver sleep", recognition.requestSleepSegmentUpdates(toReceiver(17, new Intent()),
          SleepSegmentRequest.getDefaultSleepSegmentRequest()));
    } catch (RuntimeException e) {
      Report.failure("activity.receiver", e);
    }
  }

  private android.os.Messenger binder() {
    return new android.os.Messenger(new android.os.Handler(Looper.getMainLooper()));
  }

  /** Two whose PendingIntents no other process can be given: a Binder and a PendingIntent in the extras. */
  private void addUnsavedGeofences() {
    receiverGeofence("binder", toReceiver(9, new Intent().putExtra("messenger", binder())), () -> {});
    receiverGeofence("nested", toReceiver(10, new Intent().putExtra("reply", broadcast(PENDING, 11))), () -> {});
  }

  /** PendingIntent updates ten minutes apart: one at once. */
  private void slowUpdates() {
    LocationRequest request = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 600_000)
        .setMinUpdateIntervalMillis(600_000)
        .build();
    client.requestLocationUpdates(request, toReceiver(7, new Intent()))
        .addOnSuccessListener(v -> Report.line("location.slow", "requested"))
        .addOnFailureListener(e -> Report.failure("location.slow", e));
  }

  /** As restart helpers do: the launcher activity is started, then the process exits. */
  private void restart() {
    activity.startActivity(Intent.makeRestartActivityTask(activity.getComponentName()));
    Runtime.getRuntime().exit(0);
  }

  private static String activityName(int type) {
    switch (type) {
      case DetectedActivity.IN_VEHICLE: return "IN_VEHICLE";
      case DetectedActivity.ON_BICYCLE: return "ON_BICYCLE";
      case DetectedActivity.ON_FOOT: return "ON_FOOT";
      case DetectedActivity.STILL: return "STILL";
      case DetectedActivity.TILTING: return "TILTING";
      case DetectedActivity.WALKING: return "WALKING";
      case DetectedActivity.RUNNING: return "RUNNING";
      default: return "UNKNOWN";
    }
  }

  private boolean activityReceiver;

  private void activityUpdates() {
    if (!activityReceiver) {
      activityReceiver = true;
      on(ACTIVITY, intent -> {
        ActivityRecognitionResult result = ActivityRecognitionResult.extractResult(intent);
        if (result == null) {
          Report.line("activity.update", "no result");
          return;
        }
        DetectedActivity most = result.getMostProbableActivity();
        Report.line("activity.update", activityName(most.getType()) + " " + most.getConfidence());
      });
    }
    try {
      report("activity.updates requested", recognition.requestActivityUpdates(1000, broadcast(ACTIVITY, 4)));
    } catch (RuntimeException e) {
      Report.failure("activity.updates", e);
    }
  }

  private boolean transitionReceiver;

  private void activityTransitions() {
    if (!transitionReceiver) {
      transitionReceiver = true;
      on(TRANSITION, intent -> {
        ActivityTransitionResult result = ActivityTransitionResult.extractResult(intent);
        if (result == null) {
          Report.line("activity.transition", "no result");
          return;
        }
        StringBuilder line = new StringBuilder();
        for (ActivityTransitionEvent each : result.getTransitionEvents()) {
          if (line.length() > 0) line.append(' ');
          line.append(activityName(each.getActivityType())).append(
              each.getTransitionType() == ActivityTransition.ACTIVITY_TRANSITION_ENTER ? ":ENTER" : ":EXIT");
        }
        Report.line("activity.transition", line.toString());
      });
    }
    List<ActivityTransition> wanted = new ArrayList<>();
    for (int type : new int[] {DetectedActivity.STILL, DetectedActivity.WALKING, DetectedActivity.IN_VEHICLE}) {
      for (int transition : new int[] {
          ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT}) {
        wanted.add(new ActivityTransition.Builder().setActivityType(type).setActivityTransition(transition).build());
      }
    }
    try {
      report("activity.transitions requested", recognition.requestActivityTransitionUpdates(
          new ActivityTransitionRequest(wanted), broadcast(TRANSITION, 5)));
    } catch (RuntimeException e) {
      Report.failure("activity.transitions", e);
    }
  }

  private void removeActivity() {
    report("activity.removed updates", recognition.removeActivityUpdates(broadcast(ACTIVITY, 4)));
    report("activity.removed transitions", recognition.removeActivityTransitionUpdates(broadcast(TRANSITION, 5)));
  }

  /** Mock mode on, one mock location, then what the fused client and the framework's provider each say. */
  private void mock() {
    Location there = new Location("mock");
    there.setLatitude(48.8584);
    there.setLongitude(2.2945);
    there.setAccuracy(3);
    there.setTime(System.currentTimeMillis());
    there.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
    try {
      report("location.mock on", client.setMockMode(true));
      client.setMockLocation(there)
          .continueWithTask(set -> {
            if (!set.isSuccessful()) throw set.getException();
            return client.getLastLocation();
          })
          .addOnSuccessListener(location -> {
            Report.line("location.mocked",
                describe(location) + " mock=" + (location != null && location.isMock()));
            Location framework = activity.getSystemService(LocationManager.class)
                .getLastKnownLocation(LocationManager.GPS_PROVIDER);
            Report.line("location.framework", describe(framework));
          })
          .addOnFailureListener(e -> Report.failure("location.mocked", e));
    } catch (RuntimeException e) {
      Report.failure("location.mock", e);
    }
  }

  /** Mock mode off, after which a mock location is refused. */
  private void mockOff() {
    report("location.mock off", client.setMockMode(false));
    report("location.mockAfter set", client.setMockLocation(new Location("mock")));
  }

  /** getCurrentLocation at each granularity, with the accuracy it reports. */
  private void granularity() {
    String[] names = {"level", "coarse", "fine"};
    int[] values = {Granularity.GRANULARITY_PERMISSION_LEVEL, Granularity.GRANULARITY_COARSE,
        Granularity.GRANULARITY_FINE};
    for (int i = 0; i < names.length; i++) {
      String item = "location.granularity." + names[i];
      client.getCurrentLocation(new CurrentLocationRequest.Builder().setGranularity(values[i]).build(), null)
          .addOnSuccessListener(location -> Report.line(item, describe(location)
              + (location == null ? "" : " accuracy=" + Math.round(location.getAccuracy()))))
          .addOnFailureListener(e -> Report.failure(item, e));
    }
  }

  private PendingIntent pendingIntent() {
    return PendingIntent.getBroadcast(activity.getApplicationContext(), 1,
        new Intent(PENDING).setPackage(activity.getPackageName()),
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  /** Updates by broadcast, which go on while the app is in the background. */
  private void startPending() {
    if (receiver == null) {
      receiver = new BroadcastReceiver() {
        private int count;

        @Override
        public void onReceive(Context context, Intent intent) {
          LocationResult result = LocationResult.extractResult(intent);
          LocationAvailability availability = LocationAvailability.extractLocationAvailability(intent);
          if (availability != null) {
            Report.line("location.intentAvailability", String.valueOf(availability.isLocationAvailable()));
          }
          if (result == null && availability != null) return;  // the availability alone
          Report.line("location.intent", ++count + " " + (result == null ? "no result" : at(result.getLastLocation())));
        }
      };
      activity.registerReceiver(receiver, new IntentFilter(PENDING), Context.RECEIVER_NOT_EXPORTED);
    }
    client.requestLocationUpdates(builder(1000).build(), pendingIntent())
        .addOnSuccessListener(v -> Report.line("location.pending", "requested"))
        .addOnFailureListener(e -> Report.failure("location.pending", e));
  }

  private void stopPending() {
    client.removeLocationUpdates(pendingIntent())
        .addOnSuccessListener(v -> Report.line("location.pending", "removed"))
        .addOnFailureListener(e -> Report.failure("location.pending", e));
  }

  private static String describe(Location location) {
    if (location == null) return "null";
    return String.format(Locale.US, "ok lat=%.6f lng=%.6f provider=%s", location.getLatitude(),
        location.getLongitude(), location.getProvider());
  }

  private void stop() {
    if (callback != null) client.removeLocationUpdates(callback);
    callback = null;
  }

  @Override
  void close() {
    cancel.cancel();
    stop();
    for (LocationListener each : subscribed) client.removeLocationUpdates(each);
    subscribed.clear();
    if (receiver != null) {
      client.removeLocationUpdates(pendingIntent());
      activity.unregisterReceiver(receiver);
      receiver = null;
    }
    if (fenceReceiver) geofencing.removeGeofences(broadcast(FENCE, 3));
    if (activityReceiver) recognition.removeActivityUpdates(broadcast(ACTIVITY, 4));
    if (transitionReceiver) recognition.removeActivityTransitionUpdates(broadcast(TRANSITION, 5));
    if (sleepReceiver) recognition.removeSleepSegmentUpdates(broadcast(SLEEP, 7));
    stopOrientation();
    if (framework != null) activity.getSystemService(LocationManager.class).removeUpdates(framework);
    framework = null;
    fenceReceiver = activityReceiver = transitionReceiver = sleepReceiver = false;
    for (BroadcastReceiver each : events) activity.unregisterReceiver(each);
    events.clear();
  }
}
