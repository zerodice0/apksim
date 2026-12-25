# Data slots, external storage, device paths and sysfs files

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `Storage`: per-PID scratch under `work/tmp` (swept on next launch) and persistent app data under
  `work/cache/data/<pkg>/default` (or `instance-N` when several run); `--fresh` empties the slot it takes first.
  `work/` is a checkout's state folder; an installed release's is `~/Library/Application Support/apksim` (a space in
  the path; launch.md "State folders"), and data slots and their `.device/` folders are under its `cache/data` the same way.
  `SlotDevice`: what a device keeps outside the app's data, beside the slot in `<slot>.device/`, taken with the slot
  before Application.onCreate (warm or cold): `sdcard/` is external storage (`/sdcard`, its public folders such as
  Download inside it, mounted; Robolectric's was two temp folders per process, "removed"; the File overloads too:
  `getExternalStorageState(File)` for anything under it, emulated for it and the app's external folder; it is also the framework's first external folder, `UserEnvironment.getExternalDirs`, whose empty list made `Environment.isExternalStorageManager()` throw, and all-files access is its op's default, so that answers false as on a device: `apksim://slot`'s storage line; `SlotDevice.mount` does all of it for a test run too), and `settings.properties`
  the Settings.Global/Secure/System values that differ from the defaults (by the app or `adb shell settings put`;
  Robolectric's static maps, read every 250 ms from Host's loop and on exit (Host.exit, the warm client hanging up,
  a JVM shutdown hook for SIGTERM and the app's System.exit), as no write hook exists, and written a
  last time by `SlotDevice.close` at the start of `SimTestEnvironment.resetState`, which then ends it: the reset puts the
  defaults back, and a flush after it (the warm client hanging up after Host.run threw) erased the file; not
  animator_duration_scale or font_scale, which `animscale`/`fontscale` own). Apps keep a device id in /sdcard and a
  setup-done flag in Settings.Global on purpose; before, every launch lost them. `--fresh`, `ctl.py erase` and serve's
  cleanup clear it with the slot (`--fresh` keeps one thing, real FCM's device registration: play-services.md "FCM"); `--sdcard-file PATH=text:TEXT|BASE64` (repeatable; `SdcardSeeds`, 64 KB a file, 72 KB in all, inline so serve and beam allow it) writes a file into the slot's `sdcard/` before onCreate, over what the slot had; `--data-file PATH=text:TEXT|BASE64` (issue 752; `DataSeeds`, `SlotDevice.seedDataFiles`) does the same into the app's own data, the slot itself, under `DataSeeds.DIRS` (the folders `TabFiles` takes), sharing those limits; unlike the other seeds it is written again when the app restarts itself (the issue asks for it, so the app's own change to the file is undone); it deletes a preference file's `.bak` and a database's `-journal`/`-wal`/`-shm` first (`DataSeeds.stale`), never writes through a link the app made, and runs in running instances only; what the app reads in `attachBaseContext` comes before it (the slot is not linked in yet), and a preferences file opened there stays in ContextImpl's per-process cache, so `onCreate` misses the seed too and a later `apply()` rewrites the file (from the code, not run; any persisted preference has this limit). Checked: `scripts/slot-check.sh`; (the rewrite after `apksim://exit?kind=restart` and the `.bak` removal included); by hand, the journal and `-wal` removal, the refusals and a linked `files`; not driven through a serve or beam session. Not done: a tab message that relaunches the app in its session (issue 752's second part). `--broadcast 'ACTION;es|ez|ei|el|ef:K=V'` (repeatable, 64 at most, 1024 characters each: issue 422, each costs one ordered `sendBroadcast` before the first activity, and the `i` message says `maxBroadcasts`; `LaunchBroadcasts`, from `Host.run` just before the start activity, so after Application.onCreate; ordered, package-set, runtime and manifest receivers; logs `[apksim] broadcast ACTION: result=N`; the test app's `ComposeApp` has a `dev.apksim.testapp.SET_FLAG` receiver) sends one to the app; `--setting NS:KEY=VALUE` (repeatable) sets a value before onCreate, kept like a
  `settings put`, and in test runs at each test's setup (one for animator_duration_scale or font_scale runs the
  control's code, `setAnimatorScale`/`setFontScale`, and is not kept; `--anim-scale` wins over an
  animator_duration_scale seed; the font scale is `--font-scale`, else the last
  font_scale seed, with Settings.System FONT_SCALE beside it (as `fontscale` now sets too), set again after each setQualifiers that resets it: Host.run's, and a test's setup in SimRunner,
  so the test's activities get it too). Test runs otherwise start each test from a clean device.
  `scripts/slot-check.sh` checks it (CI: `ci-smoke.sh`). Files written beside their final name and renamed into place get `Storage.tmpTag()`, PID plus a random part:
  containers sharing a cache volume repeat PIDs (the image's JVM is PID 1).
- `DeviceSettings`: the 37 settings of the probe's list that every device has and Robolectric lacks (the brightness, the
  rotation lock, `accessibility_enabled`, `default_input_method`, `device_name`...), so `getInt` without a default no
  longer throws SettingNotFoundException. `seed` puts them straight into the shadows' maps where nothing is there yet:
  at the start of each launch and each test's setup (`SimRunner`, beside `ShadowSimProcess.starting`), so `Application.attachBaseContext` reads them;
  `SlotDevice.take` snapshots them as the defaults (so they are not written to `settings.properties`). What the slot stored and `--setting` come after
  them, just before the providers and onCreate: attachBaseContext does not see those. A phone's defaults, with the emulator's oddities left out (it never turns its screen off and stays on while
  plugged in). What mirrors apksim's own state follows it: `wifi_on`, `mobile_data` and `airplane_mode_on` (`network offline`, not
  both radios off) from `NetConnectivity.publish`, with ACTION_AIRPLANE_MODE_CHANGED, each only when its own state changed since it was last written
  (networks are published for other reasons too, and what a test, the app or `--setting` wrote stays); `ui_night_mode` from `--appearance` and
  `appearance`; `zen_mode` from `setInterruptionFilter`; `adb_enabled` from `--adb`; `device_name` from `--build MODEL`. Those but the last are `LIVE`:
  never kept in a slot nor read from one (last launch's airplane mode would come back), though `--setting` of one applies
  until its state changes, again after an app restarts its own process (`Restarts`; `scripts/slot-check.sh`). The default sounds are Uris of the emulator's files, which MediaStore here does not have: `getRingtone` and
  `MediaPlayer.create` of one are null as before, opening one is a FileNotFoundException. Writing a key does not move what it
  stands for (`settings put global airplane_mode_on 1` leaves the network up, as on a device). `DeviceDefaultsTest`; by hand, the options and that a relaunch
  starts from its own state.
- `DevicePaths`, `native/devicepaths.c` (`libdevicepaths`): the app's external storage is at a device's path. Before,
  Environment and the app's external folders answered the host folder of the data slot
  (`/Users/NAME/.apksim/cache/data/PKG/crawl-0.device/sdcard`), which an app shows (a "data folder" setting): it
  differed between instances and named the host's user. Now `SlotDevice.take` tells the framework
  `/storage/emulated/0` (Environment's directory and public directory, `UserEnvironment.getExternalDirs`, the storage
  state tables), and the library, put in front of libc in each instance's JVM by the launcher (`DYLD_INSERT_LIBRARIES` after
  `sandbox-exec` on macOS, beside libloopback; `LD_PRELOAD` on Linux, the image builds it), rewrites a path under
  `/storage/emulated/0`, `/storage/self/primary`, `/sdcard` or `/mnt/sdcard` to the slot's `sdcard` folder in every
  file call the process makes (`open`, `stat`, `opendir`, `rename`, `mkdir`, `remove`, `fopen`, `mkstemp` and its
  variants, xattrs, the `*at` and 64-bit variants; glibc's old `__xstat` family through `stat`, and `__xstat` when an
  old glibc has no `stat`; on the Mac `copyfile`, `renamex_np`, the plain `realpath` and UNIX03 `fopen` symbols that
  `bionic_lookup`'s dlsym hands an app's native code; and calls libc makes inside itself, which a preload or dyld
  interposing never sees, by wrapping their entry: `creat`, `scandir`, `glob` (matches unmapped back), `nftw`/`ftw`
  (the callback sees device paths), `fts_open` (its root only), `inotify_add_watch` on Linux), so the JDK,
  Robolectric's SQLite and the app's ELF code all reach it; `realpath` of a device path answers a device path (also
  in its buffer when it fails), and so does `getcwd` inside it, so `getCanonicalPath` shows nothing of the host. A
  device path is folded lexically first (`..` included: `/storage/emulated/0/..` is `/storage/emulated`, as the
  device resolves it), and the rest of `/storage` (`/storage`, `/storage/emulated`, `/storage/self`) is a skeleton of
  empty folders in the scratch folder (`STATE/tmp/PID/device-root`), so the parents exist and `toRealPath` and
  `getFileStore`, which walk them, work. Java names the folders once the slot is taken (`DevicePaths.map`) and checks
  that a marker written to the slot's folder is found through `/storage/emulated/0`; without the library in the
  process (an old standby, `-Dapksim.devicePaths=false`) the app is told the host folder, as before, and stderr says
  `[apksim] device paths off: REASON`. `APKSIM_DEVICE_PATHS=0` does the same without the line, and launches cold (a
  standby's JVM has the library from its start; the standby that launch spawns does not inherit the variable). On
  Linux the launcher puts the library in `LD_PRELOAD` once, whatever an inherited value holds. apksim's own code
  (adb's `/sdcard`, a tab's pushes, seeds) reaches it either way. Not mapped: a relative path that climbs out after a
  `chdir` into external storage, a symlink's target read back (an absolute device target is written as the host
  path, which a moved slot leaves dangling), a descriptor's path (`fcntl F_GETPATH`, `/proc/self/fd`), the entries
  `fts_read` walks, child processes (`ProcessBuilder.directory` in external storage fails), and test runs (they keep
  Robolectric's temp folders). `getExternalFilesDir(null)` is Robolectric's `.../Android/data/PKG` (a device adds
  `/files`), before and after. `apksim://slot`'s "paths:" and "fileops:" lines (mkdir, write, rename, list, copy,
  canonical and real paths, the parent and `..`, a SQLite database, delete in external storage), `scripts/slot-check.sh`
  (also with `APKSIM_DEVICE_PATHS=0`).
  The same library answers the system's fonts at a device's paths: `/system/fonts` is the runtime's fonts folder
  (`work/runtime/fonts`, the fonts Robolectric's Typeface already draws with) and `/system/etc/fonts.xml` the `fonts.xml`
  in it, whose names are those files (47 of its 249 are not there; Skia's font manager skips a file it cannot open, as
  a device's would). An app's own text engine reads them: Flutter's, through Skia's Android font manager, found none and
  had no fonts. Skia builds the font folder as `$ANDROID_ROOT/fonts/`, and a Mac or Linux process has no `ANDROID_ROOT`
  (a device's zygote sets it): the manager read `fonts.xml` (traced: opened, read to its end, closed) and then opened no
  font, since its folder was `/fonts/`, so every `TextPainter` and `Paragraph` laid out to width 0 and nothing was
  drawn, in the Impeller and the Skia software builds alike. `nativeSystemFonts` now sets `ANDROID_ROOT=/system` in the
  process's environment together with the mapping (the fixture's profile build, 'Hello' at 20 px: width 0.0 and height
  0.0 before, 46.0 and 23.0 after; `sans-serif`, `Roboto` and the default family alike). Named once the native
  runtime loads (`FastNativeLoader` → `DevicePaths.systemFonts`), so in test runs
  and standbys too, and off with the rest (`-Dapksim.devicePaths=false`, `APKSIM_DEVICE_PATHS=0`). The paths are folded
  first, so `/system/fonts/..` is not the runtime's folder; a running instance's sandbox refuses a write there (a device's
  `/system` is read-only); `realpath` of a font answers its host path. `libcfixture.c` `systemFonts` /
  `NativeLoaderTest.systemFontListAndFontsAreThere` open the first font from `$ANDROID_ROOT/fonts/` (which it requires
  to be `/system`, as on a device), the way Skia does; it fails with `ANDROID_ROOT is unset` without the variable.
  And the system's root certificates: `/system/etc/security/cacerts` and `/apex/com.android.conscrypt/cacerts` are the
  runtime's `work/runtime/cacerts` (`nativeSystemCerts`, `DevicePaths.systemCerts`, named beside the fonts), Android's
  layout of one PEM file per certificate named `HASH.N`, HASH being OpenSSL's `subject_hash_old` of the subject (MD5 of
  the subject's DER, first four bytes, little-endian, `%08x`) and N counting subjects that share a hash. An app's own TLS
  reads that folder and trusts nothing else: Dart's `dart:io` looks for `/apex/com.android.conscrypt/cacerts`, then
  `/system/etc/security/cacerts`, and on a Mac, with neither, every `HttpClient` and `SecureSocket` failed with
  `TlsException: Failed to find root cert cache (OS Error)` (the fixture's profile build, and a large Flutter app).
  `scripts/gen-cacerts.java` writes the folder from the JDK's trust store (`$JDK/lib/security/cacerts`, 143 certificates
  in 576 KB, about 0.4 s): `scripts/build.sh` runs it (its stamp, the SHA-256 of the generator and the store, makes it a
  no-op when neither changed, checked in bash before Java starts; `prepare-runtime.sh` wipes `work/runtime`, and
  `setup.sh` runs `build.sh` after it), so a launch costs one JNI call and writes nothing, in a release package
  (`package-release.sh` copies `work/runtime`, without the folders of a generator run killed mid-way, and checks the
  folder) or a read-only install as well as a checkout, and a standby needs nothing beyond what the fonts need. The
  mapping is made whether or not the folder exists at launch (the generator's swap leaves it missing for about 1 ms).
  Checked: all 143 names equal `openssl x509 -noout -subject_hash_old` of their file; BoringSSL's hash-directory lookup
  in Flutter's engine finds the roots by those names: the fixture's profile build gets `200` from `https://example.com`
  through `HttpClient` and connects with `SecureSocket`, and a self-signed server on loopback is refused with
  `HandshakeException` (so the folder is what decides, not a bypass), against `TlsException` with
  `APKSIM_DEVICE_PATHS=0`. `libcfixture.c` `systemCerts` / `apexCerts` and `NativeLoaderTest.systemRootCertificatesAreThere`
  / `conscryptApexRootCertificatesAreThere` list each folder (at least 50 `HASH.0` files) and read the first as PEM; the
  `/apex` one runs where the device has it (Android 14, and in apksim). The Linux image maps the same paths (the library
  is shared, and the engine in the image is the same Android `libflutter.so`, which looks at the Android paths, not at
  `/etc/ssl/certs`): `docker/Dockerfile` runs `gen-cacerts.java` in the build stage with the image's JDK, whose store is
  the final stage's JRE's too. Checked on the arm64 Linux image (2026-12-21): it was built, holds 143 certificates in
  `work/runtime/cacerts`, `NativeLoaderTest` and `DeviceIdentityTest` ran 87 tests there (73 passed, 14 skipped, 0 failed),
  and the corpus's four Flutter apps were `ok`. Dart's TLS itself was not checked end to end on Linux.
- `/proc` on the Mac (`DevicePaths.proc`, the same library): `/proc/cpuinfo` and this process's `/proc/self/statm` (and
  `/proc/PID/statm`) are written into the scratch folder each time they are asked for and answered from there, to Java and
  native code alike; a Mac has no `/proc`, and both failed with ENOENT, which no device does (Flutter's engine reads both
  as it starts and for its memory). cpuinfo is a block per CPU with the features of the `AT_HWCAP` that `getauxval` and
  `/proc/self/auxv` answer (native.md "What a device answers"), Apple's implementer code and no part number; statm is the
  process's virtual, resident, shared and own memory in the 16 KB pages `sysconf` names. Linux has its own. Not done:
  the rest of `/proc` (`meminfo`, `self/status`, `self/maps`, `sys/...`), `realpath` of the two answers the host path, and
  an x86_64 Mac has no cpuinfo (ENOENT), as before. `NativeLoaderTest.procCpuinfoAndStatmAreThere`.
- `MediaStoreProvider`: MediaStore, the content provider `media`, over the files of `/sdcard` (in a test run,
  Robolectric's temp folder for it). Robolectric puts its `FakeMediaProvider` there (`robolectric.installFakeMediaProvider`,
  which `SimRunner` now turns off): random file names, a video refused in Downloads, no IS_PENDING, sizes or owners, so
  no app could publish anything. `InstallState` registers ours at each test's setup and before a running instance's
  Application.onCreate; it opens nothing until it is used. The table is SQLite, `media.db` in `<slot>.device/` (a saved
  picture is still listed at the next launch; `--fresh` and `erase` clear it with the slot) or in memory in a test run.
  Its columns are the `@Column` constants of the framework's own `MediaStore` classes; a slot an older apksim wrote gets
  those it lacks.
  - Volumes `external` and `external_primary` (`internal` is empty), `images/media`, `video/media`, `audio/media`,
    `downloads`, `file` and their items. Kept as on a device with a targetSdk of 30 or more: the folders and types each
    collection takes (its exception texts too), RELATIVE_PATH and DATA as places, defaults for what is left out,
    an extension made to agree with the type, `name (1).ext`; a pending or trashed file under `.pending-SECOND-name`/
    `.trashed-...` and out of every listing unless asked for (`QUERY_ARG_MATCH_PENDING`, `setIncludePending`, an item's
    own Uri); read-only columns ignored; a strict projection, and a strict grammar for selections and sort orders (a
    `LIMIT` in one throws); query Bundles (SQL and column sorts, limit, offset) and `?limit=`; GENERATION_ADDED/MODIFIED.
  - Who sees what: an app its own rows; others' images, videos and sounds with `READ_MEDIA_*` (`READ_EXTERNAL_STORAGE`
    below a targetSdk of 33); everything with all-files access. Writing to another's throws RecoverableSecurityException
    where the app may read it, SecurityException else. Others' means put there from outside the app (`adb push`,
    `--sdcard-file`, a file pushed from a shared tab: `markPushed`, an extended attribute, so a file system without those makes it the app's).
  - The files are the truth (`sync`): each answer first walks `/sdcard` (not `Android/`), adds what the app wrote with
    `File` or adb pushed, reads again what changed and drops what is gone. A device's scanner does that on its own a moment
    later, so here a row is never late. A file behind a dot or a `.nomedia` is a row of no media type.
    Size and dates always; WIDTH, HEIGHT, DURATION, ORIENTATION, BITRATE, tags from the file (`MediaFacts`, `BitmapFactory`
    bounds, EXIF) once it is not pending. A file that does not parse is listed without them: `Mp4` believes no count or
    length the file has no bytes for, and stops at 4 million samples, as one broken video would otherwise fail every query.
  - Names are compared without case, as on shared storage, also on a Linux host, whose file system has `A.txt` beside
    `a.txt`: `photo.txt` after `Photo.txt` is `photo (1).txt`, `download/` is the `Download` there is (RELATIVE_PATH
    keeps the app's spelling), and of two such files written by path one is listed. Checked on a Mac by pointing
    `java.io.tmpdir` at a case-sensitive disk image.
  - `openFile` opens the file itself, so everything that plays a file plays the item. On the writer's close the row is read
    again and observers told, on the main thread; `insert`, `update`, `delete` tell them before they return, under
    both volumes' names and every collection that lists the item. `loadThumbnail` gives a JPEG of a picture or a video's
    first frame; `Images.Media.getBitmap` (`ShadowSimImagesMedia`: Robolectric's made up a 100x100 picture) and the old
    `Thumbnails.getThumbnail` go the same way. `MediaStore.scanFile` and `MediaScannerConnection` (`ShadowSimMediaScannerConnection`; Robolectric's
    never called the listener) answer with the item's Uri; `getVersion`, `getGeneration`.
  - A stream a test registered (`ShadowContentResolver.registerInputStream`, `registerOutputStream`) still wins, as it
    does over any provider.
  - Not done: rows for folders; albums, artists, genres, playlists and thumbnails as collections (empty); the
    confirmation dialogs (`createWriteRequest`, `createDeleteRequest`...: UnsupportedOperationException); the photo picker's and
    cloud calls; `getDocumentUri`; location redaction; pending files cleared a week later; SD cards.
  - In a test run too the storage is mounted and emulated (`SlotDevice.mount`, at each test's setup), its public folders
    are inside `getExternalStorageDirectory`, and it is StorageManager's one volume and `external_primary` of
    `getExternalVolumeNames` (`ShadowSimEnvironment`, `ShadowSimStorageManager`). A state or folder a test sets in
    `ShadowEnvironment` wins, and volumes it adds to `ShadowStorageManager` replace this one. /sdcard is the framework's first external
    folder there too (`getObbDirs`, `getExternalMediaDirs`, `isExternalStorageManager`), with a folder a test adds after it.
  - `ShadowSimStorageManager` also answers `getUuidForPath`, `getCacheQuotaBytes` (64 MiB, not enforced) and
    `getCacheSizeBytes` (the real size of the app's cache) and `getAllocatableBytes` (what `StatFs` says is available, less
    the 5%, at most 500 MB, the system keeps).
  - There is no index kept up behind the app's back: each call compares the rows with the files. With 3,000 pictures
    (M-series Mac) the first query after they arrive reads them all in 1.1 s, and each later one takes about 27 ms.
  - What tells a pushed file from the app's own is the extended attribute `user.apksim.pushed`. A file system without user attributes
    keeps none: the file is then listed without READ_MEDIA_*, and the log says so once.
  - `MediaStoreTest` in the suite states a device's behaviour; `scripts/slot-check.sh` has the download that outlives its
    process, `adb pull` of it and a pushed file the app may not see (`apksim://slot`'s "media:" line).
- `SysFiles`: hardware state files under `/sys` an app reads itself (a camera privacy cover's `cam_privacy_state`;
  issue 376). `--sysfs /sys/PATH=VALUE` (repeatable, `-Dapksim.sysfs.N`, warm launches too) and the `sysfs` command
  (`sysfs`, `sysfs PATH`, `sysfs PATH VALUE...`, `sysfs clear PATH|all`; chain `key CAMERA` for the app to re-read) back a path with a file in the
  process's scratch folder (value plus a newline). The translator sends the path String of `new File(String)`,
  `new FileInputStream(String)` and `new FileReader(String)` through `SysFiles.map`, so File.exists, FileReader and
  `File.toPath()` reads see it; `Paths.get`/`Path.of` and `File(parent, child)` are not mapped. Only `/sys/` paths (at most 32 entries); a page may carry `--sysfs` (8 seeds, values to 128 characters) and send `sysfs /sys/PATH VALUE` and `sysfs clear /sys/PATH` (`SysFiles.validPath`: 1-16 plain segments, no `.`/`..`; a tab's runs of spaces in a value become one); the app sees the backing file's path from `File.getPath`. Seeded just before Application.onCreate, so the constructor and attachBaseContext read nothing. The translator's output for every class calling those three constructors changed on purpose.
  Running instances only (seeded in `Host` after `SlotDevice.take`). The test app's `apksim://slot` shows
  `/sys/devices/apksim-test/state` ("sysfs: 1") with a Reread button.

## System state an app reads
Values every device has and Robolectric leaves at zero, null or an exception, found by the device-difference probe (docs/conformance.md).
Each is a lazy shadow (`SimRunner.BASE_SHADOWS`) that works the answer out in the call, so a launch pays nothing for one nobody asks; what a test sets
through Robolectric's shadow, or the app through the framework, wins. In test runs and running instances alike. `DeviceStateTest` and `AppTaskTest` state
it; both also pass on an API 37 emulator (but for the shadow-only tests, skipped there).
- `ShadowSimStatFs`: the host's disk, with the JDK's own calls, so a full Mac is a full device. A path of a device that the host lacks (`/data`,
  `/system`...) has the figures of the app's data folder; another that does not exist throws IllegalArgumentException, as `statvfs` failing does on a
  device (Robolectric: zeros). `getBlockCount()` and the other int getters stop at `Integer.MAX_VALUE` (8 TB). A beamed app sees a 128 GB device, half of
  it free, always: a web site's APK must not learn the size of the visitor's disk nor follow its free space (only in part: `java.io.File`'s getTotalSpace and getFreeSpace, and native `statvfs`, still show the host's).
  Not done: `StorageStatsManager`.
- `ShadowSimActivityManager`: `getMemoryInfo` is a phone sold with 8 GB (7,600 MB in total, about 4,600 less this process' Java heap available, threshold
  216 MB, never `lowMemory`), on every `--device`, not the host's memory: an app on a 64 GB Mac would size its caches for it. The
  `memory` command sends trim callbacks and does not change these figures. `getDeviceConfigurationInfo`: touch screen, keyboard and navigation from
  the system's Configuration (`Device.configuration`; a TV's follow), GLES 3.0, the newest a context here has (`ShadowSimGLES30`; nothing of GLES loads for the question).
  `getRunningAppProcesses` and `getMyMemoryState` give the app's process with the importance of the state it is in at
  the call (`ProcessStates`), mapped from the process state a device's OomAdjuster would give it
  (`procStateToImportanceForTargetSdk`, so a targetSdk below 26 reads the old values): 100 with the app in front (also
  before its first activity). Off screen, the most important of: 125 while a service has called startForeground, 300
  while a started service or a receiver runs, 230 while a job runs (200 a user-initiated one), 325 behind `lock` with an
  activity, else 400. A test run is 100 with an activity started and 125 without, as under instrumentation on a device.
  Before there is an Application to look at (its constructor) the answer is 100, and nothing here makes one: the names
  and targetSdk are the bind's (`ActivityThread.mBoundApplication`). Robolectric left it at 100, so Firebase Messaging
  (`DisplayNotification.isAppForeground`) posted no notification for a message to an app sent home.
  - **`android:process`.** A service or receiver with a process of its own (and a job in one) counts for that process,
    not the main one, and `getRunningAppProcesses` lists it once one of its components has run (400 afterwards), with a
    pid no host process has: everything runs in this JVM, so code in that component asking `getMyMemoryState` hears the
    main process's answer. A binding from the main process hands the other one the main one's state (BOUND_TOP, 100,
    while in front). An activity counts for the main process wherever the manifest puts it. Providers in another process
    are not run at all.
  - **Another app's binding** (`apksim os`) hands this app's process the client's state as it was when it bound, by the
    bind's flags (`BIND_WAIVE_PRIORITY`, `BIND_NOT_FOREGROUND`); a later change of the client's state does not follow.
    A binding within the app's main process raises nothing, as on a device.
  - `getUidImportance` and `getPackageImportance` (both hidden from the SDK) answer for the app's uid and package: the
    most important of its processes. `getRunningServices` lists the app's started and bound services and running jobs
    (what a test set through `ShadowActivityManager` wins, for these as for the uid's importance).
    `RunningAppProcessInfo.lastTrimLevel` is the level `memory` last sent; `onTrimMemory(UI_HIDDEN)` leaves it 0, as
    AOSP does without memory pressure.
  - **`UsageStatsManager`** (`ShadowSimUsageStatsManager`, running instances): `queryEventsForSelf` and, for an app with
    usage access (`PACKAGE_USAGE_STATS` granted, `permission grant`), `queryEvents` give the app's activities resumed,
    paused and stopped, its started services entering and leaving the foreground, and under `lock` the screen's and
    keyguard's events (`queryEvents` only, as they are the system's). `AppOpsManager`'s answer for usage access stays
    Robolectric's. `queryUsageStats`, standby buckets and `isAppInactive` stay Robolectric's too.
  - **`home` and `lock`** (`DeviceControls.hide`) call the app in a device's order: after `home`, onPause, the window's
    focus lost, `onTrimMemory(UI_HIDDEN)`, onStop, onSaveInstanceState; after `lock`, onPause, the trim, onStop,
    onSaveInstanceState, the focus lost and `ACTION_SCREEN_OFF`. onPause still reads 100; what follows reads the new
    importance. With a foreground service neither sends the trim. `onTrimMemory` (and `memory`'s) goes to what
    ActivityThread tells: the Application, the activities, the services (started, bound, running jobs) and the content
    providers. `process-death` behind either restores what onSaveInstanceState gave then, without saving again.
  - **The screen** is apart from where the app is: `lock` turns `KeyguardManager.isKeyguardLocked` true and
    `PowerManager.isInteractive` false (before onPause when the app is in front), also after `home` or with no activity.
    `isDeviceLocked` follows `isDeviceSecure`, false on the simulated device unless a test sets it, as on a phone with
    no PIN. `unlock` sends `ACTION_SCREEN_ON`, unlocks, and sends `ACTION_USER_PRESENT`; an app locked from the front is
    restarted and resumed between the two and then gets the focus back, one sent home before stays there until `resume`.
  - **Which broadcasts reach manifest receivers** (`ImplicitBroadcasts`, as AOSP's `BroadcastSkipPolicy` decides;
    Robolectric registers them like the app's own, and delivered everything to them). None flagged
    `FLAG_RECEIVER_REGISTERED_ONLY`; and in an app targeting 26 or later, an implicit one (no component, no package)
    only with `FLAG_RECEIVER_INCLUDE_BACKGROUND`, a signature permission the sender requires, or an action on
    developer.android.com's "Implicit broadcast exceptions" list
    (https://developer.android.com/develop/background-work/background-tasks/broadcasts/broadcast-exceptions, read
    2026-12-24; AOSP's senders of those set the flag). Registered receivers get them all, and another app's broadcast
    under `apksim os` follows the same rule. The flags are those of AOSP's senders (android14-release): registered only
    on `SCREEN_ON`, `SCREEN_OFF`, `BATTERY_CHANGED` and `TIME_TICK`; registered only before boot, which says nothing
    after it, on `USER_PRESENT` and the Wi-Fi, ringer and volume broadcasts, so the implicit limit alone keeps those
    from a manifest receiver. `scripts/process-state-check.py` and `ImplicitBroadcastTest` check it.
  - `scripts/process-state-check.py` (the test app's `apksim://process`; in ci-smoke's app leg), `ProcessImportanceTest`
    and `manifest-fixture-check.sh` (the early calls) check it. The importance and the callback order behind `home` and
    `lock` are those read on an Android 16 device (SM-A256N; `home` also on an SM-A245N, whose PIN kept its lock from
    being tried). The rest comes from AOSP's OomAdjuster, JobServiceContext and ActiveServices and was not compared with
    a device. The importance read at the activity's focus change was not compared with a device's.
- `AppTasks`: the app's one task, id 1 in `Activity.getTaskId()`, `getAppTasks()` and `dumpsys activity` (`Host` keeps one stack). Its info is read from
  the activities alive at the call, the one whose onCreate is running included (`appTasks[0].setExcludeFromRecents(true)` is called there).
  `finishAndRemoveTask` finishes them all after the call returns, without the app's own `finish()`, as the system does: a running
  instance then exits, and its exit line names the caller. `moveToFront` comes back from `home` (not from `lock`; not under `apksim os`, where the shell
  says who is in front: one stderr line). `addAppTask` answers -1. Not done: there is no Recents screen, so an app whose last activity has finished has no
  task, where a device keeps the entry until it is removed; none in Application.onCreate before the first activity; `moveTaskTo` and
  `requestWindowingLayer` never call back; `getRunningTasks` and `getRecentTasks` are still empty.
- `ShadowSimBatteryManager`: the properties come from the sticky ACTION_BATTERY_CHANGED (`SystemBroadcasts.battery`: full, discharging, as before; now with its
  icon, cycle count and charging status), so the two agree, also after a sticky broadcast a test sends. 4,000 mAh when full; the current is negative while
  discharging. The energy counter stays `Long.MIN_VALUE`, as on the emulator.
- `ShadowSimUiModeManager`: the mode type and night mode of the system's Configuration, so `--device tv` and `appearance dark` are seen; not the caller's
  resources, whose night mode AppCompat overrides. After `setNightMode` the app's own value stays until the next `appearance`, and no configuration follows from it (as
  before). Providers and Application.onCreate run before the launch's qualifiers and `--appearance` reach the Configuration: there
  both it and `getDeviceConfigurationInfo` read what the launch asks for (`Device.configuration`), while `Resources` still has Robolectric's light phone.
- `getInstallSourceInfo` (`ShadowSimPackageManager`): as after `adb install`: initiated by `com.android.shell`, no installer, source OTHER; an installer given with
  `setInstallerPackageName` is named. `getInstallerPackageName` is null then, where Robolectric could throw "not installed".
- `EmptyServices`: RestrictionsManager (an empty Bundle, no admin), the global search's searchables and LauncherApps' installer sessions (none), and
  TranslationManager, whose every request is refused at once as on a device without a translation service: `getOnDeviceTranslationSettingsActivityIntent` held
  its caller for the framework's 60 s, and a translator's callback never came.
- `ViewConfiguration.hasPermanentMenuKey()` is false (`ShadowSimViewConfiguration`), as on every device with a navigation bar.
