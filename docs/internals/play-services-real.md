# `--play-services real`: Google's own Play services (in progress)

Google's APKs run as apps in apksim; `dev.apksim.gms` (the simulation) stays unloaded. `GmsGate.real()` is the switch,
and everything below is behind it unless it is listed as a general fix (one every app gets).


## How far it gets (2026-12-24, Play services 26.45, GSF 16)

Play services starts with the Services Framework as its `--peer`, loads its Chimera modules (dynamite modules from its
splits), checks in with `android.googleapis.com/checkin` (GSF ID in shared preferences `Checkin`, key `android_id`)
and opens MinuteMaid's sign-in WebView (`gms signin`), which stays up. A real account's address and password, typed by
hand in the window, pass (a made-up address typed by `type` was once answered "This browser or app may not be secure").
"I agree" then hung: the page ends by moving to a `#close` fragment, and the token cookie is read in `onPageFinished`,
which apksim did not call for a fragment (webview.md). Fixed; the token exchange then failed on Cronet's certificate
check (table below), also fixed. **A sign-in then completed**: the account is in `real-accounts.json` and is there after
a restart (no password stored by AccountManager; where Play services keeps its token was not looked at). Token requests
for scopes were then refused (`UNREGISTERED_ON_API_CONSOLE`) because the legacy signature was the rotated key, also
fixed. 
**The Play Store answers billing** (2026-12-24, `scripts/gms-real-run.py`, the test app `testapks/gms-fixture`):
`billing.connect code=0`, `queryPurchases` returns an empty list and `queryProductDetails` returns Google's answer for a
package with no products (`unfetched=…:3`, product not found). PendingIntents cross apps now (docs/multi-app.md), but
**Google's buy sheet has not been tried**: it needs an app with a product in a Play Console and a license tester, and a
developer account can make a product only with a Payments merchant account. An app may also refuse apksim by an
integrity check of its own ("Open" below).

## What it took

General fixes:

| What broke | Fix |
|---|---|
| Play services' manifest is 1.2 MB | `Splits` allows 4 MB |
| `android:isolatedSplits` crashed LoadedApk | `ShadowSimPackageParser` clears the flag: all splits are in one loader |
| A `getPackageInfo` from the attach of Robolectric's temporary Application (a `--peer` installed there) built the Application inside itself until the stack overflowed | `ShadowSimPackageManager.app()` never builds one; peers wait for the app's own attach (`AppCallbacks`) |
| Enum values in annotations of an R8 app name fields, not constants | `dex.EnumNames` |
| `AssetManager.list` listed a file in two splits twice | apksim's `CppAssetManager2.OpenDir` |
| android-all's `org.brotli` shadowed an app's own | `FrameworkFlattener` leaves it out |
| A library's `JNI_OnLoad` looked up `FileDescriptor.descriptor` | `jnibridge.c` maps it to `fd` |
| A bind while its service was being destroyed got the old, closed binder ("IBinder used after unbindService" ended Play services about a minute into sign-in) | `BoundServices.settle` drops the record before `onDestroy` |
| A straight run of 35,000 code units did not fit a JVM method even split (`NoClassDefFoundError`) | `MethodTranslator.buildBlocks` cuts long blocks |

Real mode only:

