# `--play-services real`: Google's own Play services (in progress)

Google's APKs run as apps in apksim; `dev.apksim.gms` (the simulation) stays unloaded. `GmsGate.real()` is the switch,
and everything below is behind it unless it is listed as a general fix (one every app gets).


## How far it gets (2026-12-24, Play services 26.45, GSF 16)

Play services starts with the Services Framework as its `--peer`, loads its Chimera modules (dynamite modules from its
splits), checks in with `android.googleapis.com/checkin` (GSF ID in shared preferences `Checkin`, key `android_id`)
and opens MinuteMaid's sign-in WebView (`gms signin`). Not done: AccountManagerService (accounts, tokens, the
authenticator for other apps), GSF's providers for a second process, the Play Store (vending), cross-instance binds,
billing.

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

Real mode only:

| What Google's code needs | Where |
|---|---|
| Peers in the PackageManager before `attachBaseContext` (general, `--peer`), with a data folder | `InstallState.installPeerPackages`, `SystemLink.installPackage` |
| A clock that ticks for a main thread spinning on `uptimeMillis` | `ShadowGmsClock` |
| Mainline service managers, `statsmanager`, the `android` package | `RealGms` |
| Slice grants to absent packages, `ParcelFileDescriptor.detachFd`, a PendingIntent's creator uid | `ShadowRealGms*` |
| Its Conscrypt: `Socket.impl.fd` (NIO sockets, no SOCKS) and authType `GENERIC` | `RealGms.plainSockets`, `RealGmsTrust` |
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

- After `gms signin`, Play services can kill itself about a minute later: an `AsyncTask` of the sign-in screens gets
  `IllegalStateException: IBinder used after unbindService` from one of its own services (`gms signin` installs a
  handler that prints such exceptions). Not yet traced to the unbind that apksim delivers.
- GSF runs only as `--peer`: its gservices provider answers nothing. Play Store and the bind, provider and broadcast
  brokering between the app, Play services and Play Store are not done.

