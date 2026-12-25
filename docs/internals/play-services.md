# Play services simulation (`--play-services sim`, `dev.apksim.gms`)

A stand-in for Google Play services (`com.google.android.gms`) and the Play Store (`com.android.vending`), off unless
asked. It answers where the app's own client libraries look: the two packages in the PackageManager, `bindService` to
them, their screens started for a result, and Credential Manager's `credential` system service. It references none of
Google's client classes at compile time (R8 renames them in an app): only the wire protocol, which R8 cannot rename
(interface descriptors, transaction codes, SafeParcelable field numbers), and framework types. The two classes loaded
from the app, `SignInAccount` and, for old location libraries, `LocationResult`, are by names R8 keeps
([Google sign-in](#the-old-api-in-an-r8-release-build), [Location](#location)).

No result is Google's: there is no real account, Google signature or purchase (a purchase is signed only with the
developer's own `--billing-key`, and a passkey's signature is real, made by apksim's own key). Nothing reaches Google
either. The two opt-ins are `--fcm real` (see "FCM"), which registers with Google's push servers and receives from them,
and `--google-account oauth` (see "A real sign-in"), where the person signs in with Google in the browser and the app
gets Google's ID token.

## Switches

| Option | Values | Passed as | Default |
|---|---|---|---|
| `--play-services` | `off`, `sim` | `-Dapksim.playServices=sim` | off |
| `--fcm` | `off`, `local`, `real` | `-Dapksim.fcm=local\|real` | off |
| `--google-account` | `EMAIL[,NAME]\|oauth[:PORT]\|none` | `-Dapksim.googleAccount=` | none |
| `--billing` | `FILE\|JSON`, repeatable, or `none` | `-Dapksim.billing.N=` (files as absolute paths) | none |
| `--billing-key` | `FILE` (RSA private key), or `none` | `-Dapksim.billingKey=` (absolute path) | none |

The launcher refuses the last four without `--play-services sim`, and `--fcm real` and `--google-account oauth` with
`--instrument`, `--network replay` or `--no-network`. All five `-D` names, and the two `apksim.googleOAuth*` ones of "A
real sign-in", are in the launcher's warm list; **read them only after the hand-off** (never in a `static final` or
`StandbyWarmup`).

serve and beam take `--play-services`, `--google-account`, `--fcm` and `--billing` as an app's launch options
(`Catalog.launchOptions`), not `--billing-key` (it reads a private key file of the host), the last three narrowed:

- `--google-account` takes an email or `none`, not `oauth`, which opens a browser on the server.
- `--fcm off|local` only. `real` on a shared server would register a new device with Google for every session (each has
  its own data slot) and hold a connection to `mtalk.google.com` for it.
- `--billing` as inline JSON only, never a file (a path would name one of the server's): an array or
  `{"products": [...]}` on one line, at most 16 KB, counted in the same argument budget as the file seeds. Each product
  is checked as the app is added, by the instance's own rules (`dev.apksim.BillingSpec`, JDK only: serve has no
  framework): a bad one found only at launch would end every session of the app.

A tab's `push` passes `Session.check` too (one line, control characters made spaces; `DeviceControls.push` parses it),
with or without the stand-in, so `--fcm local` can be tried there in full. It is in `SIMULATOR_ONLY`, and a view-only
link sends nothing (`Viewers` refuses every message but acknowledgements, keyframe asks and clock).

A tab's `gms` commands pass `Session.check`, which lists each form (as mcp.py's `DEVICE` does): **a new `gms`
subcommand is refused in a tab until it is added there.** `fcm mode real`, `fcm connect` and `fcm disconnect` are not
listed (only real FCM has a connection). A password of `gms signin password add` is `*` in the instance's `[apksim]
control` line, so in the session's log too. The queries (`gms`, `gms fcm|signin|billing|integrity|activity|adsid|safetynet|availability|wear`,
`gms billing purchases`, `gms signin jwks`, `gms signin password|passkey list`, `gms wear data|messages|channel list`)
are not input for `--idle`. The same check
admits them all in a recording's "Go live from here" journal. A session on a real device refuses `gms`
(`Session.SIMULATOR_ONLY`), and viewers send no commands.

The page's panel (serve.html `#gmsCard`, docs/serve.md "Play services panel") is shown when the `i` message says
`"playServices": true` (`Session.playServices`: the app's last `--play-services` is `sim`, and no real device). It adds
no protocol: it sends `gms ...` and `push ...` one at a time and reads `r gms: ...`, so **every such message has to be
answered**: during "Go live from here"'s replay the session refuses them rather than dropping them, and the page reads
again at `r replay complete, ...`. The push form is there when `tabPush` is true (`Session.check("push k=v")`).

It reads the commands' own answers with the patterns of `GMS_REPLY` in serve.html (`gms signin`, `gms billing`, `gms
billing purchases`, `gms integrity`, `gms activity`): **a change to the shape of one of those answers breaks the panel's
lists and menus**. `serve-check.py` and `gms-check.py`'s billing module match a real instance's answers against the same
patterns (`scripts/gms_panel.py`), and `scripts/gms-panel-check.cjs` (a quick check, Node) runs the panel's code on a
fake DOM: the queue, refusals, the replay, focus after a list is redrawn, and the unsent form choices it keeps. The
page in a real browser is not checked in CI.

mcp takes `--play-services`, `--google-account` (not `oauth`: it gets real tokens of the user's Google account, and an
agent does the tapping; a silent request rests on what the person allowed by their own hand, which an agent's tap is
not), `--fcm` (`off` or `local`) and `--billing` (inline JSON, at most 16 KB
a value; the instance checks the products and a launch with a bad one fails with its reason), not `--billing-key`.

`dev.apksim.GmsGate` (JDK types only) is the one symbol code that runs for every app may touch:
`GmsGate.on()`, `GmsGate.fcm()` (`"off"`, `"local"`, `"real"`; off unless on), `GmsGate.GMS`, `GmsGate.VENDING`. Call
everything else as `if (GmsGate.on()) dev.apksim.gms.X.y(...)`, so that with the switch off no `dev.apksim.gms` class
loads and no thread starts.

## What outlives the process (`RestartState`): an app's restart and a replay

An app that restarts its own process gets a new instance (host.md "An app's restart"), from its launch options again,
and `apksim replay` starts a new one at a checkpoint without the commands and calls made before it. A device's Play
services is another process and keeps what it held. So there is **one list** of what the simulation holds in memory
only: the `RestartState.Holder` states. Each says its own as lines of `<slot>.device/gms/restart-state` (renamed into
place):

- a `gms` command that sets it again, or
- `@CLASS BASE64` (`RestartState.registration`) for what no command says: a Parcel that `CLASS`, a
  `RestartState.Restorer` of `dev.apksim.gms`, reads back. A PendingIntent is written as its kind, request code, flags
  and intents (`writePendingIntent`) and made again with the same, so that the app's own removal finds it. Times are
  written as time left, not as this process's clock.

**Rule for new state: whatever a new feature keeps in memory only, and a device's Play services would still have after
the app's process died, is added to its state's `restartCommands`, or for a registration (a PendingIntent Play services
holds for the app) to its `registrationLines` (implement `Holder` if it does not yet), with a check in
`gms_checks/replay.py`. Nothing else needs to change.** The state must be a `Gms.state` (only those are asked).
`restartCommands` only reads: a flight recording's checkpoint calls it, and recording must change nothing the app sees
or make anything in the simulation. Never a secret (password, passkey key, FCM credential): the file is part of
recordings. What the data slot already has (purchases, passwords, passkeys, added products, the local token) needs no
line, and what ends with the process anyway (listeners, callbacks, bound connections, pending one-time requests) is not
written.

Two writers: the exiting instance (`Restarts.exiting`, the `self` and `session` modes), into its slot, and the recorder
(`FlightRecorder.checkpoint` → `RestartState.checkpoint`), into the checkpoint's copy of the slot. The instance does
it, not the serve session: only it knows whether a `next` answer was used. The restarted or replayed launch runs the
lines (`InstallState`, after `--billing` is read, before the providers, so the app's startup code already sees the
state) and deletes the file. In a restart, real FCM's connection, which `Gms.install` opens in any other launch, is
opened after them. Since the lines run after the launch options, `ReplayPlan.ownOptionsWin` takes out of the replay's
slot those that would go over an option `apksim replay` was given itself (`--fcm`, `--google-account`, `--billing`), and
for that option's `none` deletes the slot's saved account or added products too. A file an exit left that nothing ran
(its relaunch failed) is deleted by the next launch that is neither (`RestartState.discard`), and a checkpoint never
copies it.

A registration goes through `RestartState.registration` with its PendingIntent, which writes none for a cancelled one
(the simulation drops it only at the next send, and making it again would revive it). `RestartState.sent` says what a
line would say of a PendingIntent now, for `Registrations` to notice a `cancel()` or new extras. What cannot be written is left out
and logged, and never fails the checkpoint: a `Binder` in the intent's extras (Robolectric's marshall throws an
`AssertionError` for it), or another PendingIntent there, which Robolectric writes as its place in a list of this
process, at any depth. `restartCommands` runs on the thread that exits for a restart, not always the main one: a list
changing under it is read again, three times at most.

Limit: timers are posted at the restore, before the app's first activity, and a replay's journal starts at its first
frame, so a dwell, an expiry or an activity update is early by the app time between the two (a few loop turns; more if
startup sleeps on the main thread).

`checkpointCommands` is for what a device ends with the app's process and a replay still needs: only the recorder writes
it. Mock mode is the one: `setMockMode` documents that it ends when the client dies, so a restart drops it. The client
library (21.2) keeps `setMockMode(true)` as a listener registration of its own process, and `setMockMode(false)` without
one succeeds without calling the service: in a replay a restored mock mode ends only after the app turns it on and off
again, which the service cannot do for it.

Today: `signin account` (it holds over `--google-account`) and `next`, `billing next` and the products added or removed
at this launch (they hold over `--billing`; after a product added again, its `billing price`s, which the replayed `add`
would forget), `signin consent` and the security key connected (`signin securitykey`), `integrity verdict`, `optin`,
`next error` and `next dialog`, `safetynet verifyapps` and `harmful`, `activity` (and, under TILTING or UNKNOWN, the one
transitions start from, and `activity routes`), `signin next wait`, `location next cancel`, `fcm mode`, real FCM's `fcm disconnect` (checked by no test: it needs
real FCM), and `availability` and its `next cancel`. Purchases with their payment, pause and price-change state,
enrolled programs, the billing country and prices, passwords, passkeys, added products, the advertising ID and its
limit, the notification delegate and the local token are in the data slot already. Registrations: activity update and
transition requests (`Activities`), sleep requests (`Sleep`), the virtual watch's connection, its capabilities and what it
received (`wear.WearState`), and from `Fixes` the location updates to a PendingIntent, the geofences with the
side of each the app was last told (and a report waiting for its responsiveness), so a fix after the restore is compared
with that instead of triggering the initial trigger again, and, for a replay alone, mock mode with its last location.
Safe Browsing's session and `integrity expire`'s providers end with the process: the app starts its own again.

### Registrations: from one launch to the next (`Registrations`)

A device's Play services keeps an app's PendingIntent registrations while the app has no process, until a reboot, the
app's data is cleared or the app is updated. So each holder's `registrationLines` (the same `@CLASS BASE64` lines) are
also written to `<slot>.device/gms/registrations`, after three lines: `format 1` (raised when a holder's fields change),
`apk KEY` (`ApkCache.key` of the running APK) and the app's clock at the write. The classes that change a registration
call `Registrations.changed` (their `log`, and where a geofence's side or a subscription's last fix moves). The app can
also change one without telling anyone, so each `Gms.flush` (Host's loop, every 250 ms at most, and at exit) compares
each written PendingIntent (cancelled, or its intents' bytes) with what was written. On either, it rewrites the file, or
deletes it with nothing held; a write that fails, or a holder that cannot be read, leaves the file and is tried at the
next flush. A launch that is neither a restart nor a replay (those have the same lines in their restart state) makes
them again before the providers, unless the key differs (an update) and with `RestartState.away()` at the time since the
write, which a `Restorer` takes off durations, expiry, dwell and report timers and fix ages (an activity request's next
update keeps its phase: its line is only as new as the last change). `--fresh` empties the folder, as clearing the data
does. apksim has no reboot, so nothing models one. A PendingIntent that cannot be written (above) is said once and is
gone at the next launch.

Events to these PendingIntents go only while the app holds what the request needed (`LocationService.mayGetUpdates`,
`mayGetGeofences`, `mayGetActivity`), checked at each send and not at the restore: runtime grants are not kept between
launches, and the registration stays for when the app has asked again. A geofence does not move meanwhile, so the fix
after the grant reports it. A recording's checkpoint leaves the file out (the replay has the lines in its restart state). A broadcast to a manifest
receiver reaches the app with no activity (`--no-activity`), which is how a device's wakes it. Mock mode, listeners and
callbacks are not kept. A test run keeps nothing.

## Where it hooks

| Hook | Code |
|---|---|
| Each launch and test, after the WebView stand-in and before the providers | `InstallState` → `Gms.install(app, SlotDevice.currentDir())` |
| `bindService`, `unbindService` (running instances and test runs) | `TestActivities.ShadowSimInstrumentation` → `GmsBinds`, after the app's own services |
| The app's Firebase Installations requests (`--fcm local`) | `Net.standIn` → the network engine → the server, else `fcm.Installations` ([below](#firebase-installations-under---fcm-local)) |
| For-result starts that leave the app | `ActivityResults.outside` → `GmsActivities.start`; in test runs `TestActivities.playServicesStart` |
| `linkToDeath` on a stand-in binder | `GmsBinder` → `Gms.link`: told when a test's Application replaces the instance |
| `startIntentSenderForResult`, in test runs | `TestActivities.ShadowSimActivity` names the activity the result is for |
| Each activity's `onCreate` | `TestActivities` (`callActivityOnCreate`) → `signin.ScreenActivity.hide`: a screen of the stand-in's has no `ActivityLifecycleCallbacks` of the app's |
| A plain start of the Play Store's subscription center link (`GmsActivities.storeLink`) | `Host.updateActivityStack`; in test runs `TestActivities.playServicesStart` (a for-result one comes through `ActivityResults.outside`) |
| `ServiceManager` lookup of `credential` | `LazyBinderServices.onMiss` → `Gms.systemService` |
| `gms` control command | `DeviceControls` → `GmsCommands.run` |
| Settings flush (periodic and at exit) | `SlotDevice.flush` → `Gms.flush` |
| A recording's checkpoint | `FlightRecorder` leaves `<slot>.device/gms/private/`, `gms/registrations` and Analytics' events and user properties out; `gms` commands that change state are recorded; with the switch on, the checkpoint's `device.playServices` holds the options |
| `apksim replay` | `ReplayPlan.playServicesOptions` turns `device.playServices` back into launch options; the slot's `gms/restart-state`, from the checkpoint, is run at launch ("What outlives the process") |

`startIntentSenderForResult` needs no hook for the simulation: Robolectric's `ShadowActivity` sends the PendingIntent
through `Instrumentation.execStartActivity`, so it reaches `Host.updateActivityStack` like `startActivityForResult`
(checked with a scratch app: in-app target, a target outside the app answered `RESULT_CANCELED`). It drops the fill-in
intent, though, so `TestActivities.ShadowSimActivity` merges it (with `flagsMask`/`flagsValues`, the URI grant flags
excluded) into a mutable PendingIntent's intent for that send, as `PendingIntentRecord.sendInner` does, with or without
the simulation.

The Maps SDK's lookup of the two packages is still reported as a gap (`KnownGaps.playServicesLookup`): no map is drawn
either way.

A test run has no activity stack of apksim's (`Host`): a start is only recorded. With the simulation on,
`TestActivities.playServicesStart` carries out the ones a screen needs, at the main queue's next turn:

- A start of `SignInHubActivity` (the old `GoogleSignIn`), `ProxyBillingActivity`, `ProxyBillingActivityV2`,
  `PlayCoreDialogWrapperActivity` (Play Integrity's dialogs), `GoogleApiActivity` (the error dialog's and the resolution
  PendingIntent's way out) or `signin.ScreenActivity` (`GmsActivities.libraryActivity`) launches it as
  `--start-activities` would, with or without that option. When it finishes, the result of a for-result
  start goes back through `ActivityResults`, before the requester resumes. Without this neither screen is ever asked
  for: it is the library's activity that starts it. Its result is waited for from before its lifecycle runs, and the
  screens it asks for meanwhile are answered only once it is up: Robolectric's `setup()` runs the main queue between
  the lifecycle calls, where an answer reached the hub early and its finish came before anyone waited.
- A for-result start goes to `GmsActivities.start`, which answers those the table has. The PendingIntent of an
  IntentSender names no activity, so `ShadowSimActivity.startIntentSenderForResult` keeps the one that called it.

A library activity still waiting in the queue when a test has ended is not started (`finishLeftOpen` would miss it and
nothing would destroy it). This goes by the test's end, not the requester's: an app that starts a purchase and finishes
its own activity buys, as on a device.

Every other start stays recorded only, as suites written for Robolectric expect. Espresso Intents' stubs come first
for `startActivityForResult`, so both of `GoogleSignIn`'s starts can be stubbed (the start never reaches apksim). Not
the purchase screen: an IntentSender's start does not go through the stubs, so to replace a purchase a test stubs the
start of `ProxyBillingActivity` ([Sign-in screens](#sign-in-screens): the same on a device). A test that fakes the
`GoogleSignIn` result itself says `gms signin next wait` first, or gets the stand-in's as well:
accepted, since with `sim` a test asks for the stand-in. The stand-in's dialogs ([Screens](#screens)) are windows of the
app, so a test presses their buttons. `gms` works as a test's shell command
(`UiAutomation.executeShellCommand("apksim gms …")`, `AdbShell.testRunControl`), run on the main thread; each test
starts with an empty simulation, and `TestActivities.beforeReset` drops the results still owed.

## The packages (`GmsPackages`)

| | `com.google.android.gms` | `com.android.vending` |
|---|---|---|
| versionCode | 264934035 (older: 254730035) | 85511540 (older: 84731030) |
| `signatures` (`GET_SIGNATURES`) | Google's first release certificate (SHA-1 `38918a453d07199354f8b19af05ec6562ced5788`) | the same |
| `signingInfo`: signer now / history | `2169eddb…` / `38918a45…`, `bd324242…`, `2169eddb…` | `bd324242…` / `38918a45…`, `bd324242…` |
| permissions | `com.google.android.c2dm.permission.SEND`, granted | |
| activity | | `…finsky.activities.MainActivity` for `ACTION_VIEW` of the subscription center link, so an app's `resolveActivity` finds it |
| services | each `GmsTable` service whose class is present | the same |

As on a device (AOSP `PackageInfoUtils`), `getPackageInfo` and `getInstalledPackages` fill `signatures` only with
`GET_SIGNATURES` and `signingInfo` only with `GET_SIGNING_CERTIFICATES` (`ShadowSimPackageManager`, only with `sim`;
Robolectric hands back both whatever the flags). The client libraries ask with one of them or both (read from the
fixture's APK: `GoogleSignatureVerifier`, `GooglePlayServicesUtilLight`, `UidVerifier`, `AndroidUtilsLight` and Play
Integrity pass 64, `0x08000040` or `0x08002040`). `hasSigningCertificate` needs no flag.

The certificates (`GmsCertificates`, public values) and the lineages are what two devices reported (Android 16, Play
services 26.45 and 26.48): both packages rotated their signer, and only `signatures` still gives the first one. The
client libraries compare certificate bytes and accept a match anywhere in the history; `hasSigningCertificate` does
too. Nothing verifies an APK against them. The versions are what a phone had (2026-12-24: Play services 26.49.34, Play Store 55.1.15). From 26.12.00
(261200000) firebase-messaging's registration by installation ID goes to `ICloudMessagingService`, which is served
([FCM](#registration-by-installation-id-cloudmessagingservice)). Older ones (25.47.30, 47.3.10) come with
`--setting global:apksim_play_versions=old` and with `--fcm real`, which answers the Messenger protocol only. The
client libraries of the fixtures gate nothing else between the two pairs (their dex's version constants, read
2026-12-25: cloud-messaging's `getMinApkVersion` and firebase-messaging's `haveV1RegistrationSupport`).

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
| service | integrity | vending | `com.google.android.play.core.integrityservice.BIND_INTEGRITY_SERVICE` | direct | `integrity.IntegrityService` |
| service | integrity-standard | vending | `com.google.android.play.core.expressintegrityservice.BIND_EXPRESS_INTEGRITY_SERVICE` | direct | `integrity.IntegrityService$Standard` |
| service | identity-signin | gms | `com.google.android.gms.auth.api.identity.service.signin.START` | 212 | `signin.IdentityService` |
| service | authorization | gms | `com.google.android.gms.auth.api.identity.service.authorization.START` | 219 | `signin.AuthorizationService` |
| service | auth-token | gms | bound by name, `com.google.android.gms.auth.GetToken` | direct | `signin.TokenService` |
| service | credential-saving | gms | `com.google.android.gms.auth.api.identity.service.credentialsaving.START` | 223 | `signin.CredentialSavingService` |
| service | adsid | gms | `com.google.android.gms.ads.identifier.service.START` | direct | `adid.AdIdService` |
| service | safetynet | gms | `com.google.android.gms.safetynet.service.START` | 45 | `safetynet.SafetyNetService` |
| service | wearable | gms | `com.google.android.gms.wearable.BIND` | 14 | `wear.WearableService` |
| service | measurement | gms | `com.google.android.gms.measurement.START` | 93 | `analytics.MeasurementService` |
| service | cloudmessaging | gms | `com.google.android.gms.cloudmessaging.service.START` | 457 | `fcm.CloudMessagingService` |
| service | adsid-androidx | gms | `androidx.ads.identifier.provider.GET_AD_ID`, only with `gms adsid provider on` | direct | `adid.AndroidXAdIdService` |
| screen | signin | gms | `com.google.android.gms.auth.GOOGLE_SIGN_IN` | | `signin.SignInActivity` |
| screen | billing | vending | `dev.apksim.gms.billing.BUY` (the action of apksim's buy PendingIntent) | | `billing.BuyActivity` |
| screen | billing-dialog | vending | `dev.apksim.gms.billing.SCREEN` (in-app messages and information dialogs), and the subscription center link | | `billing.StoreScreens` |
| screen | location | gms | `dev.apksim.gms.location.SETTINGS` (the action of the settings check's resolution) | | `location.SettingsDialog` |
| system service | | | `credential` | | `signin.CredentialService` |
| command | | | `gms fcm` / `signin` / `billing` / `integrity` / `activity` / `sleep` / `location` / `adsid` / `safetynet` / `wear` / `analytics` | | `fcm.FcmCommand`, `signin.SignInCommand`, `billing.BillingCommand`, `integrity.IntegrityCommand`, `location.ActivityCommand`, `location.SleepCommand`, `location.LocationCommand`, `adid.AdIdCommand`, `safetynet.SafetyNetCommand`, `wear.WearCommand`, `analytics.AnalyticsCommand` |

Every class needs a public no-argument constructor. One instance per `Gms` is kept.

**Locks and construction.** `Gms` holds no lock of its own while a module's code runs, so a module's constructor, and
`state`'s `make`, **may call `getSystemService`**. The price: two threads asking for the same instance or state for the
first time at once each make one, and one is dropped. A constructor or `make` therefore only builds the object: no
thread, connection or file write, and whatever it registers (`onClose`, a listener) does no harm on a dropped copy.
Start things at first use (`connect`, `run`, `binder`).

A `GmsSystemService` is made, and its `binder` runs, inside ServiceManager's lock (the app's `getSystemService` asked):
it must not wait for another thread, nor for a lock of the module's that a thread may hold while calling
`getSystemService`. Its binder outlives the instance: the app's `Context` caches the manager, and an app keeps one in a
static from one instrumented test to the next. It answers with `Gms.current()`'s state, as a device's system service,
which lives on (`CredentialService`; `PlayScreensTest.keptCredentialManager…`).

## Contracts

### Root (`Gms`)

```java
static void install(Application app, Path deviceDir);   // closes the last one, adds the packages; see FCM for `real`
static Gms current();                                    // or null
Application app();
Path dir();                       // <slot>.device/gms (0700, made at first use: the launch's ad ID seed); null in a test run
<T> T state(Class<T> key, Supplier<T> make);             // one kept per Application; a Flushable one is flushed with the slot
void onMain(Runnable r);
void reply(Runnable call);        // the one apksim-gms-binder thread, in order: for calls to client callbacks
void onClose(Runnable r);         // a new Application replaces this one (the next test)
void log(String module, String line);                    // "[apksim] gms: MODULE: LINE" unless -Dapksim.quiet
```

A message a module received goes to the app as `push` delivers one, through `DeviceControls.receivePush` on the main
thread (the RECEIVE broadcast, the messaging service bound first).

One instance lives as long as its Application: `restart` and `process-death` keep the Application (and apksim's
statics), so they keep the instance, its threads and connections; `quit` just ends the process, without `onClose`.

**Between tests a client is disconnected and binds again.** The app's statics, and so the client libraries' connections,
outlive a test. When the next test's Application is installed, the last instance is closed (`onClose`), then each of its
bindings, broker or direct, gets `onServiceDisconnected` (on the main thread or the bind's executor), as when a
service's process dies: the client drops the old binder and binds again, to the new instance. Unbinding an old
connection calls nothing back. A call that still reaches an old `GmsBinder` throws `DeadObjectException`; a `reply` on
the closed instance is logged and not made. So a module keeps nothing for a client across instances, and a direct
binder that is not a `GmsBinder` must not count on calls after `onClose`.

**A client that ignores the disconnect** keeps the old binder, so a service of such a client overrides
`GmsBinder.outlivesInstance` and answers from `Gms.current()`. Of the client libraries' connections read with `javap`,
only basement's `BlockingServiceConnection` has an empty `onServiceDisconnected` (18.1.0 to 18.9.0), and of what is
served only the advertising ID's client uses it. `BaseGmsClient` and `GmsClientSupervisor` (location, sign-in,
SafetyNet), Billing 9.2.1, Play Integrity 1.7.0 and cloud-messaging 17.4.0's `MessengerIpcClient` all drop the binder.
`credential` is no binding and hears no disconnect: an app that keeps the framework's `CredentialManager` object from
one test to the next would call the last instance's service, whose answers are not delivered (by reading the code; not
reproduced, and not changed).

A request under way when the test ends still comes to an end. `GmsBinder.linkToDeath` recipients of the old instance are
told `binderDied(IBinder)` (on the new instance's binder thread), as when a service's process dies: Play Core's `ae.k`
then fails its pending Tasks ("Binder has died"), and linking to a replaced binder throws `DeadObjectException`. A
binding whose `onServiceConnected` was still queued, which the reset of the main queue dropped, is bound again to the
new instance rather than disconnected, so a client waiting for it does not wait for ever (`AcrossTestsTest`).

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
interface GmsActivityRequest { Gms gms(); Activity requester(); Intent intent(); void finish(int resultCode, Intent data); }
```

`finish` posts the result to the requester's `onActivityResult`, once, after a recreation of the requester to its
successor. A screen draws nothing unless it needs a person's answer. No window of another process is shown but Play
Integrity's dialog on `requester()` ([below](#remediation-dialogs-dialogactivity)) and the Play Store's screens, each an
`AlertDialog` over the requester (`billing.StoreScreens.show`; posted, since the screen is asked for from the requester's
`onCreate`). Back answers it as dismissed, and so does the requester's destruction, so the app's Task never stays open. A
sign-in screen that asks the user something is an activity of the stand-in's in the app ("Sign-in screens").

**Availability** (`Availability`, `gms availability`). The library's answer comes from the package alone
(`GooglePlayServicesUtilLight.isGooglePlayServicesAvailable`, play-services-basement 18.9.0): missing is 1, a
`versionCode` below 12451000 is 2 (the stand-in has 11000000), `applicationInfo.enabled` false is 3, a certificate that
is not Google's is 9 (the stand-in's is Google's first one with its last byte changed). So the command replaces the
package (`GmsPackages.services`); its services leave the package with code 1 or 3, where `GmsBinds` also refuses a bind.
Any of the four disconnects the connections to Play services (`onServiceDisconnected`), as a device's replaced or
stopped package does.

The screens an error resolves to (`Resolution`, `GmsTable`'s `RESOLVE` row) finish at once: the Play Store's page of
Play services (`market://details?id=com.google.android.gms`, package `com.android.vending`; codes 1 and 2) and the
system's settings page of it (`ACTION_APPLICATION_DETAILS_SETTINGS`, `package:com.google.android.gms`; code 3), the
intents `GoogleApiAvailabilityLight.getErrorResolutionIntent` returns (none for 9). A page that can repair the current
code does, and answers `RESULT_OK`, on which `GoogleApiActivity` has `GoogleApiManager` retry and the fragment behind
`makeGooglePlayServicesAvailable` checks again; with nothing to repair, or after `gms availability next cancel`, it
answers `RESULT_CANCELED`. What a device's Play Store answers was not compared. Not simulated: the
package broadcasts an install or update sends, `SERVICE_UPDATING`, and any change to the Play Store, Credential Manager
or `push`.

### Commands and system services

```java
interface GmsCommand { String run(Gms gms, String[] args); }          // args[0] is the name ("signin"); one line, main thread
interface GmsSystemService { IBinder binder(Gms gms); }               // at the first lookup, then cached
```

`gms NAME ...` goes to the table's command class (`GmsCommands`); a missing class answers
`error: gms NAME: no implementation in this build`. Errors start with `error:`. Recordings keep the commands with a
third word (`gms fcm mode local`, `gms signin next cancel`), not the queries (`gms`, `gms signin`, `gms signin
jwks`, `gms billing purchases`, `gms signin password|passkey list`). What may be a password of `gms signin password`,
in a refused or mistyped command too, is as many `*` in a recording (a replay saves that placeholder), in the
`[apksim] control` log line (`FlightRecorder.withoutPassword`) and in the answer of mcp's `device`: all three go to
others. mcp's `device` tool takes `gms` with the words listed in `DEVICE` (scripts/mcp.py).

Robolectric registers a do-nothing `credential` binder on API 34+ (a Credential Manager request to it is never
answered, which is what an app sees with the switch off). `Gms.install` removes it once `CredentialService` exists, so
the lookup misses into `onMiss`. The service's `binder` may be a `GmsBinder` for
`android.credentials.ICredentialManager`, or a `Binder` with a Java implementation of it attached (`attachInterface`),
which `ICredentialManager.Stub.asInterface` returns as is, with no Parcel.

## Not done

- A replay does not get the framework's location as the checkpoint had it (`LocationSim` is not part of a checkpoint;
  `--location` at `replay`, and the journal's later `location` commands, set it). Saved passwords and passkeys are in
  `gms/private`, which no recording has.
- The trace viewer's replay in `apksim serve` (`ReplayPlan.hosted`) does not read the checkpoint's launch options: the
  session gets the catalog app's own instead, as every session of that app does. The checkpoint's `restart-state` comes
  with its data and is run when that session has the simulation on.

## Recording and replay

Purchases (`gms/billing.json`), added products (`gms/billing-products.json`) and the account of `gms signin account`
(`gms/signin-account.properties`) are in the slot, which the checkpoint copies; what is in memory only is its
`gms/restart-state` ("What outlives the process"). Recording reads the launch's properties, the `--billing` files and
the states there are, so that it creates nothing in the simulation.

A replay of a simulated run has to answer like the run did, so the checkpoint's device records, only with the switch on
(a recording made without it is as before): `fcm` (the mode), `googleAccount` and `billing`, the content of each
`--billing` in order as the launch read it (`billing.Catalog.options`), since a path means nothing on another machine
and the file may have changed. `ReplayPlan` gives each back unless the replay has that option itself, and none of them
when the replay says `--play-services off`. Each `--billing` content goes to a file in the replay's folder, because a
launch argument cannot hold line breaks. `--fcm real` comes back as `local`: a replay must not register a device with
Google because a recording did. With `--live-network` it is `off` instead, for the person to ask for it.

The launcher puts saved options (`defaults.conf`, `--config`) in front of the arguments the plan gives it, so leaving
an option out would leave theirs in. For a recording with `playServices` the plan therefore always says `--fcm` (`off`
too) and starts with `--billing-key none`, `--google-account none` and `--billing none`, which drop what came before; the
recorded values and then the replay's own follow. No key or key path is recorded, so a replay signs purchases only when
`--billing-key` is given to it.

## Checks

`gms_checks/replay.py` records a run and replays it: the same `gms` state, the replay's own options over the recorded
ones, `--fcm real` (set in a copy of the bundle, so nothing reaches Google) and a recording without the key. A second
recording sets everything `RestartState` carries before its checkpoint and checks each in a replay from there.

`scripts/gms-check.py [off|sim|all] [--only NAME] [--apk PATH] [--cold|--warm]` drives `testapks/gms-fixture` (build it
with its `build.sh`), each module cold and then warm. Add `scripts/gms_checks/NAME.py` with `def run(ctx)` (the name is
already in the driver's `MODULES`):

- `ctx.mode` `"off"`/`"sim"`, `ctx.cold`, `ctx.expect(cond, message)`;
- `ctx.launch(options=(), fresh=True, mode=None, bundle=None, apk=None) -> App` (adds `--play-services sim` in the sim
  mode; `bundle=` runs `apksim replay` of that recording with these options alone, `apk=` another APK than the
  fixture's);
- `App.open(url)`, `App.command(line) -> str`, `App.wait_line(prefix, timeout=30) -> str | None`, `App.lines()` (the
  fixture's lines since the last `open`), `App.mark()`, `App.output`, `App.threads()`, `App.quit()`.

`instrument.py` runs the fixture's `PlayScreensTest` with `--instrument`: the old `GoogleSignIn` and a purchase, each
succeeding and cancelled, through both of the screens above, the account and consent screens (which the test's lifecycle
monitor and `PackageManager` do not list), the pages an availability error resolves to, two Play Store dialogs pressed by
the test (the information dialog and the subscription center), and a test that ends with a sign-in under way, after which
the next finds no activity left. It also runs `AcrossTestsTest`, whose tests end with Play Integrity requests under way,
one still connecting and one waiting for its answer.

`adsid.py` and `safetynet.py` check those two on their screens; `adsid.py` also runs the fixture's noAdId build. `signin.py` serves the passkeys' `assetlinks.json` itself (a certificate made with openssl, `--network-host` and
`--network-trust`), checks the One Tap, sign-in intent, phone hint, password saving, authorization and GoogleAuthUtil
buttons, account linking and the screens' lifecycle on `gmsfixture://signin/auth`, the saved sign-ins' sheets, websites'
passwords and the cache of their files on `signin/keys`, and sends WebAuthn requests of its own from
`gmsfixture://signin/webauthn`.

`availability.py` checks the base: with the switch off every screen's lines equal `baseline-off.txt` (recorded on the
runtime without the simulation, `--record-baseline`), no `dev.apksim.gms` class loads, no `apksim-gms-` thread, and a
standby that served a `sim` launch gives an `off` one nothing of it, and the reverse.

In CI, `gms-fcm-loopback-check.py` runs in `quick-checks`, and ci.yml's x86_64 `gms` leg builds the fixture
and runs `gms-check.py` through `ci-smoke.sh` (`SMOKE_GMS=required`); the arm64 legs skip it (scripts-docs-ci.md).
Actions are off on this fork, so that leg has not run yet: run the check by hand, or through `ci-smoke.sh` after
building the fixture.

## Cost (measured 2026-12-23)

Three configurations: **none**, the runtime before the simulation (`040bad7a`); **off**, `576610b9` with no option;
**sim**, `576610b9` with `--play-services sim`. M1 Max (10 cores), 64 GB, macOS 27.2.1, JDK 24, each checkout with its
own `build.sh` and `train.sh`. Headless, `--no-network`, one instance at a time, the three configurations in a shuffled
order each round; memory pressure level 1 throughout. *Test app* is `testapks/composeapp`, *fixture* is
`testapks/gms-fixture`; *used* means its availability, location and billing screens were opened under `sim` (in the
other two configurations the same screens fail to connect).

Command to first app frame, ms, median of 15 (min–max), load 8–33:

| launch | none | off | sim | off − none |
|---|---|---|---|---|
| test app, warm | 375 (351–388) | 360 (344–383) | 365 (328–389) | −15 (p = 0.06) |
| test app, cold | 804 (756–873) | 803 (767–851) | 796 (765–823) | −1 (p = 0.44) |
| fixture, warm | 178 (151–224) | 172 (151–205) | 173 (157–199) | −6 (p = 0.62) |
| fixture, cold | 622 (585–685) | 628 (607–686) | 629 (597–692) | +6 (p = 0.77) |

Memory past the 3 s idle trim, MB, median of 8 warm launches, load 6–16: read 8 s after the first frame, and in the
"screens opened" rows 8 s after the last of the three screens (2 s on each). Footprint is `footprint`'s physical
footprint, RSS is `ps`'s; the standby columns are the waiting standby's, before it took the launch:

| app | configuration | footprint | RSS | standby footprint | standby RSS |
|---|---|---|---|---|---|
| test app | none | 91 | 196 | 54 | 134 |
| | off | 92 | 196 | 54 | 134 |
| | sim, unused | 91 | 196 | 54 | 134 |
| fixture | none | 60 | 149 | 54 | 134 |
| | off | 60 | 149 | 54 | 134 |
| | sim, unused | 60 | 149 | 54 | 134 |
| fixture, screens opened | none | 67 | 163 | 54 | 134 |
| | off | 67 | 162 | 54 | 134 |
| | sim, used | 70 | 166 | 54 | 134 |

With the switch off, no time differs from the runtime without the simulation beyond the runs' own spread (Mann-Whitney
p ≥ 0.06), and every footprint median is within 1 MB (p ≥ 0.17). Of the 12 memory comparisons two reach p < 0.05: the
fixture's RSS, +0.4 MB (p = 0.01), and its standby's RSS, +0.1 MB (p = 0.03), sizes that do not matter here. Using two
APIs under `sim` costs about 3 MB.

Since these measurements a `sim` launch also loads `adid.AdvertisingId` and reads the slot's `gms/adsid.properties`
(written at its first launch); not measured again.

Classes and threads (a cold launch with `-Xlog:class+load`, `jcmd Thread.print`):

| configuration | `dev.apksim.gms` classes loaded | `apksim-gms-` threads |
|---|---|---|
| off | 0 (`GmsGate` only, which is outside the package) | 0 |
| sim, unused | `Gms`, `GmsPackages`, `GmsTable` and their nested classes, and `GmsCommands` once `gms` is asked | 0 |
| sim, location and billing used | 66 with lambdas and nested classes | `apksim-gms-binder` |

Sizes: `apksim.jar` 16,929,970 → 17,242,110 bytes (+312 KB, 1.8%); the AOT cache `app.aot`, trained on the test app
with the switch off, 68,976,640 → 69,025,792 bytes (+48 KB); `android-all-flat.jar` is unchanged but for 7 bytes.

Not measured: `--fcm real` (a connection thread and its sockets), Linux, a large app under `sim` that tries more Play
services modules than it did without them.

## Location

`location.LocationService` answers `FusedLocationProviderClient`, `FusedOrientationProviderClient`, `SettingsClient`,
`GeofencingClient` and `ActivityRecognitionClient`
(serviceId 23, `com.google.android.gms.location.internal.IGoogleLocationManagerService`). The fixes are the framework's
`fused` provider's, so `location LAT LNG`, the routes, `location none` and `--location` apply unchanged; they reach the
client with provider `fused` and the app's wall clock (`clock`). Its `features()` are `location_updates_with_callback`
1, `get_last_location_with_request` 1, `get_current_location` 2, `geofences_with_callback` 1,
`set_mock_mode_with_callback` 1 and `set_mock_location_with_callback` 1: with them a client of 21.1 or later uses only
the codes below; `name_sleep_segment_request` 1 and `google_location_accuracy_enabled` 1 are what the client asks for
before it sends a sleep request or the accuracy query (older ones: "Old clients"). Wire formats were read from location 21.2.0 with `javap`.

| code | call (arguments after the token) | answer |
|---|---|---|
| 90 | last location: LastLocationRequest, LocationReceiver | the receiver's `ILocationStatusCallback` (1: Status, Location): the last fix, or null |
| 92 | current location: CurrentLocationRequest, LocationReceiver; returns an `ICancelToken` binder (2: cancel) | the same callback, once: a fix no older than the request allows at once, else the next one, else null after its duration (30 s when it names none) |
| 88 | register: LocationReceiver, LocationRequest, `IStatusCallback` | status, then fixes |
| 89 | unregister: LocationReceiver, `IStatusCallback` | status; no fix after it |
| 91 | availability: a request, LocationReceiver | `ILocationAvailabilityStatusCallback` (1: Status, LocationAvailability) |
| 67 | flush: `IFusedLocationProviderCallback` | its `onFusedLocationProviderResult` (1: FusedLocationProviderResult) at once |
| 63 | settings check: LocationSettingsRequest, `ISettingsCallbacks`, a String | its `onLocationSettingsResult` (1: LocationSettingsResult): success, or RESOLUTION_REQUIRED (6) with the dialog's PendingIntent when location is off, or accuracy is and a request is not passive |
| 95 | Google Location Accuracy: `IBooleanStatusCallback` | its method 1: Status, boolean (location on and accuracy on) |
| 97 | add geofences: GeofencingRequest, PendingIntent, `IStatusCallback` | status, then transitions |
| 98 | remove geofences: RemoveGeofencingRequest, `IStatusCallback` | status |
| 70 | activity updates: ActivityRecognitionRequest, PendingIntent, `IStatusCallback` | status, then results |
| 5 | the old `ActivityRecognitionApi`'s: interval (long), an int, PendingIntent | results |
| 6 | remove activity updates: PendingIntent | |
| 72 | activity transitions: ActivityTransitionRequest, PendingIntent, `IStatusCallback` | status, then results |
| 73 | remove transitions: PendingIntent, `IStatusCallback` | status |
| 79 | sleep updates: PendingIntent, SleepSegmentRequest, `IStatusCallback` | status, then `gms sleep`'s events |
| 69 | remove sleep updates: PendingIntent, `IStatusCallback` | status |
| 75 | device orientation: DeviceOrientationRequestUpdateData | its `IFusedLocationProviderCallback`, then orientations to `IDeviceOrientationListener` 1 |
| 84 | mock mode: boolean, `IStatusCallback` | status |
| 85 | mock location: Location, `IStatusCallback` | status, then the fix; CommonStatusCodes.DEVELOPER_ERROR (10, "FLP is not in mock mode.") with mock mode off |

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
| LocationRequest (read) | 1 priority (int: 100, 102, 104, 105), 2 interval (long ms), 3 minimum interval (long), 6 maximum updates (int), 7 minimum distance (float m), 10 duration (long), 11 maximum age of the first fix (long) |
| LastLocationRequest (read) | 1 maximum age (long) |
| CurrentLocationRequest (read) | 1 maximum age (long), 3 priority (int), 4 duration (long) |
| LocationResult (written) | 1 list of framework `Location` |
| LocationAvailability (written) | 1, 2 deprecated cell and Wi-Fi status (1), 3 time (0), 4 status (0 available, 1000 not), 6 available (boolean) |
| FusedLocationProviderResult (written) | 1 Status |
| LocationSettingsResult (written) | 1 Status, 2 LocationSettingsStates |
| LocationSettingsStates (written) | 1 GPS and 3 BLE usable (the location setting), 2 network usable (with accuracy too), 4 to 6 present: true |
| LocationSettingsRequest (read) | 1 list of LocationRequest (their priorities) |
| GeofencingRequest (read) | 1 list of ParcelableGeofence, 2 initial trigger (int) |
| ParcelableGeofence (read and written) | 1 request ID, 2 expiration (long, elapsed realtime; -1 never), 3 type (short), 4, 5 latitude, longitude (double), 6 radius (float), 7 transitions, 8 responsiveness, 9 loitering delay (int) |
| RemoveGeofencingRequest (read) | 1 request IDs (string list), 2 PendingIntent |
| ActivityRecognitionRequest (read) | 1 interval (long ms) |
| ActivityTransitionRequest (read) | 1 list of ActivityTransition (1 activity type, 2 transition type) |
| ActivityRecognitionResult (written) | 1 list of DetectedActivity (1 type, 2 confidence), 2 time, 3 elapsed realtime (long ms), 4 an int (0) |
| ActivityTransitionResult (written) | 1 list of ActivityTransitionEvent (1 activity type, 2 transition type, 3 elapsed nanos) |
| SleepSegmentRequest (read) | 2 requested data (0 both, 1 segments, 2 classifications) |
| SleepSegmentEvent (written) | 1 start, 2 end (long ms), 3 status (0 successful, 1 missing data, 2 not detected), 4, 5 unnamed (0) |
| SleepClassifyEvent (written) | 1 time (int seconds), 2 confidence, 3 motion, 4 light, 5 to 7 unnamed (0), 8 boolean (false), 9 int (0) |
| DeviceOrientationRequestUpdateData (read) | 1 operation (1 register, 2 remove), 2 wrapper (1 DeviceOrientationRequest: 2 sampling period, long µs), 3 `IDeviceOrientationListener`, 4 `IFusedLocationProviderCallback` |
| DeviceOrientation (written) | 1 attitude quaternion x, y, z, w (float array), 4 heading, 5 heading error, 6 elapsed realtime (long ns), 7 mask (a byte: 0), 8 float (0), 9 conservative heading error (180) |

**PendingIntent extras**, as the client's own readers take them (the app's PendingIntent has to be mutable, as on a
device). GeofencingEvent.fromIntent: `com.google.android.location.intent.extra.transition` (int),
`…extra.geofence_list` (an `ArrayList<byte[]>` of marshalled ParcelableGeofences) and `…extra.triggering_location`
(Location). ActivityRecognitionResult and ActivityTransitionResult:
`com.google.android.location.internal.EXTRA_ACTIVITY_RESULT` and `…EXTRA_ACTIVITY_TRANSITION_RESULT`, each the
marshalled object. SleepSegmentEvent and SleepClassifyEvent: `…EXTRA_SLEEP_SEGMENT_RESULT` and
`…EXTRA_SLEEP_CLASSIFY_RESULT`, each an `ArrayList<byte[]>` of marshalled events.
LocationAvailability.extractLocationAvailability, in 19.0.1 to 21.2.0: `com.google.android.gms.location.
EXTRA_LOCATION_AVAILABILITY`, a Parcelable of the client's own class, made like a legacy `LocationResult` by the app's
`CREATOR` (a ReflectedParcelable, so R8 keeps its name; an app whose code never reads it may have none, then it is left
out, logged once). The settings dialog's result: `com.google.android.gms.location.LOCATION_SETTINGS_STATES`, the
marshalled LocationSettingsStates.

**Delivery.** One framework listener, on the main looper, only while a request waits (the log says `framework updates
stopped` when the last one goes). Each request's fixes are at least its interval apart by the fixes' own times (a
passive request's: its minimum interval) and at least its minimum distance apart; it ends after its maximum updates or
its duration (app uptime). Registering with a fix already there sends it at once, if no older than the request allows.
A device's location moves once a second (`LocationSim`), so shorter intervals get one a second.
`onLocationAvailability` says false while there is no fix (none set, or `location none`) and true with the next one. A
request made while the location setting is off is told nothing, as on two devices (35 s).
Unbinding drops the connection's listeners, callbacks and pending one-time requests, **not a PendingIntent's updates**:
an idle client unbinds soon after registering one (15 s in the background), and they go on until
`removeLocationUpdates`, their own limits, or the app ends. The next test or launch drops all of them, except that an
app's restart of its own process and a replay get them back (`RestartState`).

**The location setting** (`Settings.Secure.location_mode`, on by default). `location off|on` (`LocationSim`,
`ShadowLocationManager.setLocationEnabled`), `settings put secure location_mode`, `--setting` and the settings dialog
change it; a ContentObserver on it in `LocationSim` and in `Fixes` acts on a change. Off: `LocationSim` disables the
providers (so the framework's listeners get `onProviderDisabled`) and sends no fix, keeping the position for when it is
on again (`location none` keeps the providers off); `ShadowSimLocationManager.getLastKnownLocation` answers null, as
AOSP does, with or without the simulation; `Fixes` answers null to pending `getCurrentLocation`s and new reads (mock
fixes too) and tells subscriptions they are unavailable. Before this, `LocationSim` turned the setting back on with
each fix. `LocationSim` exists from the first `location` command or `--location`: without it a change disables no
provider entry, though `isProviderEnabled` is false anyway while the setting is off.

**Google Location Accuracy** (`LocationSim.ACCURACY_SETTING`, `secure/apksim_location_accuracy`, on when unset). A
device keeps the switch inside Play services; apksim's is a secure setting of its own so that it is saved, observed and
set like the location setting. `location accuracy on|off` sets it. Off: `ShadowSimLocationManager` answers false for
`isProviderEnabled(network)` and no last known network location (Google's reference: the switch is required for the
platform NETWORK_PROVIDER when Play services is it), `LocationSim` disables that provider, and `Fixes` treats balanced
and low power requests as served only while a high accuracy request or pending read waits (GPS is on then) or in mock
mode. The same reference says the switch is required for the fused provider's network locations; that such requests get
nothing without it is an inference from that, not measured, and so is that they see another request's GPS fixes. Passive
requests are served as before, and the fixes' accuracy is not changed.

**Settings check.** It needs the location setting on, and accuracy too when any LocationRequest of it is not passive,
with no permission and with no fix (`location none` is a device with location on and no position): apps that start
updates only after it succeeds do start them. When not met the Status is RESOLUTION_REQUIRED with a PendingIntent for
`SettingsDialog`, a screen with no window, reached like the billing purchase screen (`startIntentSenderForResult`, in
test runs too): it turns on the location setting, and accuracy when the request needed it, and answers RESULT_OK, or
after `gms location next cancel`, once, RESULT_CANCELED. Which requests need accuracy on a device (and `needBle`,
`alwaysShow`) was not measured.

**PendingIntent availability.** A fix's Intent carries the availability too; a change to unavailable (location off,
`location none`, no fix at registration) sends an Intent with the availability alone. Updates removed on a cancelled
PendingIntent as before.

**Sleep** (`Sleep`). `gms sleep classify|segment` sends one event to each request that asked for its kind; times are
the app's clock, a segment ends now. A request for the same PendingIntent replaces the last. ACTIVITY_RECOGNITION is
required to register. Registrations live as the geofences' do.

**Device orientation** (`Orientation`). Each listener registers a listener of its own for the rotation vector sensor at
the requested period (10 ms at least, the sensor's own minimum), so it shares `Sensors`' rates, `settle` skip and test
clock rules. Attitude is the rotation vector's quaternion (device to east-north-up); heading is the azimuth of the
device's +y when its face is within 45 degrees of flat, else of -z. Heading error 5 degrees (made up), no conservative
error. A device without the sensor gets one flat, north-facing orientation. No permission is required. Unbinding drops
the listeners.

**Geofences** (`Geofences`). Kept by request ID (the same ID replaces), at most 100 and 5 PendingIntents
(GeofenceStatusCodes 1001, 1002). While any is registered the framework listener runs, and each fix the fused clients
would get is compared with them. A fix says inside when `distance + accuracy <= radius`, outside when `distance -
accuracy > radius`, and nothing in between (the last side stays; a geofence whose first fixes are in the band has none
yet, so the initial trigger waits). At a geofence's first side (the current fix's at registration, if any) the initial
trigger picks which of its transitions are sent, at once; after it, crossings, each the geofence's notification
responsiveness after the fix that made it, unless a fix crossed back first. The geofences one moment moves the same way
share one event per PendingIntent. DWELL is sent after the loitering delay (app uptime) if no fix left the geofence,
counted from when the entry is reported (after the responsiveness), as `setLoiteringDelay` documents the delay between
ENTER and DWELL; for one found inside at its first side, 4600 ms later than that. Expired ones (elapsed realtime) are
dropped. `location none` changes nothing. A removal by PendingIntent carries an empty list of IDs beside it.

Two devices (mock fixes once a second, radius 200 m, responsiveness 0) showed the rule of the band (3 m: 190 m in,
205 m out; 100 m: in at 90 m and not at 150, out at 320 m and not at 290), DWELL 10.0 s after a crossing's ENTER with a
loitering of 10 s and 34.6 s after registration inside with one of 30 s. Their events after the first came every 5 s
from 4.6 s after registration, so a crossing was reported up to 5 s late; apksim reports it with the fix, plus the
responsiveness, whose documented meaning is how soon the callback should come. Other accuracies, an accuracy above the
radius (never inside here) and a responsiveness above 0 were not measured.

Turning the location setting or accuracy off sends each PendingIntent one Intent with `gms_error_code` 1000
(GEOFENCE_NOT_AVAILABLE, which `GeofencingEvent.fromIntent` reads as `hasError`) and removes every registration; adding
one while either is off fails with status 1000. GeofenceStatusCodes' reference lists both conditions for the code, and
Google's geofencing guide ("Re-register geofences only when required") says an app must add its geofences again after
that alert, so nothing comes back when the switch does. `location none` is not such a condition.

Registrations outlive the app's process as a device's do ([Registrations](#registrations-from-one-launch-to-the-next-registrations)):
`restart` and `process-death` keep them (they keep the Application), a restart of the app's own process and a replay get
the geofences and a PendingIntent's updates back (`RestartState`), and so does the next launch.

**Activity recognition** (`Activities`). The activity is `gms activity TYPE [CONFIDENCE]`'s, STILL 100 at first. Route
kinds (`location run|bike|drive`) do not set it by default: a GPX track has no kind, and a test that sets the activity
itself does not depend on where the route is. With `gms activity routes on`, `LocationSim` tells `Activities` of each
route and fixed position: RUNNING, ON_BICYCLE or IN_VEHICLE with a route, STILL when a position or `location none` takes
its place; a GPX track changes nothing. An update request gets a result at once, at each command and every interval (at least
1 s); walking and running also list ON_FOOT. Two devices lying still did not repeat updates at the interval (they came
at once, then not for a minute or more). A transition request gets nothing for the activity it was registered in (as two
devices; one sent a STILL ENTER a minute later), then EXIT and ENTER in one result at each change it asked for; TILTING
and UNKNOWN change no transition state. Registrations live as the geofences' do.

**Mock mode** (`Fixes`). While on, the fused clients and the geofences get only `setMockLocation`'s fixes (`isMock()`
true; a missing time or elapsed time is filled in), and no last location before the first, nor any with the location
setting off. It takes effect on the caller's thread, where last location is read too, so a read right after sees it. It
belongs to the Application, not the connection, so an unbind does not end it. The mocked fix keeps the app's provider,
as on two devices (`fused` when it has none). The framework's `LocationManager` and `LocationSim` are not touched
(whether a device's `fused` provider of the framework follows Play services' mock mode was not measured). A device
answers `setMockMode(true)` and `setMockLocation` of an app not selected as the mock location app with a
SecurityException ("Caller must be selected as the mock location app in developer settings."). apksim does so only with
`gms location mock-app none` (the secure setting `apksim_mock_location_app`, kept in the slot; `any`, the default, asks
for nothing and `selected` stands for this app), since asking by default would break apps and tests that mock here today.
It does not read the `android:mock_location` app op: apksim's shell has no `appops`. `setMockMode(false)` needs no
permission, as measured.

**Coarse fixes** (`Fudger`, outside `gms`: the framework needs it with the simulation off). A client without
ACCESS_FINE_LOCATION, or a request with `GRANULARITY_COARSE` (LocationRequest field 12, LastLocationRequest and
CurrentLocationRequest field 2; `GRANULARITY_FINE` without the permission is a `SecurityException`), gets AOSP
`LocationFudger`'s coarsening: bearing, speed, altitude and extras removed, an offset (normal, deviation 500 m an axis),
the position snapped to a 2000 m grid, the accuracy at least 2000 m. It is applied at delivery, before a request's
distance filter; geofences (fine only) see the exact fixes. AOSP draws at random and mixes each hour's draw into the
offset (weight 0.03, the old offset's sqrt(1 - 0.03²)); here each hour's draw is a function of the hour of the app's
clock and ANDROID_ID (the data slot's), and the offset is the same mix of the last 8192 hours' draws, computed once an
hour. So it drifts as AOSP's does, and a run with the same slot and `--clock` sees the same coordinates.

**The framework's LocationManager without the fine location** (`ShadowSimLocationManager`, with or without the
simulation), as AOSP's LocationProviderManager: `simulateLocation`, through which `location`, routes and a test's shadow
send fixes, hands coarse ones to listeners, PendingIntents and `getCurrentLocation` (the same `Fudger` and seed as the
fused one, so they agree), keeping the exact ones for `Fixes`, the geofences and the `location` command; every
`requestLocationUpdates` overload raises its interval and minimum interval to MIN_COARSE_INTERVAL_MS (10 minutes); and
the last known location is coarsened from a fix that is replaced only by one more than 10 minutes newer
(`LastLocation.calculateNextCoarse`). `Fixes`' own listener is an `ExactListener`, not throttled; the fused clients are
throttled there instead, to 10 minutes while the fine location is missing (Play services' own throttle is not public:
AOSP's is taken). As AOSP fixes a request's permission level when it is made, a listener or getCurrentLocation consumer
asked for without the fine location is wrapped and stays coarse after a grant; a PendingIntent cannot be, and gets what
the permission allows when the fix is made (a difference). Without either location permission `getLastKnownLocation`,
`getCurrentLocation`, every `requestLocationUpdates` and `requestSingleUpdate` throw SecurityException with
LocationPermissions' message ("uid N does not have android.permission.ACCESS_COARSE_LOCATION or
android.permission.ACCESS_FINE_LOCATION."), as AOSP's LocationManagerService does; apksim answered them with the exact
position before. Removals, flushes and `isProviderEnabled` need none, and `addProximityAlert` and the GNSS callbacks are
not checked. Test providers (`addTestProvider`, `setTestProviderLocation`) are not simulated.

**Disabled providers**, with or without the permission: as AOSP's `onEnabledChanged`, a provider that is disabled
(`location none`, the location setting, Google Location Accuracy for the network one) forgets its last location, exact
and held, and `getLastKnownLocation` answers null while it is; `getCurrentLocation` then answers null at once. `settings
put secure location_mode` in apksim's adb shell goes the way `location off|on` does (providers, their listeners,
MODE_CHANGED). A position given while the setting is off is kept for `location on` in a running instance, and stderr
says it goes nowhere. A test run has no LocationSim: `apksim location LAT LNG|off|on` there (`LocationSim.testRun`)
sends one fix or turns the switch.

**Old clients (before 21.1).** They do not ask for the features above, or not all of them, and send their own codes.
What each version's proxy sends, from the bytecode of 17.1.0, 19.0.1, 20.0.0, 21.0.1 and 21.1.0:

| library | last, current location | updates | availability | geofences | mock mode |
|---|---|---|---|---|---|
| 17 to 19 | 7; current is an update request | 59 | 34 | 57, 74, 2, 3 | 12, 13 |
| 20.0 | 82, 87 | 59 | 34 | 57, 74, 2, 3 | 84, 85 |
| 21.0 | 82, 87 | 88, 89 | 34 | 57, 74, 2, 3 | 84, 85 |
| 21.1 and later | 90, 92 | 88, 89 | 91 | 97, 98 | 84, 85 |

| code | call (arguments after the token) | answer |
|---|---|---|
| 7 | getLastLocation | the Location in the reply |
| 82 | last location: LastLocationRequest, `ILocationStatusCallback` | as 90's, on that callback |
| 87 | current location: CurrentLocationRequest, `ILocationStatusCallback`; returns an `ICancelToken` | as 92's |
| 34 | location availability: the package name | LocationAvailability in the reply |
| 59 | updates: LocationRequestUpdateData | `IFusedLocationProviderCallback` (1: FusedLocationProviderResult), then the fixes |
| 12, 13 | mock mode (boolean), mock location (Location) | none (a location with mock mode off is logged and ignored) |
| 57 | add geofences: GeofencingRequest, PendingIntent, `IGeofencerCallbacks` | its method 1: status code, request IDs |
| 74 | remove geofences: RemoveGeofencingRequest, `IGeofencerCallbacks` | its method 2 (status, IDs) or 3 (status, a null PendingIntent: the client reads the status alone) |
| 2, 3 | the same by PendingIntent, or by a string array of IDs: then `IGeofencerCallbacks`, the package name | the same |

Last location (7, 82, 90) is answered without the main thread: the `GoogleApiClient` form of `getLastLocation` blocks
its thread for the answer. 21.0's also waits for a listener of its own on the main thread, so a call from there gets
null after 30 s (read from its bytecode; not tried on a device). Availability (34) is in the reply too.

Activity recognition uses the codes above (updates: 5 up to 20.0, 70 from 21.0). LocationRequestUpdateData: 1 operation (1 request, 2 remove), 2
LocationRequestInternal, 3 `ILocationListener`, 4 PendingIntent, 5 `ILocationCallback`, 6
`IFusedLocationProviderCallback`. LocationRequestInternal: 1 LocationRequest, 12 a flag only `getCurrentLocation` sets,
14 the maximum age of the first fix. The old LocationRequest: 2 interval, 3 fastest interval, 5 expiration (elapsed
realtime), 6 maximum updates, 7 smallest displacement. A `getCurrentLocation` of 17 to 19 is such a request that
expires after 30 s; with no fix by then it gets an empty LocationResult, from which the client answers null (not
compared with a device). A PendingIntent's updates carry the app's own `LocationResult` object in
`com.google.android.gms.location.EXTRA_LOCATION_RESULT`, made by its `CREATOR` from the bytes above (R8 keeps a
ReflectedParcelable's name and CREATOR).

**Permission.** Every call but the removals, unregister, turning mock mode off, the settings check, the device
orientation calls and `isGoogleLocationAccuracyEnabled` needs a permission, checked at the call: without it the client's
Task fails with `SecurityException`, with two devices' messages (flush and the mock calls name coarse before fine).
Fused location, flush and mock mode: fine or coarse location. Geofences: ACCESS_FINE_LOCATION, and from targetSdk 29
ACCESS_BACKGROUND_LOCATION, without which the Task fails with status 1004 (GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION).
Activity recognition: `android.permission.ACTIVITY_RECOGNITION` (targetSdk 28 and older: the
`com.google.android.gms.permission` one).

**Not simulated:** `needBle` and `alwaysShow` in a settings request, and a coarser or slower fix with accuracy off.
Each unknown code is logged once and counted in `gms`. With location off two devices gave what apksim gives: the
settings check RESOLUTION_REQUIRED, `getCurrentLocation` null at once, availability false, no
`onLocationAvailability` for a request made then, and updates once it is on again. None of the sleep, orientation,
accuracy and availability-extra behaviour has been compared with a device, nor a switch turned off under a running
subscription (apksim tells it unavailable).

**Checked** by `scripts/gms_checks/location.py`: a known fix, `location none`, no fix then `location` changes while
subscribed, the 30 s of `getCurrentLocation`, a closed screen, a denied permission, the settings check, a
`LocationListener` on a moving route, availability, flush, maximum updates, duration and interval, a PendingIntent's
updates in the background after the client unbound, geofences (ENTER, DWELL, EXIT, the initial trigger, expiry, removal,
the background permission, a registration across `process-death`), activity updates and transitions, mock mode, coarse
coordinates, sleep events, orientation following `sensor`, the location setting off (framework and fused answers, a
PendingIntent's availability, the dialog cancelled and accepted), accuracy off (provider, balanced requests, settings
check and dialog), geofences ended by either switch (the fixture's buttons), the `legacy` module's 19.0.1, 20.0.0 and
21.0.1 clients (both forms of the API, a PendingIntent, a geofence, mock mode; with R8 too when `build.sh --release`
built them), and two `--instrument` tests on the same client connection (the fixture's `androidTest`, which its
`build.sh` also builds). Also: DWELL for a geofence added inside, the responsiveness, fixes 100 m accurate around a
geofence's edge, a removal by PendingIntent ending the events, and the framework's LocationManager without the fine
location (coarse, not repeated within the 10 minutes, held last location, gone with `location none` and `location off`),
mock mode with the location setting off.

## FCM

`dev.apksim.gms.fcm`. The client library (cloud-messaging 17.4.0 under firebase-messaging 25.1.3) binds
`com.google.android.c2dm.intent.REGISTER` and talks to a `Messenger`: the same process, so each `Message` and its Bundle
arrive as objects. `IidService` answers with the request's `what` and `arg1`:

| `what` | request (`data` = `{pkg, oneWay, data}`) | answer |
|---|---|---|
| 1, two-way | a token: `sender`, `scope`, `subtype`, `appid`, `gmp_app_id`, the Installations auth token... | `data`: `registration_id`, or `error` |
| 1 with `delete` | `deleteToken` | `data`: `unregistered`=the package |
| 1 with `gcm.topic` | a topic, from older libraries (25.x subscribes over HTTPS itself) | `data`: `registration_id` |
| 2, 3, one-way | a received message, then handled | `ack` |
| 4, one-way | proxy retention: `proxy_retention` (`Rpc.setRetainProxiedNotifications`) | `ack` |
| 5, two-way | a proxied message the app has not read (`Rpc.getProxiedNotificationData`) | `data`: `notification_data`, its RECEIVE intent; empty when none |

| `--fcm` | a token request | messages | what apksim itself connects to |
|---|---|---|---|
| `off` | `FIS_AUTH_ERROR` or `MISSING_INSTANCEID_SERVICE` | `push` | nothing |
| `local` | a token made here | `push` | nothing |
| `real` | Google's | Google's push server, and `push` | `android.clients.google.com`, `mtalk.google.com` |

`off`'s answer is what a phone gave the fixture's made-up project (2026-12-24, `FIS_AUTH_ERROR`): a library that
registers with Firebase Installations first names its app (`firebase-app-name-hash`), and when that registration failed it
sends no `Goog-Firebase-Installations-Auth` token. Any other request (an old library, or one that did get a token from
Installations) keeps `MISSING_INSTANCEID_SERVICE`: no phone was compared for those. Without the simulation nothing
changes: the client finds no Play services at all.

With `off` the bind is still taken: a client that sees this new a Play services binds without asking anything first, and
refusing would say `SERVICE_NOT_AVAILABLE` (which the library retries). `off` starts no thread and writes nothing but
the notification delegate ([below](#proxied-notifications)). A library that looks for Play services before the bind
(`Metadata`) logs `Failed to resolve IID implementation package, falling back` in every mode: the simulated package
lists no `com.google.iid.TOKEN_REQUEST` receiver, and the library goes on to Play services all the same.

**Old libraries** (`TokenRequests`). A client from before the `REGISTER` binding asks by broadcast: `sendBroadcast` of
`com.google.iid.TOKEN_REQUEST` to `com.google.android.gms` (on Android 7 and older, `startService` of `REGISTER`; apksim's
Android is newer). Its extras are the request (`sender`, `scope`, `subtype`, `appid`, `delete`, `gcm.topic`, ...), a
`kid` of `|ID|N|`, and `google.messenger`: the answer is a Message there whose `obj` is a
`com.google.android.c2dm.intent.REGISTRATION` intent with `registration_id`, `unregistered` or `error`, each prefixed
with the `kid` (firebase-iid 11.4.2's `zzl` splits it back). `ShadowSimContextImpl.sendBroadcast` hands it over; the
request is answered like the binding's, on the same thread. Read from the bytecode: which libraries take this path with a
Play services of 12000000 or later, as this one: firebase-iid up to 11.4.2 and play-services-iid up to 11.8.0, which
have no version check; firebase-iid 11.6 and later, play-services-iid 16 and later, and play-services-cloud-messaging 16
and later bind. The fixture's `legacyfcm` module checks both (firebase-messaging 11.4.2 and 21.1.0, the latter with
cloud-messaging 16.0.0).

`push` delivers in every mode, with the priority extras below. The app's own Firebase Installations requests, which a
token request waits for first,
go out as its other traffic does with `off` and `real`: with `--no-network` or a fake project they fail,
firebase-messaging 25.1.3 logs `Failed to get FIS auth token` and asks all the same, with the installation ID it made
itself. With `local` apksim answers those that fail so (below).

`gms fcm` (mode, connection, the token's first 12 characters, the last 4 digits of the device ID), `gms fcm mode
off|local` (a session without `--fcm`; a test run's is put back after the test), `gms fcm disconnect|connect` (`real`),
`gms fcm forget-device` (any mode; not in a test run, which keeps none).

### Registration by installation ID (`CloudMessagingService`)

firebase-messaging 25.1's `GmsRegistrationClient` registers over Play services' `ICloudMessagingService` (serviceId 457,
`com.google.android.gms.cloudmessaging.service.START`, features `register` and `unregister` 1) instead of the Messenger
when both hold: the app's manifest has `firebase_messaging_installation_id_enabled`, and Play services is 261200000 or
later. `register(IRegisterCallback, RegisterRequest, ApiMetadata)` (code 1; `RegisterRequest` 1 sender ID, 2 app ID,
3 API key, 4 installation ID, 5 auth token) is answered `onResult(Status, name, ApiMetadata)` with a name that ends in
the installation ID, which the library checks and keeps as the token; `unregister(IStatusCallback, …)` (code 2) with
success. `--fcm off` answers both with status 13 (`MISSING_INSTANCEID_SERVICE`). Read with `javap` from 17.4.0 and
25.1.3; checked by the fixture's `fidRegistration` build. Not compared with a device: a real Play services also registers
with Google, and what it names the registration is a guess from the one rule the library applies.

### Priority

A RECEIVE broadcast carries `google.original_priority` (the sender's) and `google.delivered_priority` (what the message
arrived with), `high` or `normal`; firebase-messaging's `RemoteMessage.getPriority()` reads the second (else
`google.priority_reduced`, then `google.priority`), `getOriginalPriority()` the first (else `google.priority`).

- `push` sets both under `--play-services sim`: `--priority` (default as HTTP v1's
  [AndroidMessagePriority](https://firebase.google.com/docs/reference/fcm/rest/v1/projects.messages#AndroidMessagePriority):
  `high` for a notification message, `normal` for data) and `--delivered-priority` (default the same). Without the
  simulation a message carries them only when one of the two flags is given, as `push` did before them.
- Real FCM passes on the server's `google.original_priority`, `google.delivered_priority`, `google.priority` and
  `google.priority_reduced` (no sender can send `google.*`; every other such key is still dropped), and sets the
  delivered one to the original when only that came. **Not compared with a device:** that the server sends these keys in
  the MCS stanza's data, and what a device sets when it does not (no field of `mcs.proto` names a priority).

### Proxied notifications

`NotificationProxy`. Android 10 lets an app name a delegate that posts its notifications
(`NotificationManager.setNotificationDelegate`); FCM calls Play services posting a notification message itself
*proxying*. The library side was read from firebase-messaging 25.1.3 and cloud-messaging 17.4.0:

- `FirebaseMessaging` at its first launch sets `com.google.android.gms` as the delegate
  (`ProxyNotificationInitializer`), unless the manifest's `firebase_messaging_notification_delegation_enabled` is false;
  it remembers that it did (`proxy_notification_initialized`) and does not set it again. So the delegate has to outlive
  the app's process, as the system's does: `ShadowSimNotificationManager` keeps it in the slot (with the stand-in on).
- `isNotificationDelegationEnabled()` compares the delegate with `com.google.android.gms`;
  `setNotificationDelegationEnabled` sets or clears it.
- Retention (what 4) is asked for when the app counts delivery metrics (analytics, or export to BigQuery), and the
  library then reads the proxied messages one by one (what 5) to log them. Kept: up to 100.

The Play services side is not published. apksim proxies a message when all of: a notification message (`gcm.n.e`, or
the older `gcm.notification.e`), not `gcm.n.noui` or `gcm.n.dnp` (`proxy: DENY`), the app delegates to Play services and
may post notifications, and either the sender said `proxy: ALLOW` or its priority was lowered (original `high`, delivered
`normal`: FCM's default `IF_PRIORITY_LOWERED`). `ALLOW` has no known mark in a message (the constants of
firebase-messaging 25.1.3 and cloud-messaging 17.4.0 name `gcm.n.dnp` and no other key for `proxy`, and no published
description of the MCS data names one), so real FCM's messages are proxied only when lowered. It posts as
firebase-messaging's `CommonNotificationBuilder` does (title and body or their loc keys, channel, icon, color, tag,
click action or link, the data as the launch intent's extras) and gives the app neither the broadcast nor
`onMessageReceived`. Both `push` and real FCM's delivery (`DeviceControls.receivePush`) go through it. **Not compared
with a device:** that Play services proxies while the app is in front (one public report of firebase-messaging's users),
which extras a tap on a proxied notification gives the app, its tag and channel, and what happens without the
notification permission.

`<slot>.device/gms/fcm-proxy.properties` holds the delegate and the retention, `gms/private/fcm-proxied.json` (0600) the
messages not read yet; recordings leave the latter out. In memory in a test run.

### `--fcm local`

The token is `INSTALLATION_ID:APA91b` + base64url(SHA-256(package, sender, installation ID, generation)): the same
install in the same slot gets the same token, `--fresh` (a new installation ID) another one, and deleting the token
raises the generation. Generations and topics are in `<slot>.device/gms/fcm-local.properties` (nothing secret); test runs
keep them in memory.

### Firebase Installations under `--fcm local`

So that a made-up project works, and nothing has to be reached: `FirebaseInstallations.getId()` and `getToken()`, which
apps and other Firebase libraries call too, fail with such a project or with no network. A real project keeps its real
registration (Remote Config and the like reject a token no server issued), so apksim is only the fallback.

`Net.standIn(host)` is true for `firebaseinstallations.googleapis.com` under `local` (read at every connect, so
`gms fcm mode` changes it). Its connections are routed through the network engine as answered ones (`Route.MITM`), with
no connection to a server when they open. Each request is read whole, then sent on a connection of its own as
`--network-unmatched fetch:` sends one (`serverOrStandIn`, `fetchFromServer`: the app's TLS factory, `--network-host`,
`--network-trust`; 5 s to connect, within the library's 10 s):

| The server | The app gets |
|---|---|
| cannot be reached: no network, `--no-network`, a DNS or TLS failure, `network offline` | apksim's answer |
| 400, 401, 403, 404 (a made-up project's values, or a token apksim made) | apksim's answer |
| anything else, 429 and 5xx too | the server's answer |

apksim's answers are `fcm.Installations`'s, built on the same path as an inspector rule's: shown to the inspector and
kept by a recording, with `X-Apksim-Stand-In: firebase-installations`. The attempt they replace is shown and kept before
them, with the server's status or the failure, marked `_apksimSuperseded` so that no replay answers with it. Formats are
from firebase-installations 19.1.1's `FirebaseInstallationServiceClient` (the fixture's version, read with `javap`): it
reads `name`, `fid`, `refreshToken` and `authToken{token, expiresIn}`, the lifetime as `[0-9]+s`, and gzips what it
sends.

| Request (`/v1/projects/P/…`) | Answer |
|---|---|
| `POST installations` | the request's `fid`, `name`, `refreshToken`, `authToken` |
| `POST installations/FID/authTokens:generate` | `token`, `expiresIn` (`3660s`) |
| `DELETE installations/FID` | `{}` |
| anything else | 404 |

The `fid` is the client's own, as Google's server keeps it: the library makes a random one for each install and keeps it
in the app's data. The tokens are `apksim.refresh.` and `apksim.auth.` + base64url(SHA-256(kind, project, fid)), so the
same install gets the same ones, `--fresh` or a new slot others, and nothing is stored. The `Authorization` header is
not checked.

**Lifetime.** The library keeps the auth token in the app's data and asks again once under an hour of it is left
(`Utils.isAuthTokenExpired`), so apksim's lasts `3660s`, not Google's week: a slot used another way soon asks the server
again. Not an hour or less: such a token is stale as it arrives, and the library's `getToken` Task then completes only if
the clock's second has not turned meanwhile (`GetAuthTokenListener`). The refresh token and the installation ID stay, so
a slot used with `local` should start with `--fresh` when it goes to the real server: the server refuses them, and the
library drops the installation on the first refused call, which fails.

**Order.** An inspector rule that answers or forwards comes first (nothing is asked of the server). Else the server, or
the one `--network-host` maps the host to; replaying, the recording in its place, and apksim where the recording has no
answer (with `--network-unmatched fetch:` it is fetched as any other request, with no fallback). A rule's latency applies;
a patch rule does not, to the server's answer either. `URL.openConnection(proxy)` with the app's own proxy goes to the
engine too, not to the proxy.

**The beam sandbox** (`Net.inMemory`) denies the loopback the engine listens on, which `HttpURLConnection` would use as
its proxy. For this host it connects "directly" instead, on a socket `FakeTlsSocket.Factory` makes unconnected (the
JDK's `HttpsClient` asks the connection's factory for it), whose connect goes through `Net` to the engine in memory, past
a proxy of the app's too.

**A proxy of the app's own** that a client asks to `CONNECT` itself (OkHttp's `.proxy(...)`) has its tunnel opened as
before; when the app then layers TLS on it for this host (`SSLSocketFactory.createSocket(Socket, ...)`), `Net` gives it a
fake TLS socket over a connection to the engine instead (`standInTunnel`), and the tunnel closes with that socket. The
engine's own handshake with the server is not taken for one (`Net.tunnelling`). Offline, only what the engine answers
for this host connects.

A client that looks the host up first still needs DNS (the Firebase library uses `HttpURLConnection` through the engine
as its proxy, which does not). The certificate the app is shown is the recording's, or a placeholder until a server has
been reached: the server's own TLS is checked when the request is sent.

### `--fcm real`

For trying an app by hand and for demos. **It is not deterministic** (delivery time, order and Google's answers are
theirs): tests use `local` and `push`.

The three connections have their own TLS (`Https`): the JDK's provider and trust store, the server's name checked, a
direct socket (the engine's relay while the network is shaped). The app runs in the same JVM, but what it sets for its
own HTTPS (default socket factory or verifier, security providers, cookies, proxy selector) reaches none of them.

**A proxy set for the JVM** (`JvmProxy`) carries all three: `https.proxyHost`/`https.proxyPort` (an HTTP proxy, asked to
`CONNECT`), else `socksProxyHost`/`socksProxyPort` (SOCKS 5), with `http.nonProxyHosts`/`socksNonProxyHosts`, as the
JDK reads them. The properties are read once, when `RealFcm` is made (`Gms.install`, before the app's code), so that a
later `System.setProperty` by the app does not move Google's traffic; a `ProxySelector` is never asked. Both handshakes
are written on the socket (no `java.net.Proxy` socket, which would ask the app's default `Authenticator` for SOCKS
credentials and could not be carried by the engine's relay), then the TLS to Google goes through the tunnel and is
checked as without a proxy. MCS is a raw TLS connection on 5228 or 443, not HTTPS, which the JDK would leave direct with
only `https.proxyHost`; it tunnels too, since a network that needs an HTTP proxy usually blocks 5228 directly, and many
proxies allow `CONNECT` to 443 alone: the port loop tries 5228, then 443. There is no fallback to a direct connection. A
proxy on this machine is reached through `Net.connectOwnViaProxy`, so that offline and the shaped profiles still apply.

**Its password** is taken with the properties, so the app's own `Authenticator` and later `System.setProperty` change
nothing: from the default `Authenticator` (`RequestorType.PROXY` for HTTP; `SERVER` and protocol `SOCKS5` for SOCKS, as
the JDK's `SocksSocketImpl` asks), else from `https.proxyUser`/`https.proxyPassword` (a name other HTTP clients use; the
JDK reads none for HTTPS) or `java.net.socks.username`/`java.net.socks.password` (the JDK's). HTTP gets it as
`Proxy-Authorization: Basic` with the `CONNECT` itself rather than after a 407; the JDK's
`jdk.http.auth.tunneling.disabledSchemes`, which keeps `HttpsURLConnection` from sending Basic through a tunnel, is not
consulted. SOCKS offers the username method (RFC 1929) only when there is a password to give.

The app needs a real Firebase project's values, as on a device: a request for a made-up project is refused
(`FIS_AUTH_ERROR`). At the app's first token request (`apksim-gms-iid`):

1. **Checkin** (`Checkin`): an anonymous Android device, `Build`'s values as the app sees them, no account. Refreshed
   when a token is asked for and it is over seven days old. One device per data slot.
2. **The push connection** (`Mcs`, `apksim-gms-mcs`): TLS to `mtalk.google.com:5228`, else 443; heartbeats and
   reconnect delays (5 s doubling to 5 min) in real time.
3. **register3** (`Register`): the client's own request forwarded as `X-` fields, with the package, its signing
   certificate's SHA-1 and version. `Error=CODE` reaches the app as `CODE`; any other failure as
   `SERVICE_NOT_AVAILABLE`.

The library keeps its token and asks no more, so a launch of a slot that holds a registration connects at once
(`Gms.install` → `RealFcm.resume`; a standby's warm-up has not been told `--fcm` yet, and connects nothing). Without one,
and without a token request, nothing is opened. A message for the app's package becomes the `RECEIVE` broadcast `push`
sends, with `from`, `google.message_id`, `google.sent_time`, `google.ttl`, `collapse_key`, the data and `rawData`; it is
acked once posted to the main thread, where one that beat the launch (Google sends the queued ones at login) waits for
the running instance, 30 s at most. `quit` ends the connection with the process; `restart`, `process-death` and `home`
keep it, as Play services' outlives the app's process. A message waiting for the launch is acked already, so a process
that ends first loses it. When Google refuses the device's credentials (login error 401; another error is only retried)
three times, the slot checks in as a new device and forgets its tokens: the app's cached token receives nothing until
the library asks again (a new app version, or a week). A launch does that once; refused again, it keeps retrying and
`gms fcm` shows the error.

**Kept** in `<slot>.device/gms/private/` (0700, files 0600, renamed into place): `fcm-real.properties` (package, sender,
time, **the token**), and in `device/` under it `checkin.properties` (device ID and security token) and `mcs.properties`
(received message IDs not yet acked). The token is kept whole, unlike the design's "no token stored", so that a push can
be tried by hand: the file is where to read what to send to. A damaged file is renamed to `NAME.corrupt`, said in the
log, and counts as absent.

`--fresh` empties the device folder but for `device/` (`Storage.prepareDeviceDir`): an install's tokens go, the slot's
device stays, so that scripts which always pass `--fresh` do not register a new device with Google on every run. The
device is the slot's, as a phone's GSF ID outlives an app's data. `device/` is inside `.device`, so whatever erases a
slot (`ctl.py erase`, serve's and beam's cleanup) takes it; Wipe Data of an AVD (`--avd-wipe`, a factory reset, also
what `apksim emulator -wipe-data` passes) and `gms fcm forget-device` do too. Files an earlier build kept beside the
tokens move into `device/` at the slot's next launch, before `--fresh` empties anything.

**Deleting old tokens.** The tokens `--fresh` drops are first added to `device/fcm-unregister.properties`
(`Storage.prepareDeviceDir`). The next `--fcm real` launch deletes each at Google (`Register.deleteAll`: register3 with
`delete=1`, the app and the sender, none of the client's extras, which only a running app's library has), on its own
thread (`apksim-gms-unregister`), or from a token request that comes first: once a launch. A deletion names the app and
sender, not the token, so it must never follow a new registration: deletions and registrations hold one lock, and an entry
whose sender has a registration since is dropped unasked. An answer ends an entry, a refusal too unless it says to try
later (`SERVICE_NOT_AVAILABLE`, `INTERNAL_SERVER_ERROR`, `InternalServerError`, `PHONE_REGISTRATION_ERROR`); what is left
is asked again at the next launch. `forget-device` under `--fcm real` deletes its files, then asks for the stored and
pending tokens' deletion on that thread, once, without waiting (the command runs on the main thread, which the watchdog
times); `gms fcm` and the log say what became of it. In other modes, and after `ctl.py erase` or a wipe, Google is not
asked. **Not compared with a device:** that Google accepts a deletion without the client's extras, and which `Error=`
values it gives one.

`forget-device` deletes every file of `device/`, and beside it only those whose names start with `fcm-real.properties`,
`checkin.properties` or `mcs.properties` (damaged, half-written and an earlier build's too): sign-in's `passwords.json`
and `passkeys.json` are in `gms/private` as well, and stay. It also counts up (`Credentials.generation`): a token request
or checkin under way saves nothing from before it, and the request answers `SERVICE_NOT_AVAILABLE`. The app's own
library keeps its token, which no message reaches any more, until its data is cleared or it asks again; the command says
so.

Nothing apksim logs or `gms fcm` prints holds the whole token, the device ID or the security token, and recordings leave
`private/` out. The app's own client library keeps the same token in its data
(`shared_prefs/com.google.android.gms.appid.xml`), which a recording copies with the slot, as it does all app data.

**The network switches.** The tap lists the three connections and the conditions apply to them, so that what a session
did on the network is all in one place. What they carry is this machine's device credentials, so the tap is never given
their bytes (`OwnConnection`): for checkin and register3 it gets a rendering of each exchange (`Authorization` blanked,
whatever `--network-redact` says; both checkin bodies blanked whole; every register3 form field and answer line but a
few known ones blanked), for MCS only byte counts, which lists it as `opaque (not HTTP)`. With the tap off their bytes
and timing are what they were. `Net.connectOwn` connects them: not to mapped hosts, inspector rules (changing the rules
closes none of them), replay or the JVM's proxy selector, and a failure of theirs is not among the app's `network
failures`. A proxy's refusal or a failed TLS handshake is listed as a failed connect (`OwnConnection.failed`). Their
names are looked up in the system's DNS (`Net.ownAddress`), past the placeholder a mapped host gets, and the engine
connects to that address.

| | `--fcm real` |
|---|---|
| `--network replay`, `--no-network`, `--instrument` | refused by the launcher |
| `--network record` | the checkin and register3 exchanges, blanked, and the MCS connection are in the HAR; so is the app's Installations exchange, with its token (`--network-redact`) |
| `network offline`, `--network-profile offline` | token requests fail with `SERVICE_NOT_AVAILABLE`; the connection is dropped, and reopened at `network online` |
| `3g`, `lossy`, latency, bandwidth | carried by the engine's relay, shaped as the app's; an open MCS connection closes when shaping begins |
| `network reconnect` | closes the MCS connection; it reconnects |
| the macOS sandbox | allows the connections (checked on port 5228) |

**Source.** Written from microG GmsCore (Apache 2.0, commit `998388eba3cc2e09deae4a5387c962e3fc6770e4`):
`CheckinClient` and `checkin.proto`, `RegisterRequest`, `PushRegisterManager`, `HttpFormClient`, `McsService`,
`McsInputStream`, `McsOutputStream`, `McsConstants`, and Chromium's `mcs.proto` (BSD) through it. No code is copied; the
protobuf is `Proto`'s own reader and writer. Google publishes none of these protocols and may change them.

**Checks.** `scripts/gms_checks/fcm.py` (`off` and `local`: tokens, messages, priority, delegation and proxied messages,
the `legacyfcm` module's old libraries, and the Installations stand-in through the app's proxy and tunnel, in memory as
the beam sandbox, and against inspector rules) and `scripts/gms-fcm-loopback-check.py` (checkin, register3, MCS, a proxy
set for the JVM and its password, the priority extras, the credential files, `--fresh` and the deletion of what it drops,
the tap, inspector rules, `network failures` and the conditions against TLS servers on the loopback), neither of which
reaches Google; `scripts/check-inspector-rules.sh` checks that a paused capture keeps no forward rule's answer; by hand,
`scripts/gms-fcm-real-check.py`: the protocol classes and then the fixture against Google's servers.

**Checked** (2026-12-23): checkin, login, heartbeat, reconnect, `network offline`/`online`, `disconnect`/`connect`; an
app with a real project's values got a token and the next launch of its slot connected with no request.

**Not done:** proxy authentication other than Basic and RFC 1929.

**Secrets stay on their machine.** A slot packed for another one (`SlotPack.pack`: a tab's "With its data" move, and
a checkpoint's `data.zip`) leaves out `<slot>.device/gms/private`, as a recording's copy of the slot does: real FCM's
registration and tokens, saved passwords and passkeys' private keys. The app's own data goes as it is, its Firebase
library's copy of the token among it, so the moved app asks for no token until it has a reason to and a push to the old
one does not arrive. A saved session reopened or copied on the same machine (`SlotPack.copy`) keeps the folder: its
copy is written back over the saved slot. `scripts/gms-fcm-loopback-check.py` checks what a move leaves out.

## Google sign-in

Every way an app signs in with Google or asks for its APIs, answered without Play services' screens except where the
user has something to choose or confirm (`dev.apksim.gms.signin`):

- **Credential Manager** (`CredentialService`, the framework's `credential` service, which androidx.credentials asks
  first on API 34+): `GetGoogleIdOption`, `GetSignInWithGoogleOption` (with the account screen), and passwords and
  passkeys (below). Any other option finds no credential, creating anything else finds no provider,
  `clearCredentialState` succeeds, and `prepareGetCredential` fails as unknown.
- **One Tap and Identity** (`IdentityService`: `beginSignIn`, `getSignInIntent`, the phone number hint;
  `CredentialSavingService`: `savePassword`, `saveAccountLinkingToken`), **the authorization API**
  (`AuthorizationService`) and **GoogleAuthUtil**
  (`TokenService`): below.
- **The old `GoogleSignIn` intent** (`SignInActivity`, the `GOOGLE_SIGN_IN` screen) and its service (`SignInService`,
  serviceId 91): `signOut` succeeds, `silentSignIn` answers `SIGN_IN_REQUIRED` unless the library still has its saved,
  unexpired account, `revokeAccess` forgets which accounts have signed in to the app and what was granted (all of them:
  the call does not name one) and succeeds, or answers `SIGN_IN_REQUIRED` when none had.

The account is the browser's with `--google-account oauth` ("A real sign-in"), else `--google-account`'s, or else the one
`gms signin account EMAIL [NAME...] [PHOTO_URL]|none` or the account screen last chose,
kept in `<slot>.device/gms/signin-account.properties`. The option wins at each launch, so that a script's launch line
says who signs in; the command wins from then to the app's end. Its ID is 21 digits from the email's SHA-256, the same
in every run; without a name it has the email's local part. `gms signin next ok|cancel|error CODE` sets what one
sign-in request answers, after which the account applies again (`ok` answers it without a sheet or screen, also "Sign in
with Google", `getSignInIntent` and the phone number hint; consent screens are `gms signin consent`'s; `next wait` leaves
the next `GoogleSignIn` screen unanswered). `gms signin` shows the
account, that choice and the last
request.

**What the app asks for is kept to.** A hosted domain (`setHostedDomainFilter`, `setHostedDomain`) other than the
email's leaves no credential; a hosted domain of `*` takes any address outside `gmail.com` and `googlemail.com`. An
account name (`setAccountName`) other than the email, or with no account at all, fails the old API with
`INVALID_ACCOUNT`, before the domain is looked at.

| Case | Credential Manager | GoogleSignIn |
|---|---|---|
| account | a `GoogleIdTokenCredential` (ID = email, ID token, names) | `RESULT_OK`; ID token with `requestIdToken`, email with `requestEmail`, names with the `profile` scope |
| no account, or another hosted domain | `NoCredentialException` (`GetSignInWithGoogleOption`: the account screen) | `RESULT_CANCELED`, 12501 `SIGN_IN_CANCELLED` (another hosted domain: after the screen to add an account) |
| another account name, with or without an account | | `RESULT_CANCELED`, 5 `INVALID_ACCOUNT` |
| `next cancel`, or backing out of a screen | `GetCredentialCancellationException`, "[16] Cancelled by user." | `RESULT_CANCELED`, 12501 |
| `next error CODE` | `GetCredentialUnknownException` with the code in its message | `RESULT_CANCELED`, status CODE (13 reads as 12501) |
| `filterByAuthorizedAccounts` and the account never signed in to this app, or revoked | `NoCredentialException` | |
| the simulation off | never answered (Robolectric's binder), as without it | fails with 12500, as without it |

**Compared with devices** (2026-12-24, two phones on Android 16): `revokeAccess` with no sign-in is 4, and a
`GoogleSignIn` request naming an account the phone has not is 5 with no screen (asked with a hosted domain too). Left
different on purpose:

- `GetGoogleIdOption` with a web client ID that Google does not know is `NoCredentialException` on a phone with accounts
  (the unregistered ID is the likely cause). apksim cannot check a client ID, so it signs in (in a real sign-in Google
  shows its error page and the request is canceled at the timeout).

"Sign in with Google" (`GetSignInWithGoogleOption`) on a phone opens the screen that chooses or adds an account, with or
without one, and backing out of it is `GetCredentialCancellationException` "[16] Cancelled by user.": apksim's account
screen does the same. With a hosted domain that no account is in, a phone shows the screen to add an account (one with a
PIN asks for it first, which apksim does not) for `GetSignInWithGoogleOption` and for `GoogleSignIn` with
`setHostedDomain`; backing out is the same exception, and 12501. apksim's screen then starts at adding an account.

Which accounts have signed in is kept in `<slot>.device/gms/signin.properties`, the scopes granted and tokens cleared in
`signin-grants.properties`, and a real sign-in's accounts and grants in `gms/private` (`--fresh` empties them; in memory in
a test run). A recording copies `signin.properties`, `signin-grants.properties` (emails in its keys),
`signin-account.properties` and `signin-phone`: use a made-up address and number.
`--instrument` runs answer both ways (the old one's screen as described under "Where it hooks").

**A simulated account's ID token is fake** (`IdToken`, `TestKeys`). It is a JWT of the account's claims (`iss`
`https://accounts.google.com`, `aud` the server client ID, `sub`, `email`, `name`, `hd`, `picture`, `nonce`, `iat`, `exp` an hour on the
app's clock) signed RS256 with a test key of apksim's, so that a developer's test server can run its whole verification
with only the key source changed. **Whatever verifies it against Google's keys rejects it** (Google's tokeninfo,
Firebase Auth's `signInWithCredential`, an app server's Google library as configured). `gms signin`, and the log line of
a sign-in that gave one out, say it is fake.

- **Issuer.** Google's, not one of apksim's own: a server's issuer check stays as in production. A production server
  still rejects the token, since its `kid` (the key's RFC 7638 thumbprint) is none of Google's.
- **The key** is one per computer: `gms-signin-key.pem` in the user's settings folder (`$APKSIM_CONFIG_DIR`, else
  `$XDG_CONFIG_HOME/apksim`, else `~/.config/apksim`), RSA 2048, PKCS#8 PEM, 0600. Not in the state folder, which is
  per checkout and which apps may write, nor in a slot, so `--fresh` keeps it and a recording never has it. The
  launcher names the file (`-Dapksim.gmsKey`) and, on a Mac, makes it before the sandbox, which refuses the write and
  allows reading this one file in `~/.config`. The allow rule is in every launch's profile, because a standby's is
  fixed before its options are known: an app run without the simulation can read the test key too. The sandbox matches
  resolved paths, so the launcher turns the file's name into its real path (`resolve_gms_key`) for both the rule and
  the property, with builtins only unless the key file is itself a link. A beam instance
  cannot (its profile denies the home folder). Elsewhere (Linux) the instance makes it at the first use.
- **Temporary key.** Where the file cannot be read or made (beam, a read-only home, a damaged file), the instance signs
  with a key of its own and logs it: sign-in still answers, and `gms signin jwks` gives that key.
- **JWKS:** `gms signin jwks` (one line; not recorded, as a query; MCP's `device` tool has it) and `apksim gms-jwks`
  (`TestKeys.main` on a plain JVM; never a temporary key). apksim serves no JWKS URL: the developer serves the file.
- **Replay.** On another computer the signature differs, so a recorded request that carries a token does not match
  byte for byte there.

### A real sign-in (`--google-account oauth`)

`GoogleOAuth`. **One path gives every account and token:** `Accounts.take()` (which `gms signin next` answers) and then
`Accounts.google(outcome, Ask(clientId, nonce, hostedDomain, loginHint), then)`, which calls `then` at once for a
simulated account, and in this mode later, on the main thread, with an `Accounts.Account` that holds Google's token and
its `given_name`, `family_name` and `hd` (`Accounts.Google`) and its `picture` as the photo. `IdToken.make` returns that
token as it is. A new API that needs an account or an ID token goes through the two.

**The other sign-in APIs.** No account screen opens: it would add a simulated account, which ends the mode. "Sign in with
Google" and `getSignInIntent` open the browser (`Screens.Page.await` says so on the latter's screen), a saved sign-in
sheet of Credential Manager or One Tap has one "Sign in with Google in your browser" entry, and `gms signin next ok`
cannot skip the browser. Account linking names no account.

**The flows** are OpenID Connect's implicit and hybrid ones: `https://accounts.google.com/o/oauth2/v2/auth` with
`response_type=id_token`, and `token` and `code` before it when the request wants access or a server auth code;
`scope=openid email profile` and the request's; the web client ID, the app's nonce (else 24 random bytes: the flows
require one), a random `state`, `hd` and `login_hint` when the app named a hosted domain or account (or one is
remembered), and `redirect_uri=http://localhost:PORT/apksim-oauth` (8642 unless `oauth:PORT` says). With a code also
`access_type=offline`. **Never `include_granted_scopes`:** the token would open whatever Google holds for this client
from elsewhere, more than the app is told it has; the scopes granted before in the slot are named in `scope` instead.

**`prompt`** is what keeps a token from being issued with no one asked, since a browser that is signed in and has
consented redirects back by itself. `select_account` for a sign-in. For access, `consent` (`consent select_account` with
no account known) whenever the slot has not granted all the request asks, after `revokeAccess`, and for
`forceCodeForRefreshToken`; `GoogleSignIn` with access always `consent select_account`, as the account is chosen in the
browser. `none` for a silent fetch, only for what the slot has granted; else absent. A consent screen's `prompt` is
decided when the screen comes up, not when the request was made.

Google redirects there with `id_token`, `access_token`, `expires_in`, `scope` and `code`, or `error`, and `state`, in
the URL's fragment, which no server receives: the page apksim serves posts it back. Chosen over:

- **Code with PKCE.** A web client's code is exchanged only with its client secret (Google's discovery document lists
  `client_secret_post` and `client_secret_basic` alone for the token endpoint), which the user would have to give apksim
  in a file. An installed-app client needs none, but its ID token's `aud` is that client, not the app's server client ID.
  The hybrid flow gives the access token and leaves the code for the app's server, so apksim needs no secret at all.
- **`response_mode=form_post`.** It saves the page's script, but posts from an https page to http, which a browser may
  warn about. The loopback handler takes the same form either way.

**Constraints:** the client is a web client with exactly that redirect URI (the port cannot be any); Google's guidance
prefers the code flow to the implicit one, and could restrict it; the tokens pass through the browser (the fragment is
wiped from the history entry). A server auth code is tied to the redirect URI, so the app's server must send
`http://localhost:PORT/apksim-oauth` when it exchanges one (docs/play-services.md says how).

**Tokens and grants.** `GoogleOAuth.Held` keeps each flow's account (with its ID token) and access token **in memory
only**, until a minute before Google's `expires_in` (an ID token: an hour). A token is given again only for **exactly**
its scopes beyond the sign-in's (so a request that opts out, or `getToken`, never gets a wider one); a newer one stands
for those of the same scopes, `clearToken` forgets one and `revokeAccess` all. What the account allowed is `Accounts`'
grants, the same as a simulated account's but in `gms/private`, where `oauth.properties` also has the web client the app
last named, the account last signed in and whether `revokeAccess` came since the last consent. The grants and the
signed-in accounts are keyed by the address in lower case (an app may spell it another way than Google does). Server
auth codes are never kept: a request for one always asks Google.

**Silent flows** (`prompt=none`) are made only for scopes granted in the slot, and not after `revokeAccess`. One waits
30 s, cancels no other and is not canceled by a sign-in. The same request made meanwhile (client, account, scopes, no
server auth code) joins it rather than opening another tab, which `open -g` puts behind the person's windows. One that
Google would not answer is not made again for 5 minutes, or until a flow with the person succeeds: it goes straight to
the screen.

**`revokeAccess` counts.** Each flow notes the count when it is made; an answer from before is none: nothing is kept or
granted, and the app gets a cancel (for a silent one, the consent screen). The count is looked at again on the main
thread, where the answer is given. A flow ends under `Accounts`' lock and then `GoogleOAuth`'s, the order `revoke` takes
them in.

**What a request is made as.** Its server client ID; `authorize` without offline access and `oauth2:` name none, so
then the app's `default_web_client_id` string (first: a rebuilt app may belong to another project than the slot
remembers), else the last one a request named (`GoogleOAuth.clientId`), else status 10 or
`UNREGISTERED_ON_API_CONSOLE` (`GoogleSignIn`: 10). A device uses the app's Android client, which has no redirect URI
apksim could use.

| Request | Live token or ID token held | Granted in the slot | Not granted |
|---|---|---|---|
| `authorize` | given at once (with offline access: never) | silent flow, then the screen if Google wants the person | `hasResolution()`, `prompt=consent` |
| `getToken` | given at once | silent flow while the caller waits (never on the main thread), else `NeedPermission` | `NeedPermission`, `prompt=consent` |
| `GoogleSignIn` with scopes or `requestServerAuthCode` | | the chooser and Google's consent | the same |

The consent screen of `authorize` and `getToken` is `Screens.browser`: it says the sign-in is in the browser and finishes
with what came back; `gms signin consent deny` answers it instead (`allow` cannot answer for Google). `getToken`'s
another account than the named one, and `GoogleSignIn`'s unticked scopes, are not granted.

**The loopback** listens on `127.0.0.1`, and on `::1` where an interface has it, only while a sign-in waits, on
`apksim-gms-oauth` threads; a port it cannot bind there fails the sign-in, whatever the reason, since whoever holds it
would get the browser's answer. An answer with no waiting flow's `state` is rejected (400) and they go on waiting. One
server answers all waiting flows; one sign-in for the person waits at a time: a new one cancels the last. The time limit
does not end a sign-in whose answer is being checked, and the browser is told when its sign-in had already ended. The ID
token is checked before the app gets anything: RS256 against the keys
at `https://www.googleapis.com/oauth2/v3/certs` (fetched at each sign-in by `fcm.Https`, so that nothing the app set for
its HTTPS applies; the network tap lists the request and the conditions apply to it, and a failed TLS handshake as a
failed connect; it goes direct, not through the JVM's proxy that `--fcm real` uses), `iss`, `aud`, `nonce`, `exp` on
the computer's clock, `at_hash` with an access token and `c_hash` with a code (both required, as OpenID Connect requires
them there), `email` and `sub`. An access token or code that was not asked for is dropped. apksim logs the authorization
URL and the account's email, never a token or code; the flight recorder and the network tap see none of the loopback's
requests.

**A late answer.** The loopback stays for 10 minutes after a flow ended whose tab was opened and has not answered
(timed out, replaced): the redirect then finds the page that wipes the fragment from the address bar, and is told the
sign-in has ended. A flow that was answered leaves nothing listening. What remains: a tab that answers after apksim has
quit, or after those 10 minutes, shows an error page with the tokens in its address, and whoever holds the port gets
them.

**Waiting.** The app's activities may be relaunched while the browser is open (`recreate`, a rotation, a new locale):
`ActivityResults` knows a requester by its `ActivityController`, so the new instance gets the result, as on a device.

| Case | `CommonStatusCodes` (`GoogleSignIn`; `authorize`'s screen 16) | Credential Manager |
|---|---|---|
| `access_denied`, no answer in 300 s, a newer sign-in | 12501 | `TYPE_USER_CANCELED` |
| no client ID | 10 | `TYPE_UNKNOWN` |
| `network offline`, Google's keys not read | 7 | `TYPE_UNKNOWN` |
| a token that does not verify, another `error`, the port not free | 8 | `TYPE_UNKNOWN` |
| `requestIdToken` absent (`GoogleSignIn` only) | 12501 | |

The codes are apksim's choice from the libraries' constants, not compared with a device. The hosted domain is checked
against `hd`, not the email's domain. `filterByAuthorizedAccounts` with no account that has signed in to the app answers
`NoCredentialException` without the browser. A replay does not restore `oauth`.

**Not done:** canceling the browser sign-in when the app cancels its request (a Credential Manager request that was
cancelled is just not answered), refreshing without a browser tab (there is no refresh token without the client secret),
a silent ID token for `silentSignIn` (it still answers from the library's saved account) or for Credential Manager, and
revoking at Google. The codes and exceptions of `authorize` and `getToken` are from the libraries' constants and
behaviour, not compared with a device.

**Failures of Google's page.** A client ID, redirect URI, scope or `response_type` Google does not take stays on its
error page with no redirect: a timeout (300 s, a silent one 30 s and then the screen), whose message in `gms signin`
says to look there.

**Checks.** `scripts/gms_checks/oauth.py` runs the sign-ins and the access APIs against a fake Google in the script:
`APKSIM_GOOGLE_OAUTH_TEST=http://127.0.0.1:PORT` (`-Dapksim.googleOAuthTest`) replaces the authorization endpoint with
`PORT/auth` and the keys with `PORT/certs` and opens no browser, so the script requests the logged URL itself.
`APKSIM_GOOGLE_OAUTH_TIMEOUT` (`-Dapksim.googleOAuthTimeout`) shortens the 300 s. With the first set, the launcher says
so, and `gms signin` and the log call the tokens a test server's. **Tried against Google once** (2026-12-24, the web
client of a new Cloud project; docs/play-services.md "A real Google sign-in" has the steps): the redirect URI, the
sign-in in a real browser and the token the app got, which Google's `tokeninfo` confirms (`iss`, `aud`, the app's nonce,
RS256). **Not tried against Google:** access tokens, server auth codes (that Google's ID tokens carry `at_hash` and
`c_hash` for them, without which apksim refuses the answer), silent requests (`prompt=none`), the exchange of a code, and
what a server or Firebase Auth makes of the ID token.

### Passwords and passkeys

Unlike the simulated ID token, these can be real: nothing of Google's has to sign them, so a relying party's test server
can check a passkey of apksim's as any other. The framework's requests carry androidx.credentials' Bundles (keys
`androidx.credentials.BUNDLE_KEY_…`, as 1.6.0 writes and reads them):

| Request (`type`) | Read | Answered |
|---|---|---|
| create `android.credentials.TYPE_PASSWORD_CREDENTIAL` | `ID`, `PASSWORD` | an empty Bundle |
| create `androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL` | `REQUEST_JSON` | `REGISTRATION_RESPONSE_JSON` |
| get password | `ALLOWED_USER_IDS`, `IS_AUTO_SELECT_ALLOWED` | `ID`, `PASSWORD` |
| get public key | `REQUEST_JSON` | `AUTHENTICATION_RESPONSE_JSON` |

- `Passwords` keeps one per ID and website, `Passkeys` one per relying party and user ID, both as JSON in `gms/private` (0600, so
  recordings leave them out; in memory in a test run).
- What a hand edit or a bad disk left wrong is as absent and logged, never an exception in the app's call: a file that
  is not a JSON array is kept as `NAME.corrupt` (its parse error is not logged, as org.json quotes the input, secrets
  and all), a password entry without a password and a passkey without a usable ID and key are passed over, and so is a
  `signin-account.properties` without an email address.
- **The sheet.** A request with a password or passkey option collects every credential its options allow (option order,
  newest first; the security key's passkeys before the device's; a Google ID option's account too) and shows a sheet
  (`Screens.use`): **Continue** for one, a button each for several. It is skipped for the only password when its option
  allows auto select (never for a passkey, whose option androidx.credentials always marks so), and by `gms signin next
  ok`, which takes the first. A request for the account alone is answered at once. Back is `TYPE_USER_CANCELED`; a
  cancelled `CancellationSignal` closes the sheet. No screen lock is asked for. `next cancel|error` applies to any get
  request with a simulated option, and to a create request. The sheet was not compared with a device.
- **Saving** (a create request) shows a sheet with **Continue** (`Screens.save`) once the request has been checked (the
  site, the security key, `excludeCredentials`, the extensions); Back is `CreateCredentialException.TYPE_USER_CANCELED`
  "[16] Cancelled by user.". `next ok` saves without it, `next cancel` cancels, `next error CODE` is `TYPE_UNKNOWN`
  with the code. `savePassword` has its own screen, which `next ok` skips too. The sheet and the create request's cancel
  message were not compared with a device.
- **Passwords saved on a website** (`password add ... https://SITE`, `site` in `passwords.json`) are offered only when
  the manifest's `asset_statements` meta-data (a string resource) names the site, by an `include` of a file of its host or
  a `web` target with `get_login_creds`, directly or in an included file, and the site's `assetlinks.json` gives the app
  `get_login_creds`, as Google's Credential Manager setup asks for passwords. An app's own saved passwords need neither.
- A passkey needs its site's word ("Digital Asset Links").
- A passkey is an EC P-256 pair (SunEC by name, whatever providers the app adds). Registration: attestation `none`,
  AAGUID 0, a 16-byte credential ID, the COSE key, also as `publicKey`. Sign-in: `SHA256withECDSA` over
  authenticatorData and the clientDataJSON hash. The origin is `android:apk-key-hash:` and the base64url SHA-256 of the
  APK's first signing certificate.
- The device's are synced passkeys: flags UP|UV|BE|BS (WebAuthn: backup eligible, backed up), a counter that stays 0,
  which WebAuthn takes as none, so a sign-in writes nothing; always discoverable and verified.
- `excludeCredentials` naming a saved one fails as `InvalidStateError`, `pubKeyCredParams` without ES256 as
  `NotSupportedError`, a request without its required members as `DataError` (`CreatePublicKeyCredentialDomException`,
  `GetPublicKeyCredentialDomException`). `allowCredentials` limits the sign-in; with none saved that fits it is
  `NoCredentialException`. A relying party ID that is a public suffix is refused (`AssetLinks.publicSuffix`: a name
  with no dot, or one Guava's `InternetDomainName.isPublicSuffix` lists, the copy of the public suffix list in the
  runtime's relocated Guava), as is an IP address or a part of one (a last label of digits).
- A request value that cannot be read (a challenge, a credential ID or a prf input that is not base64url, an origin that
  is no URI) is `DataError` or `SecurityError` before any sheet; if asking the site fails unexpectedly, the request fails
  as `TYPE_UNKNOWN` (`beginSignIn`: status 8). A request cancelled while its site is asked is not answered, and nothing
  is saved or signed. A passkey keeps the backup eligibility it was registered with (`backup` in `passkeys.json`; one
  saved before had none).

**The security key** (`gms signin securitykey`) is a second store (`gms/private/securitykey.json`); whether one is
plugged in is in memory. While it is, `authenticatorAttachment` absent or `cross-platform` makes the credential on it, and
a sign-in offers those of its credentials that the request allows (with no `allowCredentials`, the discoverable ones)
before the device's. Flags UP (and UV unless `userVerification` is `discouraged` or the key has no PIN, `no-uv`), no BE/BS,
a counter that counts from 1, transports `usb`. `residentKey` `required` or `preferred` (or `requireResidentKey`) makes a
discoverable credential; others are found by `allowCredentials` only and have no `userHandle`. `userVerification`
`required` on a `no-uv` key is `NotAllowedError`. `cross-platform` with no key plugged in is
`CreateCredentialCancellationException`: a device waits for a key until the user gives up.

**Extensions** (WebAuthn Level 3; both authenticators alike): `credProps` (`rk`); `largeBlob` (`support` `required`
fails on a non-discoverable credential, `write` needs one `allowCredentials` entry and a discoverable one); `prf` (`eval`,
`evalByCredential`: HMAC-SHA-256 with a secret made from the private key over SHA-256("WebAuthn PRF" 0 input)). Google
Password Manager supports `largeBlob` and `prf` for its passkeys by WebAuthn-L3 support tables of 2026; neither was
compared with a phone. Others are ignored, as WebAuthn says of unknown ones. One Tap's result carries `prf`'s values in
the FIDO library's object, which has no field for `largeBlob` (21.0.0).

**A privileged browser:** `setOrigin` needs `android.permission.CREDENTIAL_MANAGER_SET_ORIGIN` (else the framework's
`SecurityException`); Google Password Manager's own list of browsers is not applied. The RP ID then has to be the
origin's host or a parent domain of it (`https`, or `http://localhost`; else `SecurityError`), `assetlinks.json` is not
read, and with a client data hash that hash is signed and `clientDataJSON` is `{}`. A passkey made so is not marked
`verified` for the app.

**Not done:** hybrid passkeys (another device's, reached by a QR code and Bluetooth: there is no second device or radio).

### The old API in an R8 release build

The library's `SignInHubActivity` reads the screen's success result as a `signInAccount` Parcelable extra of its own
class `SignInAccount`, so the simulation must make one of the app's objects. It can, in a release build too:
`SignInAccount`, `GoogleSignInAccount` and `SignInConfiguration` implement `ReflectedParcelable`, and
play-services-basement's consumer rules keep the names of those classes and every `Parcelable`'s `CREATOR`. The
simulation loads the class by name from the app's loader and calls its `CREATOR` on SafeParcel bytes. A failure needs no
object: the hub makes the `Status` from an int extra `errorCode`. A library version whose classes this cannot read
fails the sign-in with `INTERNAL_ERROR`. Check the release build with `testapks/gms-fixture/build.sh --release`, then
`scripts/gms-check.py all --only signin --apk .../apk/release/gms-fixture-release.apk`.

| | SafeParcel fields used |
|---|---|
| `SignInConfiguration` (extra `config`, read) | 5 `GoogleSignInOptions` |
| `GoogleSignInOptions` | 2 scopes, 3 account, 4 idTokenRequested, 7 serverClientId, 8 hostedDomain |
| `SignInAccount` (written) | 4 email, 7 `GoogleSignInAccount`, 8 user ID (4 and 8 must not be empty) |
| `GoogleSignInAccount` | 2 id, 3 idToken, 4 email, 5 displayName, 8 expiry, 9 storage key, 10 scopes, 11, 12 names |
| `Scope` | 1 version, 2 URI |

`ISignInService` (descriptor `...auth.api.signin.internal.ISignInService`): 101 `silentSignIn`, 102 `signOut`, 103
`revokeAccess`, each `(ISignInCallbacks, GoogleSignInOptions)` and answered on the callback's code of the same number.

### Accounts and grants

`signin.Accounts`: the one simulated account (`--google-account EMAIL[,NAME][,PHOTO_URL]`, where the URL is what follows
the first `,http://` or `,https://`, so a comma in a name stays in the name; `gms signin account EMAIL [NAME] [URL]`,
where a last word that is an http(s) URL is the photo), the next answer, the next consent, and in the slot the accounts
that signed in (`signin.properties`) and the scopes granted and tokens cleared (`signin-grants.properties`). `openid`,
`email` and `profile` (and their `userinfo.` forms) count as granted once the account has signed in. `revokeAccess`
of either API forgets both files.

The ID token has `hd` for an address that is not `gmail.com` or `googlemail.com` (the same rule a requested hosted
domain is matched by) and `picture` for a photo. `signin.FakeTokens`: a server auth code is `4/apksim-` and the hash of
(sub, client ID), an access token `ya29.apksim-` and the hash of (sub, the sorted scopes, how many such tokens the app
has cleared). Nothing accepts them.

### One Tap, authorization and GoogleAuthUtil

Read from play-services-auth 21.6.0 and play-services-auth-base 18.0.10 with `javap`; the GoogleAuthUtil path also from
auth-base 18.3.4, whose codes are the same. A request object is `writeInt(1)` and its bytes, or `writeInt(0)`.

| interface | code | call | answer |
|---|---|---|---|
| `...auth.api.identity.internal.ISignInService` | 1 | beginSignIn: `IBeginSignInCallback`, BeginSignInRequest, ApiMetadata | callback 1: Status, BeginSignInResult (1 PendingIntent) |
| | 2 | signOut: `IStatusCallback`, a session ID, ApiMetadata | status |
| | 3 | getSignInIntent: `IGetSignInIntentCallback`, GetSignInIntentRequest, ApiMetadata | callback 1: Status, PendingIntent |
| | 4 | getPhoneNumberHintIntent: `IGetPhoneNumberHintIntentCallback`, request (not read), a session ID, ApiMetadata | callback 1: Status, PendingIntent |
| `...auth.api.identity.internal.ICredentialSavingService` | 1 | saveAccountLinkingToken: `ISaveAccountLinkingTokenCallback`, SaveAccountLinkingTokenRequest, ApiMetadata | callback 1: Status, SaveAccountLinkingTokenResult (1 PendingIntent) |
| | 2 | savePassword: `ISavePasswordCallback`, SavePasswordRequest, ApiMetadata | callback 1: Status, SavePasswordResult (1 PendingIntent) |
| `...auth.api.identity.internal.IAuthorizationService` | 1 | authorize: `IAuthorizationCallback`, AuthorizationRequest | callback 1: Status, AuthorizationResult |
| | 3 | revokeAccess: `IStatusCallback`, RevokeAccessRequest (not read) | status |
| | 4 | clearToken: `IStatusCallback`, ClearTokenRequest (1 token) | status |
| `com.google.android.auth.IAuthManagerService` | 5 | getToken: Account, scope, Bundle; two-way | a Bundle: `tokenDetails` {`TokenData`}, or `Error` |
| | 2 | clearToken: token, Bundle; two-way | a Bundle with `booleanResult` |

`features()` name the Features the client asks before it sends a call, with versions above its minimums
(`auth_api_credentials_begin_sign_in` 9, `..._sign_out` 2, `..._authorize`, `..._revoke_access`, `..._clear_token` 1,
`..._save_password` 4, `..._save_account_linking_token` 3, `get_sign_in_intent` 6, `get_phone_number_hint_intent` 3).

| SafeParcelable | fields by number |
|---|---|
| BeginSignInRequest (read) | 1 password options (1 supported), 2 Google ID token options (1 supported, 2 server client ID, 3 nonce, 4 filterByAuthorizedAccounts), 4 auto select, 6 the old passkey options (1 supported, 2 challenge, 3 rpId), 7 passkey JSON options (1 supported, 2 request) |
| SignInCredential (written) | 1 id, 2 to 4 names, 5 photo Uri, 6 password, 7 ID token, 9 FIDO PublicKeyCredential |
| PublicKeyCredential (written) | 1 id, 2 type, 3 rawId, 5 assertion response (2 key handle, 3 clientDataJSON, 4 authenticatorData, 5 signature, 6 userHandle), 7 extension outputs (4 prf: 1 enabled, 2 first and second results), 8 attachment; the FIDO library's `toJson`, which androidx calls, makes the JSON from these |
| GetSignInIntentRequest (read) | 1 serverClientId, 2 hostedDomain, 4 nonce |
| SavePasswordRequest (read) | 1 SignInPassword (1 id, 2 password) |
| SaveAccountLinkingTokenRequest (read) | 1 consent PendingIntent, 3 service ID, 4 scopes |
| AuthorizationRequest (read) | 1 scopes, 2 serverClientId, 3 offline access, 5 account, 6 hostedDomain, 8 forceCodeForRefreshToken, 10 optOutIncludingGrantedScopes |
| AuthorizationResult (written) | 1 serverAuthCode, 2 accessToken, 4 grantedScopes, 5 GoogleSignInAccount, 6 PendingIntent |
| GoogleSignInOptions (read) | 5 server auth code requested (with 2, 3, 4, 7, 8, below) |
| GoogleSignInAccount (written) | 6 photo Uri, 7 serverAuthCode (with the fields below) |
| TokenData (written, made by the app's `CREATOR`) | 1 version, 2 token, 4, 5 false, 6 scopes |

The result of a One Tap or authorization screen is an Intent with `status` (the marshalled Status) and
`sign_in_credential` or `authorization_result`, which `getSignInCredentialFromIntent` and
`getAuthorizationResultFromIntent` read; the phone number hint's is the String extra `phone_number_hint_result`
(`getPhoneNumberFromIntent`).

The codes: `beginSignIn` with nothing to offer is 16 (`CANCELED`) with Play services' "Cannot find a matching
credential."; the phone number hint with no number is 16 with "No phone number is found on this device." (the message of
public reports; `SignInClient`'s reference says the hint fails when there is none); a canceled screen is
`RESULT_CANCELED` with a Status of 16, and so is "Never" on the password screen; `gms signin next error CODE` is the Status of
the callback. `getToken` errors are the strings the library maps (`zzby`): `NeedPermission` (with `userRecoveryIntent`,
from which it throws `UserRecoverableAuthException`), `BadUsername` (another account than the simulated one),
`INVALID_SCOPE`, `NetworkError` (for `next error 7`) and `Unknown`. **None of these was compared with a device.** The
library's `IGoogleAuthService` client (serviceId 224) is behind a flag that is off in 18.0.10 and gone in 18.3.4, so only
the bound service is answered.

### Sign-in screens

A screen is `signin.ScreenActivity`, one class for them all, in the app's package (added to the package's activities when
first used): the app's activity is paused under it as under Play services' screen. What it shows is a
`Screens.Content` kept by number; its Intent's data names the number (`apksim-gms:screen/N`), so it is drawn again from it
after a recreation, and typed text survives in views with ids. The app's `Application` is swapped for a blank one while
the framework creates it, so that none of the app's `ActivityLifecycleCallbacks` (and `ProcessLifecycleOwner`'s counts)
hear of it. Back and a touch outside cancel.

**What else does not see it.** androidx.test's `ActivityLifecycleMonitor` (a callback apksim adds drops the screen's
status at each stage the monitoring instrumentation reports) and `PackageManager`'s `getPackageInfo` and
`getInstalledPackages` activity lists (`ShadowSimPackageManager`). It stays in the app's package: Robolectric's
`ActivityController.attach` and every relaunch look it up as `(application package, class)`, so it cannot belong to Play
services' package, and `getActivityInfo` by that name still answers. Its windows are in the process, so Espresso finds
them, and Espresso Intents records `Screens.show`'s start (Credential Manager's screens), which a device's system server
starts.

**Espresso Intents and Play services' screens** behave as on a device (`IntentStubsTest`): a stub replaces what the app
starts through `Instrumentation`, so both of `GoogleSignIn`'s starts and Billing's `ProxyBillingActivity`, but never the
Play Store's purchase screen, which is started from an `IntentSender`: `Activity.startIntentSenderForResultInner` calls
`IActivityTaskManager.startActivityIntentSender` itself (read in the android-all jar), past `Instrumentation`, where the
stubs are. A test that hands the app a `GoogleSignIn` result itself would get the screen's too, since the stand-in's
screen answers with no one to touch it; `gms signin next wait` makes the next one wait (`Accounts.takeWait`), as a
device's does.

One Tap's screens that ask nothing finish as soon as they are up. The consent, account, saved sign-in, linking, phone
number and password screens ask; their results go to the activity that asked (`ActivityResults` delivers to its successor after a recreation).
Credential Manager's account screen has no requester: it starts over the app, and a cancel of the request's
`CancellationSignal` closes it without an answer. `GetSignInWithGoogleOption` has the answer type of
`GetGoogleIdOption` and keys of its own (`...googleid.siwg.BUNDLE_KEY_SERVER_CLIENT_ID`), which is how it is told apart.

**Account linking** (`saveAccountLinkingToken`): the screen names the app, the account (chosen or added first when there
is none) and the scopes; `gms signin consent` answers it. Agreeing starts the app's `consentPendingIntent` for a result
over it (in a test run too: a for-result start from the stand-in's screen is carried out). `RESULT_OK` with a non-empty
`extra_token` (`EXTRA_TOKEN`) finishes with `RESULT_OK`, anything else with `RESULT_CANCELED` and Status 16. Google would
exchange the code at the app's token endpoint: apksim drops it, unlogged. The flow is that of Google's "Link from your
platform"; its screen and codes were not compared with a device.

### Digital Asset Links

`signin.AssetLinks`: a passkey is made or used only while `https://RP/.well-known/assetlinks.json` gives
`delegate_permission/common.get_login_creds` to the app's package and a certificate of its signing history (200,
`application/json`, redirects not followed, `include` followed, 10 files at most; a file out of reach makes the site
unreachable only when no other names the app). The request is apksim's own
`HttpURLConnection` through `Net.openConnection`, so the tap, record, replay, `--network-host`, conditions, offline and
the sandbox apply, with `Net.platformTls` (the JDK's trust and `--network-trust`) instead of the app's socket factory,
and none of the app's default hostname verifier. A `CookieHandler` the app set as default still applies: the JDK has no
per-connection way around it.
It runs on `apksim-gms-signin`, as do a Credential Manager get with a passkey option or a website's password, a create,
and `beginSignIn`.

A file answered 200 as JSON is kept in memory for the time its server says (`Cache-Control: max-age`, else `Expires`,
where one that cannot be read has passed; `no-store` and `no-cache` keep nothing), at most 8 days (Google's limit for its Digital Asset Links statements), an hour
when it says nothing (our choice), on the app's clock (the `clock` command moves it). Refusals and failures are
not kept.

Refused, the request fails with `DataError`, "RP ID cannot be validated." (what Play services' code 50152 says; an empty
rpId and one with a scheme have its messages for those), unless another option of the request answers. A site that cannot
be asked (an IOException or a 5xx) allows the sign-in with a passkey that was made while the site listed this certificate
(`verified` in `passkeys.json`), and nothing else: a device keeps what it verified, and has Google's server fetch the
file, which needs the site and the network. The error, and both offline cases, were not compared with a device.

## Billing

`dev.apksim.gms.billing` answers the Play Store's `IInAppBillingService` (a direct binding), the purchase screen and
the store's dialogs. No money moves, and **the purchase signature (`INAPP_DATA_SIGNATURE`) is never Play's**: it is
empty, or made with the developer's `--billing-key` ([Signatures](#signatures)). An app or a server that verifies it
with the Play Console's licence key rejects the purchase, and the Google Play Developer API knows no such token or
external transaction token. What can be tested is the app's flow (connect, products, buy, cancel, pending, errors,
restore, acknowledge, consume, declined payments, alternative billing and offers) and its own signature check against a
test key, not a real purchase, payment or refund.

### Transactions

Read from the bytecode of 9.2.1 (its AIDL proxy and `BillingClientImpl`), and for the calls it no longer makes from
4.1.0's proxy and the public AIDL, and confirmed with the fixtures (9.2.1, and 4.1.0, 5.2.1 and hand-written
transactions in `testapks/gms-fixture/billing-legacy`). Arguments are int, String, Bundle (`writeInt(1)` then the
Bundle) and callback binders; a two-way answer is `writeNoException`, then for a Bundle `writeInt(1)` and the Bundle.
1201 and 1301 are two-way calls too (answered with `writeNoException`, the result then coming through their callback);
1401–2101 are one-way. Every callback interface has one method, code 1, that takes a Bundle. A code that is not
answered is logged, listed by `gms`, and gets an `UnsupportedOperationException`.

| Code | Call: arguments | Sent by | Answer |
|---|---|---|---|
| 1 | isBillingSupported: api, package, type | `startConnection`, from API 30 down until one answers 0 | int by api, as devices answered 1–40: 3–29 → 0, 30 and 31 → 3, else 6 |
| 10 | isBillingSupportedExtraParams: the same, with a Bundle | libraries before 9 | as 1 (not measured apart) |
| 2101 | initialize: api (25), package, extras, `IInAppBillingInitializeCallback` | `startConnection`, after code 1 | callback: `RESPONSE_CODE`, `BILLING_API_VERSION_KEY` 29, `ENABLED_SUBSCRIPTION_CLIENT_ACTIONS_KEY` (a Bundle of booleans named by `SubscriptionManagementAction`) |
| 901 | getSkuDetailsExtraParams: api, package, type, {`ITEM_ID_LIST`}, extras | `queryProductDetailsAsync`, 20 IDs a call; `querySkuDetailsAsync` of 4 and 5 | `DETAILS_LIST` and `UNFETCHED_PRODUCT_LIST`, JSON strings (no proto); a `SkuDetails` reads the same fields |
| 2 | getSkuDetails: api, package, type, {`ITEM_ID_LIST`} | the old AIDL | as 901 |
| 8 | getBuyIntentExtraParams: api, package, productId, type, developerPayload, extras (`additionalSkus`, `additionalSkuTypes`, `SKU_OFFER_ID_TOKEN_LIST`, `developerBilling…`) | `launchBillingFlow` | `RESPONSE_CODE`, `BUY_INTENT` (a PendingIntent) |
| 3 | getBuyIntent: api, package, sku, type, developerPayload | the old AIDL | as 8 |
| 7 | getBuyIntentToReplaceSkus: api, package, old SKUs (a string list), new SKU, type, developerPayload | the old AIDL | as 8, replacing an owned one of the old SKUs |
| 11 | getPurchasesExtraParams: api, package, type, continuation token, extras (`includeSuspendedSubscriptions`) | `queryPurchasesAsync` | `INAPP_PURCHASE_ITEM_LIST`, `INAPP_PURCHASE_DATA_LIST`, `INAPP_DATA_SIGNATURE_LIST` |
| 4 | getPurchases: api, package, type, continuation token | the old AIDL | as 11, without suspended ones |
| 9 | getPurchaseHistory: api, package, type, continuation token, extras | `queryPurchaseHistoryAsync` (removed in 8) | as 11, the last purchase of each product, each a `PurchaseHistoryRecord`'s JSON |
| 902 | acknowledgePurchase: api, package, token, extras | `acknowledgePurchase` | `RESPONSE_CODE` |
| 12 | consumePurchaseExtraParams: api, package, token, extras | `consumeAsync` | `RESPONSE_CODE` |
| 5 | consumePurchase: api, package, token | the old AIDL | an int, not a Bundle |
| 801 | getSubscriptionManagementIntent: api (26–30), package, productId or null, `subs`, extras (`subscription_management_action`, `purchase_token`) | `launchSubscriptionManagementActionFlow` | `RESPONSE_CODE`, `SUBSCRIPTION_MANAGEMENT_INTENT` (a PendingIntent); 5 for a token or product of no subscription ever owned, -2 for another action |
| 1201 | in-app messages: api, package, extras (`KEY_CATEGORY_IDS`), callback | `showInAppMessages` | callback: `RESPONSE_CODE` 0, and `KEY_LAUNCH_INTENT` with a declined payment (without it the library reports no action needed) |
| 1301 | billing config: api (18), package, extras, callback | `getBillingConfigAsync` | callback: `RESPONSE_CODE` 0, `BILLING_CONFIG` = `{"countryCode":"KR"}` (a JSON string; `BillingConfig` reads nothing else) |
| 1401 | alternative billing: same shape | `isAlternativeBillingOnlyAvailableAsync` | callback: 0, or 3 (not enrolled) |
| 1501 | same shape | `createAlternativeBillingOnlyReportingDetailsAsync` | callback: `CREATE_ALTERNATIVE_BILLING_ONLY_REPORTING_DETAILS` = `{"externalTransactionToken":…}`, or 3 |
| 1601 | same shape; `showBillingProgramInformationDialog` adds `REQUEST_PARAMS` | `showAlternativeBillingOnlyInformationDialog`, `showBillingProgramInformationDialog` (29 and up) | callback: `ALTERNATIVE_BILLING_ONLY_DIALOG_INTENT`, none once accepted; 3 for another program |
| 1701 | external offers: same shape | `isExternalOfferAvailableAsync` | callback: 0, or 3 |
| 1801 | same shape | `createExternalOfferReportingDetailsAsync` | callback: `CREATE_EXTERNAL_PAYMENT_REPORTING_DETAILS`, or 3 |
| 1901 | same shape; `launchExternalLink` adds `REQUEST_PARAMS` | `showExternalOfferInformationDialog`, `launchExternalLink` | callback: `EXTERNAL_PAYMENT_DIALOG_INTENT`; 3 (the link, not enrolled) |
| 2001 | delegateToBackend: extras (`REQUEST_METADATA`, `REQUEST_PARAMS`), callback | `isBillingProgramAvailableAsync`, `createBillingProgramReportingDetailsAsync`, `getBillingChoiceInfoAsync` | callback: `BILLING_RESULT`, `RESPONSE_DATA` |

The protobuf of 1601, 1901 and 2001 (field numbers from the generated classes' message info; `fcm.Proto` reads and
writes it): `REQUEST_PARAMS` is a `google.protobuf.Struct` of strings (`BILLING_PROGRAM`; for the link
`externalOfferBillingProgram`, `externalOfferUri`, `externalOfferLaunchMode`; for the information dialog
`developerBillingProgram`), `REQUEST_METADATA` names the method in field 6 (`isIndirectBillingProgramAvailable`,
`createIndirectBillingReportingDetails`, `getBillingChoiceInfo`) and `BILLING_RESULT` is response code 1 and message 2.
`RESPONSE_DATA`: the reporting details are `{2: {2: token}}`; the choice info is `{1: image URL, 2: loyalty text}`; the
availability's must be there, and is read for billing choice only, as `{2: {1: choice screen type (1 developer, 2
Google), 2: external link available}}`. For billing choice the library reads it whatever the code, and reports an error of
its own without field 2, so a refusal carries an empty one.

### Features

`isFeatureSupported` asks the service nothing: the library sets one flag per feature when `initialize` is answered, from
`BILLING_API_VERSION_KEY` alone (`BillingClientImpl`'s version comparisons in 9.2.1), and answers OK or
FEATURE_NOT_SUPPORTED (-2) from the flag, and DEVELOPER_ERROR (5) for a string it does not know. apksim answers 29, so
every feature of the library's is OK, as on the devices:

| `FeatureType` | String | From version | Calls it gates | apksim |
|---|---|---|---|---|
| `SUBSCRIPTIONS` | `subscriptions` | 3 | 901, 8, 11, 902 with type `subs` | simulated |
| `SUBSCRIPTIONS_UPDATE` | `subscriptionsUpdate` | 5 | 8 with `oldSkuPurchaseToken` | simulated |
| `PRICE_CHANGE_CONFIRMATION` | `priceChangeConfirmation` | 8 | none in 9.2.1 | nothing to answer |
| `IN_APP_MESSAGING` | `bbb` | 12 | 1201 | simulated: a declined payment |
| `CROSS_SELL` | `aaa` | 15 | none in 9.2.1 | nothing to answer |
| `PRODUCT_DETAILS` | `fff` | 17 | 901 | simulated |
| `BILLING_CONFIG` | `ggg` | 18 | 1301 | simulated |
| `ALTERNATIVE_BILLING_ONLY` | `jjj` | 21 | 1401, 1501, 1601 | simulated once enrolled |
| `EXTERNAL_OFFER` | `kkk` | 24 | 1701, 1801, 1901 | simulated once enrolled |
| `INCLUDE_SUSPENDED_SUBSCRIPTIONS` | `nnn` | 26 | 11 with `includeSuspendedSubscriptions` | simulated: account hold and pauses |

The strings with no public constant; the names are the ones `BillingClientImpl` logs them under:

| String | The library's name | From | What it gates in 9.2.1 | apksim |
|---|---|---|---|---|
| `ccc` | `MULTI_ITEM` | 16 | 8 with several products | simulated (several products, add-ons) |
| `ddd` | `PER_TRANSACTION_OFFER` | 14 | `SKU_OFFER_ID_TOKEN_LIST` in 8 | simulated (offer tokens) |
| `eee` | `PBL_FOR_PAYMENTS_GATEWAY_BUYFLOW` | 16 | nothing an app calls | not simulated: no public call |
| `hhh`, `iii` | `QUERY_PRODUCT_DETAILS_WITH_SERIALIZED_DOCID`, `…_DEVELOPER_SPECIFIED_ACCOUNT` | 18, 20 | extra values of 901 the library fills itself | ignored: no public call |
| `lll` | `MULTI_ITEM_WITH_SEASON_PASS` | 23 | nothing an app calls | not simulated: no public call |
| `mmm` | `AUTO_PAY` | 24 | `autoPayBalanceThresholdList` in 8, from no public builder | not simulated |
| `ooo` | `GIFT_CODES_PURCHASE` | 28 | an offer token with `:` is refused below it | not simulated: only Play makes such tokens |
| `ppp` | `SUBSCRIPTION_MULTI_QUANTITY` | 28 | a quantity per product, which no public builder sets | not simulated |

**Why 29** (`BillingService.API_VERSION`, the one place): it is what both devices' Play Store answered
`isBillingSupported` with (the library's `w0` asks from 30 down), and what their connected clients held. 26 is what a
query for suspended subscriptions needs (below it the library fails such a query itself), 27 the billing programs' calls,
29 `showBillingProgramInformationDialog`. From 30 the library would also take a management flow without a product ID.

From 21 the library's `PURCHASES_UPDATED` receiver asks its sender for
`com.google.android.finsky.permission.PLAY_BILLING_LIBRARY_BROADCAST`, so the app is granted it for that one send.

### Compared with devices

Two devices (Android 16, Play Store 55.1.15), with the fixture's unpublished app, which has no products and is enrolled
in nothing (2026-12-24). The response codes are what apksim took from them; its debug messages and screen texts are its
own. A client with `enableAlternativeBillingOnly()` and `enableExternalOffer()` was answered as one without.

| Call | Devices | apksim |
|---|---|---|
| `isBillingSupported`, API 1–40 | 1–2: 6; 3–29: 0; 30–31: 3; 32–40: 6 | the same |
| `isFeatureSupported`: the ten features; `ccc`–`ppp`; `qqq` | OK; OK; 5 | the same |
| `getBillingConfigAsync` | OK, the account's country | OK, the billing country set, else the locale's |
| `isAlternativeBillingOnlyAvailableAsync`, `createAlternativeBillingOnlyReportingDetailsAsync`, `isExternalOfferAvailableAsync`, `createExternalOfferReportingDetailsAsync` | 3 (BILLING_UNAVAILABLE) | the same, not enrolled |
| `showAlternativeBillingOnlyInformationDialog` | 0, a Play screen; Back: 1 | the same (a screen with OK) |
| `showExternalOfferInformationDialog` | 0, a "server error" screen; Back: 6 | the same |
| `isBillingProgramAvailableAsync` of 1, 3, 4; of 5 (billing choice) | 3; 6 | the same, not enrolled |
| `showBillingProgramInformationDialog(5)`, a made-up token | a "something went wrong" screen; Back: 1 | the same, not enrolled |
| `acknowledgePurchase`, `consumeAsync` of an unknown token | 5 (DEVELOPER_ERROR) | the same |
| `showInAppMessages` | no action needed | the same, with no declined payment |
| a purchase of a product the store does not have | `launchBillingFlow` OK, then the store's error screen; closed, the listener gets 6 (ERROR). The app is unpublished, so a published app's missing product may differ | the same |
| 4.1.0 `queryPurchaseHistoryAsync` | 6, "Server error" (the app is unpublished) | OK and the history; 6 after `gms billing published off` |

The last row is kept apart on purpose: the same devices answered `queryPurchasesAsync` and `querySkuDetailsAsync` OK, so
6 is most likely Play not knowing the app, and apksim imitates an unpublished one only when asked: `gms billing
published off` (kept in `billing.json`) makes code 9 alone answer 6.

**Not compared with a device:** `launchExternalLink` and `createBillingProgramReportingDetailsAsync` of an app not
enrolled (apksim's 3), every answer to an enrolled app (the dialogs, reporting details, the choice screen,
`UserChoiceDetails`), the program calls' answers to billing choice other than availability and the information screen,
a consumed or refunded token (answered as an unknown one), declined payments and their message's result, the history
records, the old calls' answers, everything under [Offers](#offers), [Prepaid and installment plans](#prepaid-and-installment-plans),
[Price changes](#price-changes) and [Subscriptions over time](#subscriptions-over-time), and the codes of the management
flow.

### Alternative billing and offers

`gms billing enroll PROGRAM on|off` with `alternative-billing-only`, `user-choice-billing`, `external-offer` (program 3),
`external-content-link` (1), `external-payments` (4), `billing-choice` (5, Google Play draws the choice screen) or
`billing-choice-developer-screen` (5, the app does; it wins when both are on); none by default, kept in `billing.json`.
The builder's `enableAlternativeBillingOnly` and `enableBillingProgram` are not seen by the service, so they are not
asked for.

- **Information dialogs** (1601, 1901): a PendingIntent in the answer, which `ProxyBillingActivityV2` starts for a result;
  `StoreScreens` shows Continue/Cancel and answers `RESPONSE_CODE` 0 or 1. The alternative billing one is not sent again
  once accepted (the library answers OK without it), until `gms billing clear` or the enrollment is taken away. Not
  enrolled, 1601 and 1901 send a screen with OK alone that answers 1 (alternative billing and billing choice) or 6
  (external offers), as the devices' screens did on Back.
- **External links** (1901 with `REQUEST_PARAMS`): the same dialog, naming the URI. Accepted, a link the Play Store would
  open (`LAUNCH_IN_EXTERNAL_BROWSER_OR_APP`) is logged and not opened.
- **User choice billing:** the library adds `enableAlternativeBilling` to the buy extras when a
  `UserChoiceBillingListener` is set (and for `developerBillingOptionParams`, told apart by `developerBillingProgram`).
  Enrolled, the purchase screen asks "Google Play" (then `gms billing next` as usual) or "Alternative billing": the result
  is `RESPONSE_CODE` 0 and `ALTERNATIVE_BILLING_USER_CHOICE_DATA` (`externalTransactionToken`, `products` with
  `productId`, `productType`, `offerToken`, and an `originalExternalTransactionId` the flow gave), which
  `ProxyBillingActivity` turns into the listener's call. Nothing is bought.
- **Developer billing option:** `enableDeveloperBillingOption` (which the library takes only with a
  `DeveloperProvidedBillingListener`) puts `developerBillingProgram`, `developerBillingLinkUri`,
  `developerBillingLaunchMode` and `externalTransactionToken` in the buy extras. Enrolled in external payments, or in
  billing choice with Google's screen, the purchase asks as above; "Alternative billing" answers the same extra, with
  `linkUri` and the app's token (else a new one), which the library gives the developer billing listener. With launch mode
  1 the link a device would open is logged.
- **Billing choice:** `getBillingChoiceInfoAsync` answers an image URL that never resolves
  (`https://apksim.invalid/play-billing-choice.png`) and no loyalty text; `showBillingProgramInformationDialog` shows
  Continue/Cancel until accepted once.
- **External transaction tokens** are `apksim-external.N.hash`, counted in `billing.json`.

### Offers

`dev.apksim.BillingSpec` (JDK only, so `serve` checks `--billing` with the same rules) reads a product: a one-time price,
or a subscription's base plans, each with offers of pricing phases. The short form (`price`, `period`) is one base plan
`base` whose offer token is `apksim.offer.ID`; other plans and offers have `apksim.offer.ID.PLAN[.OFFER]`. The rules
follow Play Console's help "Understanding subscriptions" (support.google.com/googleplay/android-developer/answer/12154973):
phases are a free trial (price 0) or an introductory price for 1–52 periods before the plan's own price; eligibility is
new customer acquisition (`new-subscription`: never had this subscription; `new-app`: never had any subscription of the
app), upgrade (`upgrade:ID`: has that subscription now) or developer determined (`developer`, the default: Play does not
check); an offer's tags are the plan's and its own.

`ProductDetails` lists, per plan, the eligible offers (in the file's order) and then the plan, with `pricingPhases`:
each offer phase with `recurrenceMode` 2 (FINITE_RECURRING) and its cycles, the plan's with 1 and 0 (a prepaid plan's
with 3, NON_RECURRING). A free phase's
`formattedPrice` is `Free`. The top-level `price` and `subscriptionPeriod`, which pre-offer clients read, are the first
plan's; a purchase without an offer token takes it. The purchase screen checks each subscription's token again: an
unknown or ineligible one ends as a product the store does not have (the error screen, then 6). History decides "never
had": consumed, refunded and expired purchases count, until `gms billing clear` or `--fresh`.

### Prepaid and installment plans

A base plan's `type` is `auto-renewing`, `prepaid` or `installments` (developer.android.com/google/play/billing/subscriptions
"Prepaid plans integration" and "Installment subscriptions integration"; the lifecycle page's prepaid section).

- **Prepaid:** no offers (Play Console's are for auto-renewing plans), no grace period; `autoRenewing` false; it expires
  at its end. A purchase of a prepaid plan of a product already owned prepaid is a top-up (no `SubscriptionUpdateParams`
  needed, always CHARGE_FULL_PRICE): a new token, order ID and time, unacknowledged, ending the plan's period after the
  time left; the old purchase goes when it is paid. The lifecycle page allows one unconsumed top-up at a time
  (`allowExtendAfterTime`): another before the added time begins answers 7 (ITEM_ALREADY_OWNED; the code is not
  compared). The library takes `enablePrepaidPlans` for pending ones; apksim does not check it. No management actions.
- **Installments:** monthly, sold in BR, FR, IT and ES only (the billing country; a subscription with no plan there is
  unfetched with status 4). `installmentPlanDetails` carries `commitmentPaymentsCount` and
  `subsequentCommitmentPaymentsCount`. Cancel and price changes take effect at the commitment's end ("the commitment is
  firm"); a free trial is no payment of the commitment, an introductory price is. A replacement from an installment plan
  to another kind of the same subscription ends as a product not sold (6).

`purchaseState`, acknowledgement and the management flow otherwise follow the auto-renewing ones.

### Price changes

Following developer.android.com/google/play/billing/price-changes and the lifecycle page. `gms billing price
ID[/PLAN] PRICE` sets what new purchases pay (kept in `billing.json`, applied over the catalog until `product add`,
`remove` or `clear` of the ID, or `--fresh`); `opt-in|opt-out` also ends the plan's legacy cohort: each subscriber's term gets the change (`Term.Change`), which
applies at the first base-plan renewal on or after its date, and within an installment commitment not before its end.
A decrease's date is the change's, an opt-in increase's 37 days later (unconfirmed until accepted; then the renewal ends
the subscription instead), an opt-out's 30 days later (Play's notice is 30 or 60 days by country). The latest change
replaces an earlier one; the subscriber's own price drops it. Offer phases keep their price. `CONFIRM_PRICE_CHANGE`
is available from the change on (Play notifies subscribers 30 days before the charge, after a 7-day freeze).

**Price step-up** ("Price step-up consent", South Korea only): a purchase of an offer with the billing country `KR` needs
consent before each step up in price (offer phase to phase or to the plan), available (`CONFIRM_PRICE_STEP_UP`) in the 30
days before; without it the renewal ends the subscription. Play can ask at signup; apksim's purchase screen does not.

### Subscriptions over time

A paid subscription keeps a `Term`: its base plan, the end of the period paid for and its price, what the plan's periods
cost this subscriber, the offer phases still to come, the grace days, a scheduled pause and, while paused, when it
resumes, a price change and consent, and an installment commitment's payments. Nothing runs on a
timer: every read of the purchases first brings each one to the app's clock (`SimClock`: `clock`, `--clock`), in UTC
calendar arithmetic (January 31 plus a month is February 28, then March 28). Following
developer.android.com/google/play/billing/lifecycle/subscriptions:

| State | Listed | Then |
|---|---|---|
| Active | yes | at the period's end, renews: the next offer phase, else the plan's period |
| Cancelled | yes, `autoRenewing` false | at the period's end, gone |
| Pause scheduled | yes | at the period's end, paused for the length (no charge) |
| Paused | only with suspended ones, `suspended` true | at the pause's end, the next period starts then; `resume` starts it now |
| Grace period | yes | after `gracePeriod` days (at least 1: the silent grace period), account hold; cancelled, gone |
| Account hold | only with suspended ones, `suspended` true | 60 days after the decline, gone; paid, the next period starts then |
| Prepaid | yes, `autoRenewing` false | at the period's end, gone |

`gms billing payment TOKEN grace` declines the renewal as due now (the period's end moves to now), `hold` as if the grace
period had just passed; `ok` in the grace period keeps that date (the next renewal follows from it), on hold it starts a
new period. Cancelling a paused or held subscription ends it at once. A subscription on account hold may be bought
again, which replaces it (the lifecycle page allows resubscribing during the hold). Expired purchases stay in the
history. Order ID, token and purchase time stay across renewals (`getOrderId` returns the initial order's for a renewal,
by its reference). Pause lengths are Play's: 1–4 weeks for a weekly plan, 1–3 months otherwise. A subscription with
add-ons follows its first product's plan and offer.

`Purchase` JSON carries `subscriptionClientActions` (`getAvailableSubscriptionManagementActions` intersects it with the
initialize answer's set): active `CANCEL`, `PAUSE` (`RESUME` once a pause is scheduled); paused `CANCEL`, `RESUME`;
cancelled `RESTORE`; declined `CANCEL`, `FIX_PAYMENT`; with a price to accept, also `CONFIRM_PRICE_CHANGE` or
`CONFIRM_PRICE_STEP_UP`; prepaid none. The 801 PendingIntent opens `StoreScreens`: a confirmation (for a
pause, the lengths), then `RESPONSE_CODE` 0 to the flow's listener and a `PURCHASES_UPDATED` broadcast with the purchase
as it is now (an empty list for one that is gone), or 1 with nothing sent; an action the purchase no longer has shows
"not available", answers 1 and sends the purchase, as
developer.android.com/google/play/billing/subscription-management-actions describes. Play's set of actions per state is
not documented (its page names `CANCEL`, `RESTORE` and `CONFIRM_PRICE_STEP_UP` as possible): `PAUSE`, `RESUME`,
`FIX_PAYMENT` and `CONFIRM_PRICE_CHANGE` are apksim's reading of the enum.

### Subscription center

An app links to it with `ACTION_VIEW` of `https://play.google.com/store/account/subscriptions`, optionally with
`sku=…&package=…` (developer.android.com/google/play/billing/subscriptions, "Use deep links to allow users to manage a
subscription"). `GmsActivities.storeLink` takes it with the Play Store's package or none, instead of the Mac's browser or
"intent leaves the app". `StoreScreens` lists the app's paid subscriptions (none for another `package`), or with `sku` the
one that has it, and each can be cancelled, resubscribed, resumed (paused) or its new price accepted. It pauses the activity under it and resumes
it after (a device stops it too), so an `onResume` query sees the change. Not simulated: pausing and changing the payment
method there (`gms billing pause`, the management flow).

### Declined payments

`gms billing payment TOKEN grace|hold|ok` on a paid subscription ([Subscriptions over time](#subscriptions-over-time)).
`showInAppMessages` with the `TRANSACTIONAL` category then gets a `KEY_LAUNCH_INTENT` (also for a price increase or
step up waiting for consent, whose button is "Accept new price"), which `ProxyBillingActivity`
starts: "Update payment method" settles the payment and answers `IN_APP_MESSAGE_RESPONSE_CODE` 1 with
`IN_APP_MESSAGE_PURCHASE_TOKEN`, "Not now" answers 0. Shown at every call, for the first declined subscription; the Play
Store limits how often it shows one.

### Billing config

`gms billing country CC` (kept in `billing.json`; `default` drops it), else `--billing`'s `country`, else the device
locale's (`Resources.getSystem()`: what `--locale` and the `locale` command set, which an app's own `Locale.setDefault`
does not change), else the default `Locale`'s, else `US`; a three-digit region (`es-419`) counts as none. On a device it
is the Play account's country.

### Purchase flow

`launchBillingFlow` starts the library's `ProxyBillingActivity`, which starts `BUY_INTENT` for a result
(`startIntentSenderForResult`); `BuyActivity` answers it without showing anything, but for the two cases below. The
outcome is `gms billing next`'s, for one purchase, then `ok` again:

| `gms billing next` | Result | The purchases listener gets |
|---|---|---|
| `ok` (default) | `RESULT_OK`, `INAPP_PURCHASE_DATA`, `INAPP_DATA_SIGNATURE` | OK, a PURCHASED purchase |
| `pending` | the same, `purchaseState` 4, no `orderId` | OK, a PENDING purchase; `gms billing complete TOKEN` pays it and sends `com.android.vending.billing.PURCHASES_UPDATED` |
| `cancel` | `RESULT_CANCELED`, `RESPONSE_CODE` 1 | USER_CANCELED, null purchases |
| `error CODE` | `RESULT_CANCELED`, `RESPONSE_CODE` CODE | that code, null purchases |

A product the store does not sell gets a `BUY_INTENT` too, and its screen is the store's error dialog: closed, the
listener gets ERROR (6), as on a device (`next` is kept). The other dialog is user choice billing's (above). Before the
screen, code 8 answers an owned product 7 (ITEM_ALREADY_OWNED; the `next` outcome is kept), a subscription on account
hold aside. Several products in one flow
(one-time products, or a subscription with add-ons) make one purchase whose JSON has `productId` (the first) and
`productIds`; one-time products mixed with subscriptions answer 5. A product of the purchase being replaced may be bought
again (a kept add-on). A subscription change (`oldSkuPurchaseToken`) that is paid at once replaces the old purchase. Its replacement mode is
not read: every change applies at once and starts its period then (not simulated: keeping the renewal date, proration,
`DEFERRED`). A pending one
leaves it owned, with a `pendingPurchaseUpdate` naming the new product and token (`Purchase.getPendingPurchaseUpdate()`);
the new purchase is listed as PENDING beside it, and `gms billing complete` pays it and removes the old one. Acknowledge
and consume of an unknown token answer 5 (DEVELOPER_ERROR), as measured on devices
([Compared with devices](#compared-with-devices)); of a pending purchase, or consume of a subscription, 5 too. The codes
for those last two, ITEM_ALREADY_OWNED and what a pending change lists have not been compared with a device.

### Catalog and purchases

The products are those of `--billing FILE|JSON` (repeatable) and `gms billing product add`; a later entry with the
same ID replaces the earlier. An empty catalog answers every query with "not found" (UnfetchedProduct status 3), and
`launchBillingFlow` needs a queried product.

The added products (not `--billing`'s) are saved in `<slot>.device/gms/billing-products.json`, in `--billing`'s format,
the way purchases are: renamed into place, gone with `--fresh`, in memory only in a test run, and a file that does not
read gives none and is kept as `billing-products.json.bad-TIME` by the next change. **At launch `--billing` wins** over a
saved product with its ID: the option is what this launch asks for, and a product added long ago would otherwise shadow
an edited catalog file. While the app runs the last `add` wins. `product remove` and `product clear` drop both kinds and
save; `--billing`'s are back at the next launch. `gms billing clear` is about purchases only.

The history (`getPurchaseHistory`) keeps the last paid purchase of each product through consume and refund; a pending
one joins it when paid.

```json
{"products": [
  {"id": "coins", "type": "inapp", "price": "0.99", "currency": "USD", "title": "Coins", "description": ""},
  {"id": "pro", "type": "subs", "price": "4.50", "currency": "EUR", "period": "P1M"}
]}
```

A plain array of the products works too. `type` defaults to `inapp`, `title` to the ID, `period` to `P1M`; a
subscription may name `basePlans` instead ([Offers](#offers), and the user documentation for the fields). Prices are
formatted for the device's locale. An ID is letters, digits, `_` and `.` (150 at most), a price a number with up to six
decimals, a period ISO 8601 (`P1M`, `P1Y`), not zero. A `--billing` that does not load ends the launch with exit 2, as a bad `--health` does (in a test run each
test's setup fails).

Purchases, their history, the enrolled programs, the token count, `gms billing country`'s and `gms billing price`'s are
saved in
`<slot>.device/gms/billing.json` (a test run keeps them in memory, empty at each test), so a later launch restores them and `--fresh` has none. The same purchases in the same order have the same order IDs
(`GPA.3300-0000-0000-00001`) and tokens (`apksim.1.…`); `purchaseTime` is the app's clock. A `billing.json` that does
not read gives no purchases, and the next change keeps it as `billing.json.bad-TIME` instead of writing over it.

| Command | Does |
|---|---|
| `gms billing` | products, country, enrolled programs, the next outcome, how many are owned |
| `gms billing product add ID inapp\|subs PRICE CURRENCY [TITLE]` / `product remove ID` / `product clear` | edits the catalog |
| `gms billing next ok\|cancel\|pending\|error CODE` | the next purchase's outcome |
| `gms billing purchases` | token, product, type and state of each, with a subscription's period end or resume time |
| `gms billing complete TOKEN` | a pending purchase is paid |
| `gms billing refund TOKEN` | removes a purchase (the app is not told, as on a device; it sees it at its next query) |
| `gms billing clear` | removes all purchases and their history, resets `next` and the accepted dialog |
| `gms billing payment TOKEN ok\|grace\|hold` | a subscription's payment problem |
| `gms billing pause TOKEN P1W..P4W\|P1M..P3M` / `resume TOKEN` | a pause from the period's end; resumed or unscheduled |
| `gms billing country CC\|default` | the billing country |
| `gms billing price ID[/PLAN] PRICE [opt-in\|opt-out]` | a new price; with a mode, subscribers move to it |
| `gms billing enroll PROGRAM on\|off` | alternative billing and offer programs |

In a test run the purchases listener is told once the test lets the main thread run ("Where it hooks").

### Signatures

`--billing-key FILE` is an unencrypted RSA private key, PEM (PKCS#8, or the PKCS#1 `RSA PRIVATE KEY` that LibreSSL's
`genrsa` writes) or PKCS#8 DER. With it `INAPP_DATA_SIGNATURE` (the purchase screen, `queryPurchasesAsync`, the
`PURCHASES_UPDATED` broadcast) is base64 of SHA1withRSA over the UTF-8 bytes of the purchase's JSON, which is Play's
scheme, so an app built with the key's public half runs its real `verifyPurchase`. Signatures are made at each answer
and not saved (RSA's are deterministic). Without it they are empty, as before.

`PurchaseKey` reads the file at launch; one that does not read or parse ends it with exit 2, like `--billing`.

**The sandbox.** A Mac instance may not read a home's private folders (`PRIVATE_DIRS` in the launcher), so the launcher
refuses a key there and says to move it, matching as the profile does. The profile is not opened for the file: a
standby's profile is fixed when it boots.

**What holds the key or its path.** apksim writes the key nowhere. Recordings and their replays carry neither (give the
option to `replay` again), and the launcher leaves it out of the arguments a test bundle's `repro.sh` repeats, which says
so in a comment. **The path can still be written**: a test run's `failure.txt` when the key does not load (the
exception's message), a native crash report of a cold launch (the JVM's command line), `scripts/pr-evidence.py`'s log and
JSON (the options it passed on), and `ps`. The app runs in the same process: it can read the property and the file, so
the key is one for testing.

## Play Integrity

`dev.apksim.gms.integrity`. The library (integrity 1.7.0) binds two services of the Play Store by action, one per API,
so they are two rows of `GmsTable`; `IntegrityService$Standard` is a class of its own because a row's class is all that
tells `connect` which it serves. The wire format was read from 1.7.0 with `javap`. Its own checks of the Play Store pass
with `GmsPackages` as it is: the certificate's SHA-256, and a version of 82380000 or more (83420000 standard, 83830000
with a WebView request mode). The package was already there for Billing: the two services are all this adds to it.

Every call is one-way, `writeInt(1)`, a Bundle and a callback binder; every callback is one-way with a Bundle.

| descriptor (`com.google.android.play.core.integrity.protocol.`) | code | call | callback (descriptor, code) |
|---|---|---|---|
| `IIntegrityService` | 2 | classic token: `package.name`, `nonce` (the decoded bytes), `cloud.prj` (optional) | `IIntegrityServiceCallback` 2: `token`, `request.token.sid` |
| `IIntegrityService` | 3 | remediation dialog: `dialog.intent.type` | `IRequestDialogCallback` 2 |
| `IExpressIntegrityService` | 2 | prepare: `package.name`, `cloud.prj` | `IExpressIntegrityServiceCallback` 2: `warm.up.sid` |
| `IExpressIntegrityService` | 3 | standard token: `nonce` (the request hash, a String, or null), `warm.up.sid` | `IExpressIntegrityServiceCallback` 3: `token`, `request.token.sid` |
| `IExpressIntegrityService` | 6 | remediation dialog | `IRequestDialogCallback` 2 |

A failure is the same callback with `error` (an `IntegrityErrorCode` or `StandardIntegrityErrorCode`) and
`is.error.remediable`. A standard token request also carries `request.verdict.opt.out` (a list of
`StandardIntegrityVerdictOptOut`, `APP_ACCESS_RISK` = 1), and a dialog request `dialog.intent.type`, the response's
`request.token.sid` and, for an exception, `error.to.remediate`.

`is.error.remediable` is true for -3, -6 and -15: the error-codes page offers the `GET_INTEGRITY` dialogs for those
three, and the library's own messages say so. Which codes the Play Store marks has not been compared with a device.

### Remediation dialogs (`DialogActivity`)

The flow was read from integrity 1.7.0 and core-common 2.0.4 with `javap`. `onRequestDialog` gets a Bundle; with
`error` the app's Task fails, without `dialog.intent` it succeeds with 0 (`DIALOG_UNAVAILABLE`). Else the library starts
`PlayCoreDialogWrapperActivity` (in the app's manifest, from core-common) for a result on the app's Activity, with the
PendingIntent (`confirmation_intent`) and a ResultReceiver (`result_receiver`). The wrapper starts the PendingIntent for
a result and sends the receiver 1 for `RESULT_OK` and 2 for `RESULT_CANCELED`, and 3 itself when the PendingIntent cannot
be sent; the library maps them to `DIALOG_SUCCESSFUL` (3), `DIALOG_CANCELLED` (2) and `DIALOG_FAILED` (1).

Our `dialog.intent` is a PendingIntent of a `GmsTable` screen. `DialogActivity` shows an AlertDialog on the wrapper
(`GmsActivityRequest.requester()`), or none when `next dialog` chose the result, sends the code to `result_receiver`
itself (the only way to get a 3 out of a wrapper that has started its PendingIntent) and finishes the wrapper. A
rotation recreates the wrapper, which then waits for a result it will not get: the dialog is shown again on the new
instance, posted, since a window added during the resume sits under the activity's own. A wrapper destroyed with no
successor in the same main-thread step (`restart`, a test's end) takes the dialog and its lifecycle callbacks with it;
the app's Task then never ends. A test run starts the wrapper too (`GmsActivities.libraryActivity`).

Before sending a success, `Verdict.remediate` changes the verdicts as the
[remediation guide](https://developer.android.com/google/play/integrity/remediation) describes each type. `GET_INTEGRITY`
adds `DEVICE` and `GET_STRONG_INTEGRITY` `DEVICE` and `STRONG`; the guide names no `BASIC`, so none is added. Closing
access risk removes the source's `CAPTURING` and `CONTROLLING`, leaving its `INSTALLED` (closing is not uninstalling,
and an app that ran is installed by the values' definitions), so that the list does not become `{}`, which means not
evaluated. The library itself shows one dialog per token or exception (a second call answers 0 without asking), and asks
about an exception only for types 4 and 5 and a remediable one.

A successful dialog leaves standard providers prepared before it with the earlier verdicts
(`State.dialogClosed` keeps a snapshot per provider); classic requests and new providers have the new ones. The
[remediation guide](https://developer.android.com/google/play/integrity/remediation): "If you make standard requests, you
need to warm up the token provider again to obtain a fresh verdict", and the
[standard request guide](https://developer.android.com/google/play/integrity/standard) says the prepare lets Play cache
attestation information. `gms integrity verdict` drops the snapshots: the command's verdicts are what the next token has.
Not compared with a device, including whether every verdict or only some are cached.

The stand-in dialog has not been compared with a device: which types the Play Store answers `DIALOG_UNAVAILABLE` or
`DIALOG_FAILED` for, and what each leaves in the next verdict, come from the guide alone.

### Verdicts (`Verdict`)

The payload's fields and values are those of the `TokenPayloadExternal` schema in
[the API's discovery document](https://playintegrity.googleapis.com/$discovery/rest?version=v1) and the
[verdicts guide](https://developer.android.com/google/play/integrity/verdicts). `appIntegrity` has `packageName`,
`versionCode` (a string) and `certificateSha256Digest` unless `UNEVALUATED` (also with `UNRECOGNIZED_VERSION`: the schema
says "Set iff app_recognition_verdict != UNEVALUATED"), from the running APK's `PackageInfo` (`getApkContentsSigners`, as
`ShadowSimPackageManager` reads them). The digest's padding (none, here) has not been compared with a real payload.

Optional verdicts are opted in by `gms integrity optin`, all off at first, as Play Console's "Change responses"
([setup](https://developer.android.com/google/play/integrity/setup)). `MEETS_VIRTUAL_INTEGRITY` is not optional: Play
Games for PC apps get it without opting in. Three fields are in the schema but not in the verdicts or setup guides, and
are opted in the same way: `environmentDetails.locationSpoofingRiskVerdict`, `accountDetails.accountActivity` (the
schema: "Restricted Access") and `testingDetails`
([test responses](https://developer.android.com/google/play/integrity/additional-tools)). The schema gives their names
and values only: their defaults, and leaving an empty spoofing list out, are ours.

The rules between verdicts that `Verdict.payload` applies, and where Google states each:

| Rule | Source |
|---|---|
| Android 13+: `MEETS_STRONG_INTEGRITY` requires `MEETS_DEVICE_INTEGRITY` (we add `DEVICE`) | [verdicts, optional labels](https://developer.android.com/google/play/integrity/verdicts) |
| Android 13+: `BASIC` and `STRONG` only for a licensed app; other labels stay; no label, no field | [verdicts, note under the labels](https://developer.android.com/google/play/integrity/verdicts) |
| App access risk requires Android 6 | [verdicts, app access risk](https://developer.android.com/google/play/integrity/verdicts) |
| `packageName`, `versionCode`, the digest only unless `UNEVALUATED` | [verdicts, application integrity](https://developer.android.com/google/play/integrity/verdicts) |
| A verdict opt-out leaves app access risk unevaluated | [verdicts, app access risk](https://developer.android.com/google/play/integrity/verdicts) |

Not applied, because Google states no condition under which it must happen: `DEVICE` or `STRONG` bringing `BASIC` (the
guides say a device has every label whose criteria it meets, not that one label's criteria include another's); the
"could happen" reasons for `UNEVALUATED` or empty values (an untrusted device, an unknown version, no license for recent
activity, app access risk and Play Protect; the setup guide limits the license one for app access risk to games); and
`recentDeviceActivity` following the number of requests, which `recent` sets.

### Standard providers

`warm.up.sid` numbers a provider; its prepare time is kept on the app's clock (`SimClock`). A request with one prepared
24 hours or more ago, or before the last `expire`, fails with -19. Google documents no lifetime ("too long"), so the 24
hours are ours. A sid this Application did not prepare (an earlier test's: the app's provider outlives a test's
Application, as its process does on a device) has no time, and only `expire` ends it. So the numbers come from one counter
of the process (`State.SESSIONS`), the module's one static that changes: counted per Application, an earlier test's
provider would share a number with a new one, or pass an `expire` of a State that had handed out none. The library prints
the number in its logcat lines; a process that sends the same requests gets the same numbers.

The nonce's and request hash's lengths are checked here (16 to 500 bytes decoded, -10 and -11; at most 500 bytes, -17),
as the library leaves them to the Play Store. Two Android 16 phones (Galaxy A24 and A25, a made-up cloud project number,
2026-12-24) answered -10 below 16 bytes, -11 from 501, and -17 from 501 of request hash; up to those limits they got as
far as the project check (-16), or, for the request hash, sent with a made-up provider number, -19. The library's error
messages say "less than 500 bytes" for both, one short.

The token is `apksim-test.` and base64url JSON, unsigned, in the shape of `decodeIntegrityToken`'s payload so that a
test server can read it. It deliberately does not imitate a Google token: a server can only take it as a verdict if it
was written to read it.

**State** (`IntegrityService.State`): the verdicts and opt-ins, `next`, the providers and the last request, in memory,
gone with the Application. `restart` keeps the Application, so it is how a request made at an activity's start gets a
verdict other than the default: there is no launch option for one.

`next error` takes the codes of both `IntegrityErrorCode` and `StandardIntegrityErrorCode` and hands the number to
whichever request is next, without checking that its API defines it (`-17` means something else in each).

The token's `nonce` is base64url with padding, as `Base64.URL_SAFE | NO_WRAP` encodes the bytes; whether Google's payload
pads it has not been compared, so a server under test should compare decoded bytes.

**Not done:** `-5` (app not installed) and the other environment errors on their own (only by `next error`).

**Checked** by `scripts/gms_checks/integrity.py`.

## Wearable Data Layer

`wear.WearableService` is `IWearableService` for play-services-wearable's `DataClient`, `MessageClient`, `NodeClient`,
`CapabilityClient` and `ChannelClient` (and the old `DataApi` family, which calls the same transactions; not checked). A
broker service, serviceId 14, action `com.google.android.gms.wearable.BIND`. Everything was read from 20.0.1's bytecode
(`javap`): the transaction codes of the proxy, `IWearableCallbacks`' and `IWearableListener`'s codes, the field numbers
of each SafeParcelable's `writeToParcel`, the `DataHolder` columns (`path`, `data`, `asset_key`, `asset_id`,
`event_type`; one row per asset, grouped by path) and `DataMap`'s protobuf (`DataMaps`). Behaviour follows the library
and Google's Wear documentation (100 KB per item, `getCapability` leaving out the local node, unchanged puts telling
nobody). **None of it was compared with a device: there was no watch.** A phone without one was not compared either; it
is what the client library gives when the service answers with no nodes.

- **State** (`WearState`): the nodes' ids, data items, assets and the app's added capabilities in `gms/wear.json` and
  `gms/wear-assets` (an asset goes with the last item that names it); the watch's connection and inbox in memory, in
  `RestartState`; listeners and channels end with the process. A checkpoint also keeps the number of the last channel, so
  that a replay's next one has the id the recorded `gms wear channel` commands name, and a recording keeps the bytes of a
  put's `$assetFile`, not its path (`WearCommand.recorded`). Test runs keep everything in memory.
- **Delivery** (`Delivery`): added listeners by their `IntentFilter`s on the `apksim-gms-binder` thread, and manifest
  services bound with the event's action and `wear://node/path` (kept bound 10 s past the last event). Events carry Play
  services' uid (`WearableListenerService` refuses others). Node events (`onPeerConnected`, `onConnectedNodes`) go to
  `BIND_LISTENER` services only, which also get every other event.
- **A client crossing a Parcel.** A `DataHolder`'s rows go on into another window when one is full (an item's bytes in
  its first row only). `DataHolder` carries a `CursorWindow`, which the framework's native code cannot write
  to Robolectric's Parcel: `wear.ShadowSimCursorWindow` (sim only) writes the rows out and reads them into a new window.
  `DataItemAssetParcelable` is the one client class made by name: the library reads it out of a Bundle and keeps it from
  R8 (`@KeepName`). The app's `Asset` is read through its own `writeToParcel`.
- **Descriptors** (`Pipes`). Channel streams are pipe(2) pipes put into a `ParcelFileDescriptor` with dup2, so that a
  read waits for the watch. An asset made from bytes comes as the read end of the client's `createPipe`, which in
  Robolectric is one file opened twice that the client fills on another thread: with the switch on, `createPipe` keeps
  the write end by the read end, and the simulation reads once the client closed it. A descriptor passed with a call
  (`sendFile`, `receiveFile`) is usable once the client closed its own; asking earlier loses it (`Pipes.passed`).
- **Channel ends** (`Channel`). The app takes the input once and the output once (stream or file). `onInputClosed`
  comes after the last byte went into the app's pipe or file and the watch ended (so a `receiveFile` after `end` still
  hears it), `onOutputClosed` after the app's last byte was read; a side not over when the channel closes says the close
  reason instead. A stream that the close cuts short, also the app's own close, gets
  `IChannelStreamCallbacks.onChannelClosed` before the pipe ends, on which the client throws `ChannelIOException`. The
  order of these events against `onChannelClosed` follows the reference's descriptions, not a device.
- **A translator fix it needed**: `zzec` (a DataItem row) calls `DataBufferRef.getString`, protected, on a `zzdy` (an
  asset row), which ART allows and HotSpot does not (translator-and-caches.md "Protected methods of a sibling").

**Checks.** `gms-check.py`'s `wear` module drives the fixture's wear screen (with the switch off too), its `replay`
module carries the watch through a checkpoint, and `WearTest` runs under `instrument`. The module passed on the R8
release fixture too (2026-12-25: `--only wear --apk …-release.apk`).

**Not done.** `sendRequest` to the watch (it answers none), `getCompanionPackageForNode` and `getNodeId` (no answer), the
`TermsApi`/consent and other first-party calls, capability changes on a node becoming nearby and `setUrgent` (nothing
is delayed).

**Two instances on one Mac** (a phone app and its Wear OS app) are not connected. A `--device watch` instance does get the
same simulation, where the virtual node plays the phone (checked with the fixture on `--device watch`; no Wear OS app was
tried, and apksim draws no tiles or complications). Connecting them means a link between the two runtimes, a task of its
own: a loopback channel and its option (`launch-options.tsv`, who may connect to it), node and capability exchange, data
items with assets and deletions synchronised both ways with the reconnect case, requests whose answers come back
asynchronously, channel streams in both directions with their close events, and what a recording and serve do with it.
Relaying through `gms wear messages` and `gms wear message` (a scene can) covers messages only.

## Advertising ID

`adid.AdIdService` answers `play-services-ads-identifier` 18.3.0 (read with `javap`). The client checks that
`com.android.vending` is installed and Play services is at least 12451000, binds
`com.google.android.gms.ads.identifier.service.START` itself (no broker) and calls
`com.google.android.gms.ads.identifier.internal.IAdvertisingIdService` two-way: 1 `getId` (a String), 2
`isLimitAdTrackingEnabled` (an int argument, answered with a boolean), 6 the flag behind
`getIsAdIdFakeForDebugLogging` (false). Its telemetry binds a Play services module that is not served; the refusal only
reaches its failure listener.

| What | Value | Source |
|---|---|---|
| The ID | a version 4 UUID from SHA-256(seed, resets); the seed is random, made at the slot's first launch with the simulation | `adsid.properties` in `<slot>.device/gms`; a test run: a fixed seed, in memory |
| Limit ad tracking on | zeros, `isLimitAdTrackingEnabled` true | Android 12: an ad ID the user turned off reads as zeros ([Play Console help](https://support.google.com/googleplay/android-developer/answer/6048248), checked 2026-12-24) |
| Target SDK 33+ without `com.google.android.gms.permission.AD_ID` | zeros, the limit as set | the same page and [`AdvertisingIdClient.Info.getId`](https://developers.google.com/android/reference/com/google/android/gms/ads/identifier/AdvertisingIdClient.Info) (checked 2026-12-24); not compared with a device |

The ID is per data slot, so two apps see different IDs where a device gives every app the same one. A recording carries
`adsid.properties`, and `Gms.install` writes the seed at launch (`AdvertisingId.keepSeed`), before any checkpoint, so a
replay gives the recorded ID even to an app that first asked after it. A damaged file is replaced by a new seed. The
binder answers across tests ("Between tests").

**androidx.ads.identifier is served only on request.** `ads-identifier` 1.0.0-alpha05 does not use Play services'
action: it looks for a service answering `androidx.ads.identifier.provider.GET_AD_ID`, binds it and calls
`androidx.ads.identifier.provider.IAdvertisingIdService` (1 `getId`, 2 `isLimitAdTrackingEnabled`). Neither of two
phones offers one (`cmd package query-services --brief -a androidx.ads.identifier.provider.GET_AD_ID`: "No services
found"; Android 16, Play services 26.45.31 and 26.48.32, 2026-12-24; both list
`com.google.android.gms/.ads.identifier.service.AdvertisingIdService` for the Play services action), so by default none
is listed or bindable, and `getAdvertisingIdInfo` fails with `AdvertisingIdNotAvailableException`, as there.
`gms adsid provider on` (`provider` in `adsid.properties`) lists and serves one in Play services' package
(`AndroidXAdIdService`, the same ID and limit; `Gms.listServices`). The component name is made up: no device with a
provider was looked at. The library is deprecated.

## Analytics

`analytics.MeasurementService` is `com.google.android.gms.measurement.internal.IMeasurementService`, a broker service
(serviceId 93, `com.google.android.gms.measurement.START`, read with `javap` from play-services-measurement-impl
23.0.0). Without it the library drops everything ("Discarding data. Failed to send event to service"); with it the app's
own measurement code hands each event and property over, every call two-way.

| Code | Call: arguments | Kept |
|---|---|---|
| 1 | logEvent: `EventParcel` (2 name, 3 params: an object whose 2 is the Bundle, 4 origin, 5 time), `AppMetadata` | the event, with the default parameters |
| 2 | setUserProperty: `UserAttributeParcel` (2 name, 4 long, 6 string, 7 origin, 8 double; no value removes), `AppMetadata` | the property |
| 4, 6, 20, 25, 26, 27 | app launched, measurement enabled, consent and background: `AppMetadata` | its consent and enabled flag |
| 5, 9 | logEventAndBundle: `EventParcel`, strings | the event (9 answers no bundle) |
| 7, 14 | getAllUserProperties, getUserProperties (…, int includeInternal, …) | answered with what is kept, without the `_` names unless asked for |
| 11 | getAppInstanceId | a random ID, 32 hex digits |
| 18, 19 | resetAnalyticsData; setDefaultEventParameters: Bundle, `AppMetadata` | reset, the default parameters too; the Bundle is the whole set (the library merges and removes keys itself) |
| 10, 12, 13, 15–17, 21, 24, 29–31 | current screen, conditional properties, another app's properties, consent, trigger URIs, server-side tagging | nothing, or an empty answer |

`AppMetadata` (`zzr`): 9 measurement enabled, 25 the storage consent string (`G1` then `ad_storage` and
`analytics_storage`, `0` denied, `1` granted, `+` unset), 31 the DMA one (`SOURCE:` then `ad_user_data`);
`ad_personalization` is the `_npa` user property. Reserved names are shown as DebugView names them (`Analytics`' tables;
`_err` and `_ev` are the library's note that it dropped a parameter). State is `<slot>.device/gms/analytics.json` (the
newest 1,000 events); `FlightRecorder` takes the events and every user property but `_npa` out of its copy
(`Analytics.forRecording`). Below `FirebaseAnalytics`' own API nothing is simulated: no upload, sampling, server
configuration, DebugView, conditional properties or key events. **Not compared with a device**, any of it.

Checks: `scripts/gms_checks/analytics.py` on the fixture's `analytics` module (its own APK: the library reads the
project from string resources, which would also initialize the main fixture's FirebaseApp).

## SafetyNet

`safetynet.SafetyNetService` is a broker service (serviceId 45,
`com.google.android.gms.safetynet.service.START`, `com.google.android.gms.safetynet.internal.ISafetyNetService`; read
from `play-services-safetynet` 18.1.0 with `javap`). Each call passes an `ISafetyNetCallbacks` binder first; the answer
is one-way, a `Status` then the result (nullable).

| Code | Call | Answer (callback code) |
|---|---|---|
| 3 | `lookupUri`: API key (the call's, else the manifest's `com.google.android.safetynet.API_KEY`, else empty), threat types, protocol, URI | status 12001, 12009 or 12002, no data (3) |
| 4 | `enableVerifyApps` | a boolean (4) |
| 5 | `listHarmfulApps` | `HarmfulAppsData` list (8): 2 last scan (long ms), 3 apps (2 package, 3 SHA-256, 4 category), 4 hours since a scan found one, 5 whether 4 says so |
| 6 | `verifyWithRecaptcha` | status 7, no token (6) |
| 7 | `attest` | status 7, no result (1) |
| 12 | `initSafeBrowsing` | success (11); opens the session `lookupUri` asks for |
| 13 | `shutdownSafeBrowsing` | no callback: 18.1.0's `RemoteCall` sets no result, so the app's `Task` never completes |
| 14 | `isVerifyAppsEnabled` | a boolean (4) |

Why these answers (all sources checked 2026-12-24; none compared with a device):

- **attest: 7.** Google's turndown notice: from 2025-01-31 the task always fails with an `ApiException` of status code 7,
  `NETWORK_ERROR` (<https://groups.google.com/g/safetynet-api-clients/c/qcMXTCpHReg>).
- **reCAPTCHA: 7.** SafetyNet reCAPTCHA is listed as shut down in Q3 2025
  (<https://docs.cloud.google.com/recaptcha/docs/deprecation-policy-mobile>,
  <https://developer.android.com/privacy-and-security/safetynet/recaptcha>); the notices name no client status code, so
  attest's was taken. A device may give another, or a token the server then rejects.
- **Verify Apps: works.** No turndown is announced and the guide presents it as current
  (<https://developer.android.com/privacy-and-security/safetynet/verify-apps>). The default is a usual phone: enabled, no
  harmful apps. `enableVerifyApps` has no consent dialog to show, so with it off it answers as if declined. With it off
  `listHarmfulApps` fails with 12005 `VERIFY_APPS_NOT_ENABLED`
  (<https://developers.google.com/android/reference/com/google/android/gms/safetynet/SafetyNetStatusCodes>). The
  SHA-256 of an added app is of its package name: there is no APK.
- **Safe Browsing** (codes and their meanings:
  <https://developers.google.com/android/reference/com/google/android/gms/safetynet/SafetyNetStatusCodes>):
  - 12001 `SAFE_BROWSING_MISSING_API_KEY` when the key sent is empty. The library (`zzaf`) puts the manifest's meta-data
    in when the call names none, so empty means neither has one.
  - 12009 `SAFE_BROWSING_API_NOT_INITIALIZED` without `initSafeBrowsing`, or after `shutdownSafeBrowsing`. The library
    sends the lookup either way; the check is Play services'. With neither a key nor a session the key is reported:
    which a device reports first is not known.
  - 12002 `SAFE_BROWSING_API_NOT_AVAILABLE` for a lookup that lacks nothing, "an internal error occurred causing the call
    to be unavailable". No turndown notice for Safe Browsing was found
    (<https://developer.android.com/privacy-and-security/safetynet/safebrowsing> still documents it), but a lookup needs
    Google's threat lists and nothing reaches Google.

**State** (`SafetyNetState`): Verify Apps, the Safe Browsing session and the last call, in memory, gone with the
Application.
