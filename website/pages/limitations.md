---
description: "What apksim simulates and lacks: no real Google Play Services, one Android version (API 37), one process per app, native library and sandbox limits."
title: "Limitations: what is real and what is simulated"
---

<div class="page-hero" markdown>

# Limitations

<p class="sim-lead">apksim is a fast UI and logic runtime, not a full Android device. Know where it simulates system behaviour before relying on it for release verification.</p>

</div>

This page is about apksim, the open-source project at [github.com/aglose/apksim](https://github.com/aglose/apksim). The limits of `android apksim`, the simulator in Google's Android CLI, are not the same: [apksim vs. Google's droidsim](apksim-vs-droidsim.md) tells the two apart.

[See weekly app launch results →](https://apksim.dev/compatibility/)

!!! tip "Audit your APK in seconds"

    Run `apksim compat app.apk` (needs Python 3) to check an APK without starting it: libraries for this CPU, 16 KB pages, missing native libraries and imports, incomplete split sets, what its manifest declares that apksim ignores, and the simulated or missing services it refers to. See [Check an APK before launch](devices-and-launch-options.md#check-an-apk-before-launch). `scripts/subsystem-audit.py app.apk` lists every Android subsystem the APK references (Play Services, camera, sensors, Bluetooth, NFC, telephony, Health Connect, etc.) with apksim's support status and the relevant flags for each.

## What is real vs. simulated

| Area | How apksim handles it |
|---|---|
| **Android framework & UI** | Real AOSP Android 17 (API 37), Skia, HWUI, and SQLite. |
| **Text selection** | You can select and edit text. The floating magnifying lens stays hidden. |
| **Google Play Services** | Not present by default: apps that require it at launch must guard or mock those calls. `--play-services sim` turns on a stand-in for fused location (with geofences and mock mode), activity recognition, FCM registration, Google sign-in (with passwords and passkeys of Credential Manager), Play Billing and Play Integrity, with test results only: no real account, Google signature, purchase or integrity verdict (Google rejects its test tokens). Asked for separately, `--google-account oauth` signs you in with Google in the browser and gives the app Google's ID tokens, access tokens and server auth codes (the ID token checked once against Google; whether your server accepts them is untested), and `--fcm real` registers with Google and receives real push messages. Sleep detection, device orientation and other modules are not simulated. See [Google Play services](play-services.md). |
| **Google Maps** | A `MapView` or `GoogleMap` draws no map, with or without `--play-services sim`: the Maps SDK loads its renderer from real Play Services. apksim says so in `gaps`; run apps that need real maps with `--engine droidsim`. See [Google Maps](#google-maps). |
| **Other apps & intents** | A launch runs one app, with no other apps installed; on a Mac, `apksim os` runs several together, with activities, bound services, broadcasts and content providers across them ([Several apps at once](multi-app.md)). `http(s)` and `mailto` open on the Mac; sharing uses macOS share sheet; a stand-in browser answers OAuth browser checks, and a stand-in WebView provider (`com.google.android.webview`, package metadata only) answers `WebView.getCurrentWebViewPackage()` and `getPackageInfo`. Opening Android's general Settings (not for a result) shows a notice that points to the `locale` command and `--locale` for the language; Wi-Fi Settings, and general Settings asked for with a package, throw `ActivityNotFoundException` for the app to catch. |
| **Camera** | Simulated (`--camera fake`): 30 fps test pattern or static image via Camera2/CameraX, not the Mac's webcam. |
| **Sensors** | Simulated (`sensor` command): accelerometer follows rotation; light, proximity, steps, hinge angle, and shake can be scripted. |
| **Health Connect & BLE** | Scripted via `--health` and `--ble` presets/files rather than real hardware. |
| **App bundles & splits** | A bundletool `.apks`, `.xapk`, `.apkm` or a folder of APKs runs as one app (every feature split installed). Isolated splits, components declared only in a feature split's own manifest, and on-demand delivery (Play Core's `SplitInstallManager`) are not simulated. |
| **Code loaded at run time** | `DexClassLoader`, `PathClassLoader`, `DelegateLastClassLoader` and `InMemoryDexClassLoader` load APKs, jars, `.dex` files and buffers. Their classes are kept translated between launches, their native libraries are loaded (for the device's 64-bit ABI), and files a library adds to the app's class path by reflection on `Context.getClassLoader()` (Play Core's SplitCompat, hot-fix frameworks) are found. A hot fix cannot replace a class the app has already used, and a library that looks for `pathList` in `SomeClass.class.getClassLoader()` instead does not find it. Native libraries are never unloaded. |
| **Flutter, React Native and other toolkits** | Flutter apps do not show their screens yet. A release build's engine starts with its real renderer (Impeller on OpenGL ES, through native EGL on ANGLE) and runs the app's Dart code, but nothing it draws reaches the window: the surface it draws into is not done. React Native apps start: all three in the test corpus reach a first frame, and run their screens. Go libraries (WireGuard, gomobile) run on arm64: their own Linux system calls are answered on a Mac, though they cannot start child processes there. |
| **WebView** | On a Mac a `WebView` shows a real page with the system's WebKit: loads, JavaScript, `addJavascriptInterface`, cookies, touch and keyboard input, the `WebViewClient` and `WebChromeClient` callbacks. `shouldInterceptRequest`, HTTP errors and a few more are not done. On Linux and in test runs pages do not load. See [WebView pages](#webview-pages). |
| **SMS, microphone** | `SmsManager` sends nothing and calls no sent or delivered intent back; `MediaRecorder` writes silent AAC audio. It never opens the host microphone. |
| **Processes (`android:process`)** | One process per app: activities, services and receivers declared in another process run in the app's one process; a content provider declared in another process is not created. See [One process per app](#one-process-per-app). |
| **`GLSurfaceView` and `VideoView`** | A `GLSurfaceView` calls its renderer at the display's rate and, with `--gles on`, shows what it draws (each frame is read back from GLES), as does a `TextureView` an app draws into with Java EGL; without `--gles on` the views stay blank. A `VideoView` prepares, reports its position and completes on time, without picture or sound. Media3 (ExoPlayer) shows video. |
| **Background work** | Supported: started/bound services, JobScheduler, WorkManager, alarms, and simulated FCM pushes (`push`). |

## One process per app

An app runs in one process in apksim, whatever its manifest declares. Activities, services and receivers declared with `android:process` (for example `android:process=":remote"`) run in that process too, on the same main thread:

- In an ordinary launch the `Application` is created, and its `onCreate` runs, once. On a device it runs again in each process the app starts. (A test run creates a fresh `Application` for each test, as it does for any app, but statics persist across tests.)
- Statics, Kotlin `object`s and other singletons exist once, shared by all of the app's components.
- Each native library is loaded once, so its static state (C++ singletons, globals, `JNI_OnLoad` work) is shared too. A library that each process initialises separately can fail on its second initialisation, for example with "already initialized".
- `Process.myPid()`, `getpid()` and other process-wide ids are the same for every component. Code that compares them, or keys state by them, sees one process.
- A service in another process is bound without IPC: `bindService` hands back the service's own binder object, not a proxy, so arguments are not copied through a `Parcel`.
- A content provider declared with another `android:process` is not created at all, neither at startup nor when the app queries its authority. A call to its authority finds no provider: `query`, `getType`, `call(Uri, ...)` and `acquireContentProviderClient` return `null`, and `call(String authority, ...)` throws `IllegalArgumentException` ("Unknown authority").

The supported answer today is one process per app. An app whose processes keep separate state (a library initialised once per process, a singleton with a different implementation in each) needs a guard for the case where both start in one process. Separate apps do get separate processes ([Several Apps at Once](multi-app.md)), but the components of one app do not. A second process for `android:process` is open work ([#877](https://github.com/aglose/apksim/issues/877)).

`android:isolatedProcess` services run in that process too, and `Process.isIsolated()` is false. `android:sharedUserId` is ignored: no other app shares this one's user id or files.

## Recording and media sources

With `--camera fake`, use Camera2 and `MediaRecorder.VideoSource.SURFACE` to record the simulated
camera. Both camcorder profile APIs report sizes up to 1080p. The recorder writes H.264 video and
silent AAC audio in MP4 or 3GP files. It also accepts Canvas frames. CameraX VideoCapture, the legacy
camera API, EGL recording, and recording limits and file rollover are unsupported.

`MediaExtractor`, `MediaMetadataRetriever` and `MediaPlayer` can open finite HTTP and HTTPS sources.
The extractor and retriever download the file during `setDataSource`, so call it off the UI thread.
MediaPlayer downloads during preparation. Use `prepareAsync()` on the UI thread. The limit is 256 MiB.
Redirects with caller-supplied headers or cookies are unsupported. The same format limits as local files
apply. Framework MediaPlayer reports size, duration and playback position without playing sound or
drawing frames. `MediaSync` supports normal speed and pause with an AudioTrack and timestamped video.

## WebView pages

On a Mac a `WebView` is backed by a `WKWebView` of its own in an off-screen window of the app's process: WebKit renders, and the page's frames are a layer of the apksim window, as a `SurfaceView`'s are. The page loads (`loadUrl` with headers, `loadData`, `loadDataWithBaseURL`, `postUrl`, `javascript:` URLs), runs JavaScript (`evaluateJavascript`, `addJavascriptInterface` with synchronous calls both ways, `console.*` into `onConsoleMessage`), shares cookies with `CookieManager`, takes touch (taps, scrolls with a fling, the wheel) and keyboard input, and tells `WebViewClient` and `WebChromeClient` what it does (`onPageStarted`, `onProgressChanged`, `onReceivedTitle`, `onPageFinished`, `onReceivedError`, `shouldOverrideUrlLoading`, `onJsAlert`, `onJsConfirm`, `onJsPrompt`, `DownloadListener`). Its user agent is a device's WebView. Each page costs about 20 MB in the app's process and WebKit's own processes besides.

What is not done:

- `shouldInterceptRequest` (WebKit cannot intercept `http(s)` loads of its own, so `WebViewAssetLoader` apps get nothing), `file:///android_asset/` and `file:///android_res/` URLs, `onReceivedHttpError`, `onReceivedSslError`, HTTP authentication, `WebMessagePort`s and `postWebMessage`, geolocation, file choosers, full-screen video, printing, accessibility inside the page, and saving and restoring state.
- Touch events in the page (pages get mouse and pointer events), long press, pinch zoom and text selection handles. `getScrollY` of the view does not follow the page's scroll; `computeVerticalScrollOffset` and `canScrollVertically` do.
- A transparent background shows black behind the page, not the views behind the `WebView`. `alert`, `confirm` and `prompt` get an answer from the client, or the defaults, and show no dialog of their own.
- The page's network requests are made by WebKit, not by the app's process: the network tap, `record`, `replay` and the conditions' delays and rates do not see them, and the `--no-network` sandbox does not stop them. `network offline`, both radios off and `--no-network` block every `http(s)` and `ws(s)` load of the pages and report it as `ERROR_HOST_LOOKUP`.
- Cookies and storage are not kept across launches.
- In an instance a web page beams (`apksim beam`), a `WebView` is the stand-in too: WebKit's processes are outside its sandbox, which would let a page reach the visitor's Mac.
- On Linux, and in test runs (`--instrument`), a `WebView` stays Robolectric's stand-in: the view is created, takes its place in the layout and keeps its settings, but no page loads and `WebViewClient` is never called. Test a screen built on one on a Mac, an emulator or a device.

## Google Maps

The Google Maps SDK (`com.google.android.gms.maps`, Flutter's `google_maps_flutter` included) loads its map renderer from Google Play services when it starts. apksim has no real Play services and does not ship Google's, so the SDK finds neither Play services nor the Play Store, reports the Play services as missing, and the map view stays empty. With `--play-services sim` the SDK finds the [stand-in](play-services.md), which has no renderer either, so the map is just as empty. apksim has no stand-in for the Maps SDK: it does not draw a placeholder or another provider's tiles. An app that needs a real map runs with Google's droidsim instead: `apksim --engine droidsim app.apk` ([Google's droidsim as the engine](droidsim-engine.md)).

## What apksim says about it

When an app meets one of these limits, apksim says so on stderr instead of leaving a blank screen to explain:

- At launch, one line when the manifest declares something apksim ignores (`android:process`, `isolatedProcess`, `sharedUserId`).
- One line the first time in a run that the app loads a WebView page where there is no WebKit (Linux, a test run, a beamed instance), sends an SMS, starts a `MediaRecorder` with audio, or has the Maps SDK look for Google Play services (a map is shown or initialised). An app that only contains such code gets no line.
- The `gaps` command lists both, and they follow the `[apksim] exit N: ...` line. A native crash also names the functions the library called that apksim does not implement, and a library that makes Linux system calls itself is named as the cause when macOS ends the process for it.

## Key technical constraints

<div class="sim-cards sim-cards--2" markdown>
<div class="sim-card" markdown>
<div class="sim-card-label">Android version</div>
**Single OS version (Android 17 / API 37)**

Apps targeting any `targetSdk` run on Android 17, with `targetSdk`-gated compatibility flags answered per app. Older Android system images (e.g. API 30) are not bundled — use an emulator to test OS-version-specific quirks.
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">TLS</div>
**The JDK's, under Android's names**

An app's TLS is the Mac's Java runtime's, not Android's Conscrypt. The `AndroidOpenSSL` provider, `SSLCertificateSocketFactory`, `SSLSockets` and Android's default host name verifier work over it. No network security config is applied (no certificate pins or custom trust anchors from the manifest), there is no `ChaCha20/Poly1305/NoPadding` cipher name or Encrypted Client Hello, and keying material cannot be exported.
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">Native code</div>
**ABI &amp; 16 KB page alignment on macOS**

Libraries must match the host CPU (`arm64-v8a` on Apple Silicon & arm64 Linux; `x86_64` on x86_64 Linux). On macOS, 4 KB-aligned libraries (pre-NDK r27) fail with a catchable `UnsatisfiedLinkError` if writable `.data`/`.bss` shares a 16 KB page with executable code. Rebuild for 16 KB pages, or use `--skip-library NAME` / experimental `--move-shared-data`.
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">Native graphics &amp; C shim</div>
**JNI class names**

Native code calling the app loader's `loadClass` through `CallObjectMethod` or `CallObjectMethodV` can pass slash-separated names such as `java/lang/String` and array descriptors such as `[B`. Use binary names such as `java.lang.String` with `CallObjectMethodA`. JNI's `FindClass` accepts slash-separated names and array descriptors.

**Partial bionic &amp; native stubs**

`libjnigraphics` (`AndroidBitmap_*`) works (no hardware bitmaps), and so do libandroid's asset calls (`AAssetManager_*`, `AAsset_*`), which read the APK's assets. Native code can draw into a `SurfaceView`, a `TextureView` or an `ImageReader` through `ANativeWindow_fromSurface`, `ANativeWindow_lock` and `ANativeWindow_unlockAndPost`, and allocate and lock `AHardwareBuffer`s; what it draws shows in the window and in `shot` and `record`. Java code can draw into an `ImageReader`'s or a `TextureView`'s Surface with `lockCanvas` or `lockHardwareCanvas` (a software canvas in both), and a virtual display's windows (a `Presentation`, Flutter's platform views) are drawn into the display's Surface rather than shown on the screen. Native EGL and GLES 2 and 3 work, on the same GLES as Java's (ANGLE on Metal on a Mac, Mesa on Linux), offscreen and into those windows; on the Mac only, `AHardwareBuffer`s also import as EGL images. With Robolectric's stand-in EGL (Java EGL outside test runs and `--gles on`), native `glGetString` reports only a labelled ES version. OpenSL ES and AAudio remain unsupported. Java `AudioTrack` plays audio. A native function apksim does not implement logs its name when called and fails as that function does (`NULL`, 0, an error number or -1). `dlopen` returns `NULL` for system libraries apksim has nothing of (Vulkan, AAudio, OpenSL ES, NNAPI, `libmediandk`, `libcamera2ndk`), so an app that probes for one takes its other path. The same holds for functions macOS or Linux has under an Android name but with another behaviour: they fail instead of crashing the app. The line apksim prints as a library loads names them, and `--jvm -Dapksim.nativeFallthrough=true` binds them to the Mac's or Linux's own again (for one release: say what broke in an issue). Signal handlers a native library installs never run.
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">Rendering &amp; test threading</div>
**CPU rasterisation &amp; main-thread tests**

AGSL shaders and layer effects run on Metal compute (with scaled bitmaps cached via native CPU bilinear resampling), while HWUI rasterises on one CPU core (busy full-screen frames can take 6–7 ms); a Metal pipeline for HWUI was measured on replayed frames and not adopted: raster time on effect screens fell to about 1 ms, but the process held 112–132 MB more and its first frame came 36–90 ms later. Instrumented tests run Robolectric-style on the main thread; `Thread.sleep` and `runBlocking` pump the main looper while waiting, and `--realtime-clock` switches from simulated to wall-clock time.
</div>
</div>

## Security &amp; sandboxing

An APK executes native and translated bytecode inside the apksim process. On macOS, `sandbox-exec` confines writes inside your home directory to apksim's state folder, denies them to apksim's own install, Homebrew's prefix, `/usr/local` and `/Applications`, and blocks reads of `~/.ssh`, `~/Documents`, `~/Desktop`, keychains, and browser profiles.

Treat the sandbox as a guardrail for your own builds — not a security boundary for untrusted or hostile APKs. In Linux Docker containers there is no `sandbox-exec`, so pass `docker run --network none` when you want network isolation.
