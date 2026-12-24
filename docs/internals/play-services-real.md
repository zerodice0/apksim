# `--play-services real`: Google's own Play services (in progress)

Google's APKs run as apps in apksim; `dev.apksim.gms` (the simulation) stays unloaded. `GmsGate.real()` is the switch,
and everything below is behind it unless it is listed as a general fix (one every app gets).


## How far it gets (2026-12-24, Play services 26.45, GSF 16)

Play services starts with the Services Framework as its `--peer`, loads its Chimera modules (dynamite modules from its
splits), checks in with `android.googleapis.com/checkin` (GSF ID in shared preferences `Checkin`, key `android_id`)
and opens MinuteMaid's sign-in WebView (`gms signin`), which stays up. **Sign-in is blocked by Google**: submitting an
identifier answers "Couldn't sign you in. This browser or app may not be secure." (seen once, headless, with a
made-up address typed by `type`; whether a hand-typed real one is answered the same is not checked). The likely cause is
that the page runs in the Mac's WebKit under a device WebView's Chrome user agent (webview.md), which Google's check of
embedded browsers can tell apart; it is not traced further, and apksim does not disguise the engine to pass it. Without
a signed-in account the Play Store and billing cannot be tried, so the work stopped there. Not done: GSF's providers for
a second process, the Play Store (vending), cross-instance binds, billing.

## What it took

General fixes:

| What broke | Fix |
|---|---|
| Play services' manifest is 1.2 MB | `Splits` allows 4 MB |
| `android:isolatedSplits` crashed LoadedApk | `ShadowSimPackageParser` clears the flag: all splits are in one loader |
| A `getPackageInfo` in `attachBaseContext` recursed until the stack overflowed | `ShadowSimPackageManager` reads `ActivityThread.currentApplication()` |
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
| `isTetheringSupported` on the main thread waited for good on Robolectric's silent `tethering` | `RealGms.tethering` answers unsupported |
| Every permission it requests, and `ACCOUNT_MANAGER` | `RealGms.grantPrivileged` |
| `org.apache.http.legacy` | `scripts/gms-real-setup.py`, added by the launcher |

serve, beam and mcp refuse `real` (it signs in to Google on the host).

## Checks

None in CI: the APKs are Google's and the user's. By hand: the launch in `docs/play-services.md`, `logcat on`, and
`Checkin Succeeded` in the log; `gms id`; `gms signin` and `shot` show the sign-in page. Run with a data slot you keep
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

## Open

- Google's sign-in refuses the browser (above). Everything after the identifier step (account storage through
  `RealGmsAccounts` included) has never run.
- GSF runs only as `--peer`: its gservices provider answers nothing. Play Store and the bind, provider and broadcast
  brokering between the app, Play services and Play Store are not done.
- `gms signin` installs a handler that prints uncaught exceptions before Play services' own kills the process.

