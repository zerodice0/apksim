# Play services simulation (`--play-services sim`, `dev.apksim.gms`)

A stand-in for Google Play services (`com.google.android.gms`) and the Play Store (`com.android.vending`), off unless
asked. It answers where the app's own client libraries look: the two packages in the PackageManager, `bindService` to
them, their screens started for a result, and Credential Manager's `credential` system service. It references none of
Google's client classes (R8 renames them in an app): only the wire protocol, which R8 cannot rename (interface
descriptors, transaction codes, SafeParcelable field numbers), and framework types.

Nothing here reaches Google, and no result is a real one: there is no real account, signature or purchase.

## Switches

| Option | Values | Passed as | Default |
|---|---|---|---|
| `--play-services` | `off`, `sim` | `-Dapksim.playServices=sim` | off |
| `--fcm` | `off`, `local`, `real` | `-Dapksim.fcm=local\|real` | off |
| `--google-account` | `EMAIL[,NAME]` | `-Dapksim.googleAccount=` | none |
| `--billing` | `FILE\|JSON`, repeatable | `-Dapksim.billing.N=` (files as absolute paths) | none |

The launcher refuses the last three without `--play-services sim`, and `--fcm real` with `--instrument`,
`--network replay` or `--no-network`. All four `-D` names are in the launcher's warm list; **read them only after the
hand-off** (never in a `static final` or `StandbyWarmup`). serve, beam and mcp take `--play-services` and
`--google-account`, not `--fcm` or `--billing` (launch-options.tsv). An mcp session and the control port use
`gms fcm mode local` and `gms billing product add` instead. serve and beam tabs do not support `gms` commands (they are
not in the tabs' allow list): no FCM and no added Billing products there.

`dev.apksim.GmsGate` (JDK types only) is the one symbol code that runs for every app may touch:
`GmsGate.on()`, `GmsGate.fcm()` (`"off"`, `"local"`, `"real"`; off unless on), `GmsGate.GMS`, `GmsGate.VENDING`. Call
everything else as `if (GmsGate.on()) dev.apksim.gms.X.y(...)`, so that with the switch off no `dev.apksim.gms` class
loads and no thread starts.

## Where it hooks

| Hook | Code |
|---|---|
| Each launch and test, after the WebView stand-in and before the providers | `InstallState` → `Gms.install(app, SlotDevice.currentDir())` |
| `bindService`, `unbindService` (running instances and test runs) | `TestActivities.ShadowSimInstrumentation` → `GmsBinds`, after the app's own services |
| For-result starts that leave the app | `ActivityResults.outside` → `GmsActivities.start` |
| `ServiceManager` lookup of `credential` | `LazyBinderServices.onMiss` → `Gms.systemService` |
| `gms` control command | `DeviceControls` → `GmsCommands.run` |
| Settings flush (periodic and at exit) | `SlotDevice.flush` → `Gms.flush` |
| A recording's checkpoint | `FlightRecorder` leaves `<slot>.device/gms/private/` out; `gms` commands that change state are recorded |

`startIntentSenderForResult` needs no hook: Robolectric's `ShadowActivity` sends the PendingIntent through
`Instrumentation.execStartActivity`, so it reaches `Host.updateActivityStack` like `startActivityForResult` (checked
with a scratch app: in-app target, a target outside the app answered `RESULT_CANCELED`). Robolectric drops the fill-in
intent: a mutable PendingIntent's extras added by it are missing.

The Maps SDK's lookup of the two packages is still reported as a gap (`KnownGaps.playServicesLookup`): no map is drawn
either way.

`--instrument` test runs install the packages and serve binds, but start no screens: `GmsActivities` is reached from a
running instance's activity stack (`Host.updateActivityStack`) only. `gms` works there as a test's shell command
(`UiAutomation.executeShellCommand("apksim gms …")`, `AdbShell.testRunControl`), run on the main thread; each test
starts with an empty simulation.

## The packages (`GmsPackages`)

| | `com.google.android.gms` | `com.android.vending` |
|---|---|---|
| versionCode | 254730035 | 84731030 |
| signatures, signingInfo | Google's public release certificate (SHA-1 `38918a453d07199354f8b19af05ec6562ced5788`) | the same |
| permissions | `com.google.android.c2dm.permission.SEND`, granted | |
| services | each `GmsTable` service whose class is present (FCM's only with `--fcm local\|real`) | the same |

The client libraries compare the certificate's bytes; nothing verifies an APK against it. FCM's newer client path
(`com.google.android.gms.internal.cloudmessaging`) asks for version 261200000 and falls back to the Messenger protocol
at ours: keep it below that unless that path is simulated too (it logs "Google Play services out of date").

## `GmsTable`: what is answered

Rows name their classes as strings; a class is loaded at its first use, and a row whose class is missing behaves as a
device whose Play services lacks the module: `bindService` returns false (the client sees `API_UNAVAILABLE`), one log
line, and `gms` lists it as refused. **Adding an implementation is adding the class under its name**; only a changed
action, serviceId or new row edits `GmsTable`.

| kind | key | package | action or name | serviceId | class (`dev.apksim.gms.`) |
|---|---|---|---|---|---|
| service | location | gms | `com.google.android.location.internal.GoogleLocationManagerService.START` | 23 | `location.LocationService` |
| service | iid | gms | `com.google.android.c2dm.intent.REGISTER` | direct | `fcm.IidService` |
| service | signin | gms | `com.google.android.gms.auth.api.signin.service.START` | 91 | `signin.SignInService` |
| service | billing | vending | `com.android.vending.billing.InAppBillingService.BIND` | direct | `billing.BillingService` |
| screen | signin | gms | `com.google.android.gms.auth.GOOGLE_SIGN_IN` | | `signin.SignInActivity` |
| screen | billing | vending | `dev.apksim.gms.billing.BUY` (the action of apksim's buy PendingIntent) | | `billing.BuyActivity` |
| system service | | | `credential` | | `signin.CredentialService` |
| command | | | `gms fcm` / `signin` / `billing` | | `fcm.FcmCommand`, `signin.SignInCommand`, `billing.BillingCommand` |

Every class needs a public no-argument constructor. One instance per `Gms` is kept.

**Locks and construction.** `Gms` holds no lock of its own while a module's code runs, so a module's constructor, and
`state`'s `make`, **may call `getSystemService`**. The price: two threads asking for the same instance or state for the
first time at once each make one, and one is dropped. A constructor or `make` therefore only builds the object: no
thread, connection or file write, and whatever it registers (`onClose`, a listener) does no harm on a dropped copy.
Start things at first use (`connect`, `run`, `binder`).

A `GmsSystemService` is made, and its `binder` runs, inside ServiceManager's lock (the app's `getSystemService` asked):
it must not wait for another thread, nor for a lock of the module's that a thread may hold while calling
`getSystemService`.

## Contracts

### Root (`Gms`)

```java
static void install(Application app, Path deviceDir);   // closes the last one, adds the packages, starts nothing
static Gms current();                                    // or null
Application app();
Path dir();                       // <slot>.device/gms (0700, made at first use); null in a test run
<T> T state(Class<T> key, Supplier<T> make);             // one kept per Application; a Flushable one is flushed with the slot
void onMain(Runnable r);
void reply(Runnable call);        // the one apksim-gms-binder thread, in order: for calls to client callbacks
void onClose(Runnable r);         // a new Application replaces this one (the next test)
void deliverPush(Intent receive); // as `push`: the RECEIVE broadcast, the messaging service bound first
void publish();                   // add the services served now (after `gms fcm mode` sets -Dapksim.fcm); it removes none
void log(String module, String line);                    // "[apksim] gms: MODULE: LINE" unless -Dapksim.quiet
```

One instance lives as long as its Application: `restart` and `process-death` keep the Application (and apksim's
statics), so they keep the instance, its threads and connections; `quit` just ends the process, without `onClose`.

**Between tests a client is disconnected and binds again.** The app's statics, and so the client libraries' connections,
outlive a test. When the next test's Application is installed, the last instance is closed (`onClose`), then each of its
bindings, broker or direct, gets `onServiceDisconnected` (on the main thread or the bind's executor), as when a
service's process dies: the client drops the old binder and binds again, to the new instance. Unbinding an old
connection calls nothing back. A call that still reaches an old `GmsBinder` throws `DeadObjectException`; a `reply` on
the closed instance is logged and not made. So a module keeps nothing for a client across instances, and a direct
binder that is not a `GmsBinder` must not count on calls after `onClose`.

Modules keep **no static mutable state** (Robolectric's reset leaves apksim's statics): use `state`. Threads are named
`apksim-gms-…`, made at first use and stopped from `onClose`. Keep credentials only in `dir().resolve("private")`
(0700, files 0600): recordings copy the rest of the slot.

`dev.apksim.gms` references only the JDK, the Android framework and apksim: no Google, Firebase, androidx, OkHttp or
protobuf class.

### Services and binders

```java
interface GmsService {
  IBinder connect(GmsCall call) throws GmsFailure;   // broker: per getService; direct: per binding, in bindService
  default Feature[] features();                      // ConnectionInfo's: decides which transactions a client sends
  default void disconnected(GmsCall call);           // unbound (even while connect ran): drop its listeners
}
record Feature(String name, long version);
record GmsCall(Gms gms, String callingPackage, int clientLibraryVersion, Bundle extras, String[] scopes,
    Account account, Feature[] clientFeatures);      // direct services: only gms and callingPackage
final class GmsFailure extends Exception { GmsFailure(int connectionResultCode, String message); int code(); }

abstract class GmsBinder extends Binder {
  protected GmsBinder(String descriptor);
  protected abstract boolean call(int code, Parcel data, Parcel reply, boolean oneway) throws RemoteException;
}
```

`GmsBinds` calls `onServiceConnected` on the main thread (or the bind's executor) with `ComponentName(package,
component)`. A broker service's bind gets `GmsBroker` (`IGmsServiceBroker`, code 46), which reads `GetServiceRequest`,
calls `connect` on the client's thread and answers `IGmsCallbacks` from `apksim-gms-binder` (with `ConnectionInfo` and
`features()` when the request asks).

`GmsBinder.call`: `data` is past the interface token (checked already). Read the arguments before returning; call the
client back only through `Gms.reply`. A two-way call writes `reply.writeNoException()` and its result. Returning false
counts the code for `gms`, logs it once, and a two-way caller gets `UnsupportedOperationException`; a RuntimeException
goes into a two-way caller's reply, as a real Binder's does.

A direct service may return any binder with the right descriptor (FCM's is `new Messenger(handler).getBinder()`:
same process, so Messages and their Bundles arrive as objects, no Parcel).

### SafeParcel and shared types

`SafeParcel` reads and writes the client libraries' SafeParcelable. Robolectric's Parcel is a list of typed values,
not bytes, so a value must be read as the type it was written: these mirror the client's `SafeParcelReader`/`Writer`
call for call, which works (no reflection needed).

```java
interface Reader<T> { T read(Parcel p); }     interface Writer<T> { void write(Parcel p, T value); }
// reading
int beginRead(Parcel p);  int header(Parcel p);  int id(int header);  void skip(Parcel p, int header);
readInt, readLong, readBoolean, readFloat, readDouble, readString, readBytes, readBinder, readBundle (Parcel p, int header)
readParcelable(p, header, Parcelable.Creator<T>)   // a framework Parcelable
readObject(p, header, Reader<T>)                   // a nested SafeParcelable; r starts with beginRead
readList(p, header, Reader<T>)                     // a typed array/list; null elements left out
readStringList(p, header)
// writing
int beginWrite(Parcel p);  void endWrite(Parcel p, int start);
writeInt, writeLong, writeBoolean, writeFloat, writeDouble, writeString, writeBytes, writeBinder, writeBundle,
writeParcelable (Parcel p, int id, value)          // null is not written
writeObject(p, id, value, Writer<T>)               // w does beginWrite … endWrite
writeList(p, id, List<T>, Writer<T>)
```

A field written with no value reads as null. A `Bundle` with app classes needs `setClassLoader(app.getClassLoader())`.

```java
final class Wire {
  record Status(int code, String message, PendingIntent resolution);   // Status.SUCCESS
  static void writeStatus(Parcel p, Status s);                          // 1 code, 2 message, 3 resolution, 1000 version
  static void writeFeature(Parcel p, Feature f);  static Feature readFeature(Parcel p);   // 1 name, 2 int, 3 long
  static void statusCallback(Gms gms, IBinder callback, Status s);      // IStatusCallback.onResult (code 1), via reply
  static Parcel call(String descriptor);                                // obtained, interface token written
  static void send(IBinder callback, int code, Parcel data);            // one-way, recycles data; inside Gms.reply
}
```

A generated `Parcelable` argument is written as `writeInt(1)` then the object (`writeInt(0)` for null).

### Screens

```java
interface GmsActivity { void start(GmsActivityRequest request); }                 // main thread
interface GmsActivityRequest { Gms gms(); Intent intent(); void finish(int resultCode, Intent data); }
```

`finish` posts the result to the requester's `onActivityResult`, once. No window is shown.

### Commands and system services

```java
interface GmsCommand { String run(Gms gms, String[] args); }          // args[0] is the name ("signin"); one line, main thread
interface GmsSystemService { IBinder binder(Gms gms); }               // at the first lookup, then cached
```

`gms NAME ...` goes to the table's command class (`GmsCommands`); a missing class answers
`error: gms NAME: no implementation in this build`. Errors start with `error:`. Recordings keep the commands with a
third word (`gms fcm mode local`, `gms signin next cancel`), not the queries (`gms`, `gms signin`, `gms billing
purchases`). mcp's `device` tool takes `gms` with the words listed in `DEVICE` (scripts/mcp.py).

Robolectric registers a do-nothing `credential` binder on API 34+ (a Credential Manager request to it is never
answered, which is what an app sees with the switch off). `Gms.install` removes it once `CredentialService` exists, so
the lookup misses into `onMiss`. The service's `binder` may be a `GmsBinder` for
`android.credentials.ICredentialManager`, or a `Binder` with a Java implementation of it attached (`attachInterface`),
which `ICredentialManager.Stub.asInterface` returns as is, with no Parcel.

## Not done

- Signatures without asking: `getPackageInfo` and `getInstalledPackages` give the two packages' `signatures` and
  `signingInfo` whatever the flags. A device fills them only with `GET_SIGNATURES` / `GET_SIGNING_CERTIFICATES`, so an
  app's signature check that forgets the flag fails there and passes here.
- Replay does not restore the switches: the checkpoint records neither `--play-services` nor the options above, so
  `apksim replay x.apkrec` of a simulated run answers the recorded `gms` commands with "is off". Pass
  `--play-services sim` (and the others) to `replay`.

## Checks

`scripts/gms-check.py [off|sim|all] [--only NAME] [--apk PATH] [--cold|--warm]` drives `testapks/gms-fixture` (build it
with its `build.sh`), each module cold and then warm. Add `scripts/gms_checks/NAME.py` with `def run(ctx)` (the name is
already in the driver's `MODULES`):

- `ctx.mode` `"off"`/`"sim"`, `ctx.cold`, `ctx.expect(cond, message)`;
- `ctx.launch(options=(), fresh=True, mode=None) -> App` (adds `--play-services sim` in the sim mode);
- `App.open(url)`, `App.command(line) -> str`, `App.wait_line(prefix, timeout=30) -> str | None`, `App.lines()` (the
  fixture's lines since the last `open`), `App.mark()`, `App.output`, `App.threads()`, `App.quit()`.

`availability.py` checks the base: with the switch off every screen's lines equal `baseline-off.txt` (recorded on the
runtime without the simulation, `--record-baseline`), no `dev.apksim.gms` class loads, no `apksim-gms-` thread, and a
standby that served a `sim` launch gives an `off` one nothing of it, and the reverse.

## Location

`location.LocationService` answers `FusedLocationProviderClient` (serviceId 23,
`com.google.android.gms.location.internal.IGoogleLocationManagerService`). The fixes are the framework's `fused`
provider's, so `location LAT LNG`, the routes, `location none` and `--location` apply unchanged; they reach the client
with provider `fused` and the app's wall clock (`clock`). Its `features()` are `location_updates_with_callback` 1,
`get_last_location_with_request` 1 and `get_current_location` 2: with them a 21.x client uses only the codes below.
Wire formats were read from location 21.2.0 with `javap`.

| code | call (arguments after the token) | answer |
|---|---|---|
| 90 | last location: LastLocationRequest, LocationReceiver | the receiver's `ILocationStatusCallback` (1: Status, Location): the last fix, or null |
| 92 | current location: CurrentLocationRequest, LocationReceiver; returns an `ICancelToken` binder (2: cancel) | the same callback, once: a fix no older than the request allows at once, else the next one, else null after its duration (30 s when it names none) |
| 88 | register: LocationReceiver, LocationRequest, `IStatusCallback` | status, then fixes |
| 89 | unregister: LocationReceiver, `IStatusCallback` | status; no fix after it |
| 91 | availability: a request, LocationReceiver | `ILocationAvailabilityStatusCallback` (1: Status, LocationAvailability) |
| 67 | flush: `IFusedLocationProviderCallback` | its `onFusedLocationProviderResult` (1: FusedLocationProviderResult) at once |
| 63 | settings check: LocationSettingsRequest, `ISettingsCallbacks`, a String | its `onLocationSettingsResult` (1: LocationSettingsResult): always success, every state true |

A parameter is `writeInt(1)` and the object, or `writeInt(0)`. Callbacks are one-way, each object the same way:

| receiver type | callback |
|---|---|
| 1 `LocationListener` | `com.google.android.gms.location.ILocationListener` 1: Location |
| 2 `LocationCallback` | `com.google.android.gms.location.ILocationCallback` 1: LocationResult, 2: LocationAvailability |
| 3 PendingIntent | `send` with the extra `com.google.android.gms.location.EXTRA_LOCATION_RESULT_BYTES` (the marshalled LocationResult) |
| 4 one call's answer | `ILocationStatusCallback` (above) |
| 5 availability's answer | `ILocationAvailabilityStatusCallback` (above) |

| SafeParcelable | fields by number; every other is skipped or left out |
|---|---|
| LocationReceiver (`internal.location.zzee`) | 1 type, 2 binder of the listener it replaces, 3 the listener's or callback's binder, 4 PendingIntent, 6 listener ID (unused) |
| LocationRequest (read) | 2 interval (long ms), 3 minimum interval (long), 6 maximum updates (int), 7 minimum distance (float m), 10 duration (long), 11 maximum age of the first fix (long) |
| LastLocationRequest (read) | 1 maximum age (long) |
| CurrentLocationRequest (read) | 1 maximum age (long), 4 duration (long) |
| LocationResult (written) | 1 list of framework `Location` |
| LocationAvailability (written) | 1, 2 deprecated cell and Wi-Fi status (1), 3 time (0), 4 status (0 available, 1000 not), 6 available (boolean) |
| FusedLocationProviderResult (written) | 1 Status |
| LocationSettingsResult (written) | 1 Status, 2 LocationSettingsStates |
| LocationSettingsStates (written) | 1 to 3 GPS, network, BLE usable, 4 to 6 the same present: all true |
| LocationSettingsRequest | not read |

**Delivery.** One framework listener, on the main looper, only while a request waits (the log says `framework updates
stopped` when the last one goes). Each request's fixes are at least its interval apart by the fixes' own times (a
passive request's: its minimum interval) and at least its minimum distance apart; it ends after its maximum updates or
its duration (app uptime). Registering with a fix already there sends it at once, if no older than the request allows.
A device's location moves once a second (`LocationSim`), so shorter intervals get one a second.
`onLocationAvailability` says false while there is no fix (none set, or `location none`) and true with the next one.
Unbinding drops the connection's listeners, callbacks and pending one-time requests, **not a PendingIntent's updates**:
an idle client unbinds soon after registering one (15 s in the background), and they go on until
`removeLocationUpdates`, their own limits, or the app ends. The next test or launch drops all of them.

**Settings check.** `SettingsClient.checkLocationSettings` succeeds whatever the request asks for, with no dialog and no
permission, with no fix too (`location none` is a device with location on and no position): apps that start updates
only after it succeeds do start them.

**Permission.** Every call but unregister, flush and the settings check needs ACCESS_FINE_LOCATION or
ACCESS_COARSE_LOCATION, checked at the call: without both the client's Task fails with `SecurityException`. With COARSE
alone the coordinates are the exact ones (a device coarsens them).

**Not simulated:** geofences, activity recognition and sleep, device orientation, location switched off (the settings
check never fails and there is no confirmation dialog), mock mode and mock locations (12, 13, 84, 85), the
location-enabled and accuracy queries, and clients older than 20 (codes 7, 34, 59). Each unknown code is logged once
and counted in `gms`. A PendingIntent gets results but no availability: its extra
(`EXTRA_LOCATION_AVAILABILITY`) is a Parcelable of the client library's own class, which the simulation names nowhere
(R8 may rename it), so `LocationAvailability.hasLocationAvailability` is false.

**Checked** by `scripts/gms_checks/location.py`: a known fix, `location none`, no fix then `location` changes while
subscribed, the 30 s of `getCurrentLocation`, a closed screen, a denied permission, the settings check, a
`LocationListener` on a moving route, availability, flush, maximum updates, duration and interval, a
PendingIntent's updates in the background after the client unbound (the fixture's buttons), and two `--instrument`
tests on the same client connection (the fixture's `androidTest`, which its `build.sh` also builds). The exact status
and message of a denied permission were not compared with a device's.

## FCM

Not implemented yet. Observed with cloud-messaging 17.4.0 / firebase-messaging 25.1.3 on a direct Messenger binder:
each `Message`'s data is `{pkg, oneWay, data}`; `what=4` one-way (`proxy_retention`), `what=1` two-way (the token
request: `sender`, `scope`, `subtype`, `appid`, …), and on a received push `what=2` one-way (`google.message_id`,
`supports_message_handled`) and `what=3` one-way (`google.message_id`).

## Google sign-in

Not implemented yet. Observed: Credential Manager's request is `ICredentialManager` transaction 1
(`executeGetCredential`). The old `GoogleSignIn` intent reaches the `GOOGLE_SIGN_IN` screen with the extra `config`.

## Billing

Not implemented yet. Observed with billing 9.2.1: the service is bound directly, and the first call on
`startConnection` is transaction 1.