| What Google's code needs | Where |
|---|---|
| Peers in the PackageManager before `attachBaseContext` (general, `--peer`), with a data folder | `InstallState.installPeerPackages`, `SystemLink.installPackage` |
| A clock that ticks for a main thread spinning on `uptimeMillis` | `ShadowGmsClock` |
| Mainline service managers, `statsmanager`, the `android` package | `RealGms` |
| Slice grants to absent packages, `ParcelFileDescriptor.detachFd`, a PendingIntent's creator uid | `ShadowRealGms*` |
| Its Conscrypt: `Socket.impl.fd` (NIO sockets, no SOCKS) and authType `GENERIC` | `RealGms.plainSockets`, `RealGmsTrust` |
| Cronet asks about an ECDSA server with authType `RSA` (the sign-in's token exchange failed, `net_error -202`; `X509Util`'s log line says why) | `RealGmsTrust` reads no authType for a server, as Android. It is an `X509ExtendedTrustManager`, or Conscrypt checks no host name (`scripts/check-real-trust.sh`) |
| `isTetheringSupported` on the main thread waited for good on Robolectric's silent `tethering` | `RealGms.tethering` answers unsupported |
| Every permission it requests, and `ACCOUNT_MANAGER` | `RealGms.grantPrivileged` |
| Its `client_sig` is the first certificate of its rotated key (general) | `ApkSigners.certificatesOf`, `ShadowSimPackageManager` |
| `org.apache.http.legacy` | `scripts/gms-real-setup.py`, added by the launcher |
| Its gservices provider names `exported` and its authority by resources (general) | `SystemLink.resolveReferences`, `Arsc` |
| The Play Store's old `org.apache.http` path goes through `SSLCertificateSocketFactory` (general: network.md "Android's TLS names") | `AndroidOpenSsl`, `ShadowSimSSLCertificateSocketFactory` |
| Those classes call Android-only forms of `System.arraycopy` and `ConnectException`: every request of that path failed with `NoSuchMethodError` | `scripts/GmsRealLegacy.java`, run by `gms-real-setup.py` |
| Google's apps are force-queryable system apps on a device; an app that names no `<queries>` for Play services saw none (`SERVICE_MISSING`) | `SystemLink.visible` |
| The client libraries load Play services' modules as from a system app, from its base APK and splits | `RealGms.systemApp` |
| Another installed app's APK is read-only to an app: loading Play services' split threw "Writable dex file" (general, any `--peer`) | `DexLoading.installedApk` |
| A WebView opened again (the add-account screen after a cancel) stayed blank (general: webview.md "The store's keeper view") | `keepStoreAnswering` in `webview.m` |
| Activity recognition refused Play services' own modules: its server reads `android.permission.ACTIVITY_RECOGNITION`'s protection level and refuses when the PackageManager knows none (general: the framework's permissions answer `getPermissionInfo`) | `health/ShadowSimPackageManager`, `InstallState.frameworkPermission` |
| The Play Store reads the GSF ID from gservices once, at start | `gms-real-run.py` starts it after Play services filled gservices |
| Another app binds the non-exported account authenticator, as AccountManagerService does | `RealGms.systemService` |
| The authenticator asks its caller for `ACCOUNT_MANAGER`; a refused oneway call is silent | `RealGms.forAccountManager` |
| The authenticator's response is called from another app: it has to be a Binder | `RealGmsAccounts.response` |
| Play services ends its own process when it takes on a new module (the Play Games one, asked for by a game); a bind sent to an app not yet listening was lost | `gms-real-run.py` starts an ended instance again and holds commands until it answers |
| A Play Store `:background` service cast the main process's objects and ended the instance | `BoundServices.settle` logs and drops it |

serve, beam and mcp refuse `real` (it signs in to Google on the host), and so does `--instrument`.

## Checks

None in CI: the APKs are Google's and the user's. By hand: the launch in `docs/play-services.md`, `logcat on`, and
`Checkin Succeeded` in the log; `gms id`; `gms signin` and `shot` show the sign-in page. The test app
(`testapks/gms-fixture`) takes what real Google needs from the link and prints no token: `?project=NUMBER`
(`gmsfixture://integrity`), `?serverClientId=ID` (`signin`, `signin/auth`), `?secrets=file` (tokens and the account's
name go to the app's `files/secrets/`), and `gmsfixture://maps` with a key built in by `-PmapsApiKey=KEY` or
`ORG_GRADLE_PROJECT_mapsApiKey`. No key, ID or project number is committed. Run with a data slot you keep
(`--fresh` registers a new device with Google at its check-in).

## Data and accounts

- From a checkout, real mode keeps its slots outside `work/`, where an installed release keeps data
  (`apksim.dataRoot`: `~/Library/Application Support/apksim/cache`, on Linux `$XDG_STATE_HOME/apksim/cache`); with
  `APKSIM_HOME` they stay under it. No standby: its sandbox is fixed without that folder. Deleting the slot, or
  `--fresh`, makes the next check-in register a new device with Google.
- `RealGmsAccounts` serves `IAccountManager` over Robolectric's null registration of the `account` service (by
  `ShadowServiceManager.addBinderService`, before the app is attached), and `ShadowRealGmsAccountManager` keeps
  Robolectric's `AccountManager` shadow out, so the framework's `AccountManager` runs. Accounts, passwords, user data
  and set tokens are in `DATA_ROOT/real-accounts.json` (mode 0600), read at each call. `getAuthToken` asks the
  authenticator each time (Play services declares custom tokens). One user: every account is visible to every package.
- The calls that read or change credentials check the caller (this process's app), as AccountManagerService does
  (`demand`): Google's own apps may manage every type; any other only a type other than com.google whose accounts it
  added itself. `getAuthToken` sends the authenticator the caller's own package name. `--instrument` is refused with
  `real`. The app's code still runs as the Mac's user, so nothing stops it opening the file. Checked by
  `scripts/real-accounts-check.py`.
- Instances of Google's apps are not recorded (`GmsGate.notRecorded`): their slot holds the check-in and may hold the
  session, and a recording is a file sent to others. `--rec`, `--network record:` and `--network-unmatched fetch:` stop
  the launch, and `rec` answers only `status`. A move to another machine takes `serve` or `beam`, which refuse `real`.
  The app's own instance records as usual; what it got from AccountManager is its own data, as on a device.
- The authenticator is bound again at the next call after a bind that failed, timed out or ended (Play services
  starting late or restarting). Not checked against a real Play services restart.

## Open

- The activity recognition row above was found in a real run's log and fixed from the code (the permission check read in
  Play services' dex, reproduced with the test app); not run against the real Play services since. The Play Store's old
  HTTP path has been: its experiment sync answers 200 (2026-12-25).
- **Signing in (2026-12-25, a new device registered at google.com/android/uncertified, typed through `type`): not
  completed.** One attempt passed the address step and was cancelled by `back`; the next was answered "This browser or
  app may not be secure" after the address. apksim logged no error, and the WebView's code was the one a sign-in
  completed with on 2026-12-24. What Google judged is not known; apksim does not disguise its WebView or its input. So
  the test app's real ID token, access token and `GoogleSignIn` have not been tried.
- **Play Integrity: no token.** Without a signed-in account, the classic request reaches the real Play Store's
  `IntegrityService`, whose `requestIntegrityToken` fails with -100 (the Play Store's internal error 7637, mapped from
  an error value in the response it handles). Play services logs `[flow pia_attest] DroidGuardRunner.initSignalCollection():
  VM.init() failed`; whether that is the cause is not known, nor why the VM fails (its library loads; no Java exception
  and no unimplemented system call is reported). Not tried: standard requests, and with an account.
- **Maps: the module does not load.** `DynamiteLoader` from Play services now runs in the app and reads the modules'
  version (203115000), then `loadModule2NoCrashUtils` fails: Play services' Chimera provider answers with a
  `ParcelFileDescriptor`, which the relay between instances cannot carry
  (`FileDescriptorFromParcelUnavailableException`). Passing file descriptors across instances is what is missing; the
  renderer, the GLES path and an API key have not been reached.
- The Play Store still crashes on a background thread some time after start
  (`ApplicationRuntime.getBaseApkOptimizationInfo()` is null); `gms-real-run.py` starts it again up to three times.
- An app may carry an integrity gate of its own: one game (Unity, two splits) started beside the real Play Store and
  Play services, and its publisher's gate then refused the device for its native library files, before any billing
  call. Not worked around, as with Play Integrity. So no real app has opened the buy sheet here yet: the PendingIntent
  path is checked only between the two test apps (`scripts/crossapp-check.py`).
- DroidGuard (the device attestation VM Play services downloads) fails with `VM.init() failed`; check-in and sign-in
  succeed without it. Whether the Play Store or a purchase is refused for it is not known.
- On SDK 35 and later Play services itself serves `content://com.google.android.gsf.gservices` (GSF's own provider is
  switched off by a resource). Whether GSF's instance is needed at all has not been checked.
- The Play Store's buy sheet (`BUY_INTENT`) and Play services' resolutions are PendingIntents; they cross instances as
  docs/multi-app.md "PendingIntents across apps" says. A purchase also needs the app and a product in a Play Console
  (with a Payments merchant account on the developer account) and a license tester; the fixture has none.
- `apksim os` passes no `--play-services`; the broker script opens no windows.
- Every app under `real` gets a handler (`RealGms.beforeAttach`) that prints an uncaught exception before the app's own
  handler sees it: Play services' kills the process without a word.

