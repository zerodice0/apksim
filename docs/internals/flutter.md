# Flutter: the spike (2026-12-21) and the plan for running Flutter apps

Agent reference notes. This is the exploration that comes before any of the work: what a Flutter app does in apksim
today, measured on a fixture and five real apps, and how the work splits into tracks that can run in parallel, with
the contract between them. Nothing here is built yet. It takes over track C of the gaps plan (`docs/gaps-plan.md`,
pull request 772) and widens it: debug builds with hot reload, the Linux image and platform views are in scope, and
the renderer is the real one (Impeller on GLES, on ANGLE), not Skia's software rasterizer.

State checked: `origin/main` 4c7b8ef9, macOS 27.2 on an M1 Max, Flutter 3.35.7 (engine 035316565a, Dart 3.9.2) for
the fixture and Flutter 3.50.0 (engine 371f77202a) for the comparison build.

## Result in one paragraph

A release or profile build's Dart VM already runs here: with the loader's EGL refusal turned off locally and the
engine told to use Skia's software rasterizer (a diagnostic only, below), the fixture's `main()` runs, routes change on
a tap and on a link, and the animation screen produces about 120 Dart frames a second off the Java `Choreographer`.
Nothing reaches the screen: every frame stops at `ANativeWindow_fromSurface` (NULL) and `ANativeWindow_lock`. So the
work is the graphics stack (native EGL and GLES on ANGLE, the surface the engine draws into, its composition with
HWUI's frame), not the VM. Release builds with Impeller stop earlier, in EGL setup (issue 845). Debug builds stop in
the Dart VM's first code allocation: an anonymous read-write-execute `mmap` that macOS refuses. Both platform-view
modes (Hybrid Composition and Texture Layer) hang the main thread in `ImageReader`. Flutter 3.50 behaves the same as
3.35 at every point.

## The fixture

`testapks/flutterapp` (package `dev.apksim.flutterapp`; `build.sh` builds the six APKs: arm64-v8a and x86_64, each
release, profile and debug; `FLUTTER=path/to/flutter testapks/flutterapp/build.sh`; the APKs are not committed, each
is 16-73 MB). Screens are routes, opened from the home list or by `flutterfixture://open/<route>` (FlutterActivity's
deep linking: the link's path is the route):

| Route | What it checks |
|---|---|
| `/` | first frame, a list of the other screens (a tap test: the second row opens `/text`) |
| `/list` | `ListView.builder`, 1,000 rows of 64 dp: scrolling |
| `/text` | an autofocused `TextField` that echoes; logs `fixture: text "..."` per change: the IME path |
| `/animation` | a repeating `RotationTransition` and an indeterminate `LinearProgressIndicator`: frames off vsync |
| `/timed` | a five-second `AnimationController` (not in the home list); logs `fixture: timed done dart=N ms wall=N ms`: Dart's clock against the wall's |
| `/hybrid` | an Android view in `PlatformViewLink` + `initExpensiveAndroidView` (Hybrid Composition) |
| `/texture` | the same view in `AndroidView` (Texture Layer composition) |
| `/virtual` | `AndroidView` around the view and a GONE `SurfaceView`, which Texture Layer composition cannot draw: Flutter puts it on a virtual display |
| `/webview` | `webview_flutter`'s `WebViewWidget` as the plugin composes it by default (Texture Layer Hybrid Composition), a page from `loadHtmlString` with a JavaScript channel (webview.md "Flutter's webview_flutter") |
| `/webview-hc` | the same with `displayWithHybridComposition: true` |

The Android view (`TwoHalvesFactory` in `MainActivity.kt`) draws its top half red and its bottom half green, as
issue 899's repro does, so a screenshot shows where it was composed, and logs each touch it gets
(`fixture: native touch DOWN x,y`, in its own pixels). The Dart side logs `fixture: main() mode=...`,
`fixture: route NAME` and `fixture: frame N` (frames 1-3, then every 120th), so a headless run tells how far the engine
got without a screenshot.

**The diagnostic profile build.** `android/app/src/profile/AndroidManifest.xml` alone sets
`io.flutter.embedding.android.EnableImpeller=false` (the application's meta-data: FlutterLoader does not read the
activity's) and `dev.apksim.flutterapp.SoftwareRendering=true`, which `MainActivity.getFlutterShellArgs` turns into
`--enable-software-rendering` (the engine reads that switch only from the intent's extras; Flutter 3.35 and 3.50 have
no manifest key for it). Skia's software path draws with `ANativeWindow_lock`/`unlockAndPost` and needs no EGL
calls, so it separates the VM's problems from the renderer's. It is not a product path: nothing in the runtime may
choose it for an app, and release and debug builds of the fixture use Impeller as an app would.

**The local refusal bypass** (no longer needed: track A removed the refusal). `elf_load` refused `libflutter.so` because
it needs `libEGL.so` (issue 845). To see what came after, the spike ran with this one-line change, not committed:

```diff
-    if (!strcmp(base_name, "libflutter.so") && !strcmp(dep, "libEGL.so")) {
+    if (!strcmp(base_name, "libflutter.so") && !strcmp(dep, "libEGL.so") && !getenv("APKSIM_SPIKE_FLUTTER_EGL")) {
```

then `scripts/build-native.sh` and runs with `APKSIM_SPIKE_FLUTTER_EGL=1` in the environment. Track A deletes the
refusal for good once native EGL exists.

## Observed

Every run: `APKSIM_STANDBY=0 APKSIM_LOGCAT=1 ./apksim --no-defaults --headless --timeout 20 --fresh APK`, one at a
time, the bypass only where it says so; `--control PORT` and `scripts/drive.py` for the driven runs.

| Build | Without the bypass | With the bypass |
|---|---|---|
| fixture release arm64, 3.35 and 3.50 | exit 10: the loader's "needs native EGL" line, then FlutterLoader's `Could not find 'libflutter.so'. Looked for: [armeabi-v7a], but only found: [arm64-v8a]` | exit 134: `dlopen("libvulkan.so")` fails, `eglGetDisplay`, `eglInitialize`, `eglGetError` are missing, Impeller logs "Could not create context with invalid EGL display", SIGSEGV in `libflutter.so` (address 0x18) during `FlutterJNI.attachToNative`, before Dart runs |
| fixture release x86_64 | exit 10: `Looked for: [armeabi-v7a], but only found: [x86_64]` (the Mac runs arm64 libraries only) | not run |
| fixture profile arm64 + software flags, 3.35 and 3.50 | exit 10 as release | runs until the timeout (exit 124): `main()`, route `/`, frames 1-3; `ANativeWindow_fromSurface` and `ANativeWindow_lock` "unsupported" on the first frame; the window shows the launch theme only |
| fixture debug arm64 | exit 10 as release | exit 134: `virtual_memory_posix.cc: 89: error: mmap failed: 13 (Permission denied)` while the VM isolate starts, after `kernel_blob.bin`, `vm_snapshot_data` and `isolate_snapshot_data` were extracted; Dart never runs |
| corpus: localsend, trudido, tu-expense, sossoldi (arm64 only, Dart 3.9.2 to 3.13.0, no EnableImpeller key) | exit 10, same lines, `--gles on` changes nothing | exit 134, the release fixture's crash (each its own offset in its own engine) |
| the owner's app (private notes) | exit 10 | exit 134, the release fixture's crash |

Driven runs of the profile build with the bypass (`--control`):
- **Input works.** `tap 200 300` on the home list opened `/text` (`fixture: route /text`, then the autofocused field
  logged `fixture: text ""`). Touch goes through `FlutterView.onTouchEvent` to the engine as on a device.
- **Links work.** `open flutterfixture://open/animation` reached `MainActivity.onNewIntent` and pushed the route.
- **Vsync works, through Java.** On `/animation` the Dart side counted frame 360 about 3 s after the route opened:
  the engine's `VsyncWaiter` falls back to `Choreographer.postFrameCallback` (`AChoreographer_*` are looked up with
  `dlsym` and are missing). Each run logged `Reported frame time is older than the last one; clamping` (the shim's
  `CLOCK_MONOTONIC` was not the clock `System.nanoTime` reads; fixed, "vsync clock" below).
- **apksim's own counters see nothing**: `frames` answers "no frames" and `fps` 0.3: HWUI draws only the
  `FlutterSurfaceView`'s hole. `nodes` is empty (Flutter's accessibility bridge sends nothing until accessibility is
  on).
- **Platform views hang the main thread** (exit 11, `--anr-timeout 5`), each a second after its view was created
  (`platform view 0 created` logged):
  - Hybrid Composition: `PlatformViewsController.onEndFrame` → `FlutterView.acquireLatestImageViewFrame` →
    `FlutterImageView.acquireLatestImage` → `ImageReader.nativeImageSetup` (Robolectric's) never returns.
  - Texture Layer: `FlutterRenderer$ImageReaderSurfaceProducer` hears `onImageAvailable` and its
    `acquireLatestImage` keeps allocating `Image`s on the main thread.
  Both are `ImageReader` consumers of a surface nothing produces into: on API 29 and up Flutter's `SurfaceProducer`
  is an `ImageReader`, not a `SurfaceTexture`.
- The engine's Dart VM service listened on `http://127.0.0.1:PORT/...` on the Mac's own loopback (profile build):
  no port forward is needed for tools to reach it.
- Skia's font manager found none of `/system/etc/fonts.xml`, `system_fonts.xml`, `fallback_fonts.xml`; text was not
  visible to check.

**The ABI in the message is wrong, the cause is not the ABI.** `Looked for: [armeabi-v7a]` is ReLinker's (bundled in
FlutterLoader) wording after `System.loadLibrary` failed; the ABI list it prints is `Build.SUPPORTED_ABIS`, which is
Robolectric's `build.prop` (`ro.product.cpu.abilist=armeabi-v7a`). apksim sets the device's ABI only for `adb shell
getprop` (`AdbShell`, `HostOs.apkAbi()`). The corpus's first Linux run (2026-12-19, corpus.md) failed with the same
line for the same reason: the EGL refusal is in `elfloader.c`, which both hosts build.

### Missing imports

`scripts/so-imports.py` lists every import an APK's libraries do not provide themselves; the missing ones are those
the loader does not answer either (`so-imports.py`'s `missing()` with `answered()`, or `corpus.py --imports-only`).
For `libflutter.so` they are the same in every build and every app checked, Mac and Linux:

| Group | Count | Names |
|---|---|---|
| EGL | 19 | `eglChooseConfig`, `eglCreateContext`, `eglCreateImageKHR`, `eglCreatePbufferSurface`, `eglCreateWindowSurface`, `eglDestroyContext`, `eglDestroyImageKHR`, `eglDestroySurface`, `eglGetCurrentDisplay`, `eglGetCurrentSurface`, `eglGetDisplay`, `eglGetError`, `eglGetProcAddress`, `eglInitialize`, `eglMakeCurrent`, `eglQueryString`, `eglQuerySurface`, `eglSwapBuffers`, `eglTerminate` |
| GLES 2 | 105 | the GLES 2.0 core plus `glEGLImageTargetTexture2DOES` |
| ANativeWindow | 7 | `fromSurface`, `getFormat`, `getHeight`, `getWidth`, `lock`, `release`, `unlockAndPost` |
| Mac only | 3-4 | `inotify_init1`, `inotify_add_watch`, `inotify_rm_watch` (Dart's `FileSystemEntity.watch`); `__poll_chk` in Dart 3.11 and later |

Besides the imports, the engine looks up with `dlsym` (all missing today, and it copes with each): `AChoreographer_*`,
`AHardwareBuffer_*` (`allocate`, `describe`, `fromHardwareBuffer`, `lock`, `acquire`, `release`, ...),
`ASurfaceControl_*` and `ASurfaceTransaction_*`, `ANativeWindow_acquire`; and through `eglGetProcAddress` the
extensions Impeller uses for `AHardwareBuffer` images. Other libraries: tu-expense's llama.cpp needs `vk*` and
`sched_getcpu`; the owner's app's CameraX libraries need five `ANativeWindow_*` each (`setBuffersGeometry` among them).

## Not checked, and what is only a hypothesis

- **The Impeller GLES path past EGL.** Whether Impeller's GLES backend accepts ANGLE's ES 3.0 on Metal (its
  capability checks, shader compiles, `EGL_KHR_*` it requires) is unknown until track A binds the names. droidsim
  drawing HWUI through SkiaGL on ANGLE on Metal (gaps plan) says ANGLE is enough for Skia's GL backend, not for
  Impeller's.
- **Debug JIT, the cause.** Dart's `kShouldWriteProtectCodeByDefault` is true only where the VM itself runs on macOS
  or iOS (`runtime/vm/code_patcher.cc`), so on Android code pages are mapped read-write-execute at once
  (`VirtualMemory::AllocateAligned` in `virtual_memory_posix.cc`, prot `PROT_READ|PROT_WRITE|PROT_EXEC`). The shim's
  `s_mmap` turns macOS's refusal into EACCES on purpose (libffi's fallback test) and Dart's `Map` treats anything but
  ENOMEM as fatal. Flutter's engine refuses `--write-protect-code`
  in `--dart-flags` (an allow-list in `switches.cc`), so the app cannot ask for the mprotect path. Not tried: any fix.
- **Debug JIT on Linux.** glibc grants anonymous read-write-execute memory, so a debug build on the Linux image may
  start where the Mac's stops. Not run (Colima was off; the image was not built in this spike).
- **Hot reload.** `flutter attach` finds a device's VM service through `adb logcat` and forwards a port; apksim's
  `--adb` device has both (adb.md), and the service is on the Mac's loopback already. Untested: it needs a debug build
  that runs.
- **The x86_64 builds on Linux x86_64.** The missing imports are the same; not run.
- Text: with the font list mapped but no `ANDROID_ROOT` in the environment, Skia's font manager (Impeller and the
  software build alike) opened `fonts.xml` and no font, and all text laid out to width 0 (storage-and-device.md,
  `DevicePaths`). `nativeSystemFonts` now sets `ANDROID_ROOT=/system`: the profile fixture's `TextPainter` 'Hello' at
  20 px is 46.0 wide and 23.0 high, and `Paragraph` has glyph boxes. Not seen: the glyphs on screen (they need B).
- `--gles on` and the Java EGL (`ShadowSimEGL14`) were not tried as a backing for native EGL: they are a different
  binding of the same ANGLE, and track A decides whether to share it.

## Tracks

Five tracks, each owning its files. Where two tracks meet, the contract below is the interface; a track that needs the
other side before it lands writes against the contract with a stand-in of its own and does not edit the other track's
files. Common to every track: native names go in `scripts/native-census.tsv` (each track sets its own rows, then
`scripts/native-census.py --update`; after a rebase, regenerate `native_census.h` rather than merging it), a new
launcher option gets a row in `scripts/launch-options.tsv`, and code that runs for every app references only JDK and
framework types (AGENTS.md).

```mermaid
flowchart LR
  A[A: EGL/GLES on ANGLE] --> F[first Impeller frame on screen]
  B[B: surfaces, ANativeWindow, compose, vsync] --> F
  C1[C: Dart guest, release] --> F
  B --> E[E: platform views]
  A --> E
  C1 --> C2[C: debug JIT, hot reload]
  F --> D[D: Linux image legs]
```

### A. Native EGL and GLES on ANGLE (the Impeller GLES path)

- **Owns:** a new `native/egl_angle.c` (and its Linux counterpart over Mesa's libEGL), the EGL/GLES rows of the
  census, the removal of the `libflutter.so`/`libEGL.so` refusal in `elfloader.c` (only those lines), `dev.apksim.gl`
  where it shares the ANGLE loading.
- **Provides:** `libEGL.so` and `libGLESv2.so` names answered for ELF code: `eglGetDisplay(EGL_DEFAULT_DISPLAY)` is
  ANGLE's Metal display (as `ShadowSimEGL14` already asks for, for the reasons in rendering.md "GLES"); configs that
  report `EGL_WINDOW_BIT` and the ES 2/3 bits; `eglCreateWindowSurface(dpy, cfg, ANativeWindow*, attrs)` for a window
  from track B; `eglSwapBuffers` that hands the drawn buffer to B; `eglGetProcAddress` for the extensions Impeller
  asks for (`EGL_ANDROID_get_native_client_buffer`, `EGL_KHR_image_base`, `EGL_ANDROID_image_native_buffer`) mapped
  to ANGLE's IOSurface client buffers; `eglPresentationTimeANDROID` accepted. The `Gl.call` lock rules of
  rendering.md apply to the shared display.
- **Receives from B:** the window contract (below): a window's size and format, and a queue of buffers that are
  IOSurfaces on the Mac.
- **First failing fixture:** a `loader-fixture` case `eglWindow` (C, through the NDK headers): default display,
  initialize, an ES 3 window config, a window surface over a window B's stand-in hands out (until B lands: a pbuffer
  of the same size), clear to green, swap, read back the buffer: green. Today: `eglGetDisplay` is a stub (0).
  Then the fixture's release build with `--headless` reaching `fixture: frame 1` without a crash.
- **Done when:** the fixture's release build (arm64, Impeller, no bypass) shows its home screen in `shot`, and the
  `/animation` route holds 120 fps in `fps` with the window open; `GlesTest` still passes; a census check passes.
- **Depends on:** nothing to start; B for the window surface (the stand-in above until then).
- **Estimate:** 2 weeks.
- **State (2026-12-21):** `native/egl_angle.c` (EGL, by hand) and `native/gles_procs.c` (GLES, generated by
  `scripts/gen-gles-procs.py` from the NDK's headers) answer every census name of libGLESv2/v3 (461) and 56 of libEGL's
  73, both hosts; `eglGetProcAddress` also answers `gl2ext.h`'s functions (494) and `eglGetPlatformDisplayEXT`. `elf_load`
  refuses `libflutter.so` only when no GLES library loads (then every EGL call would fail and Impeller crash, issue 845).
  Alone, the fixture's release build (arm64, Impeller, no bypass) logs "Using the Impeller rendering backend (OpenGLES)",
  `main()`, route `/` and frames 1-3 and stops at the window (`ANativeWindow_fromSurface` is B's). Merged locally with B
  (3ca5b607) and C (2e6ea381), not pushed: `shot` shows the home screen's Scaffold and `/animation`'s rotating square,
  progress bar and back arrow drawn by Impeller, and with `--window background` `wshot` shows them in the Mac window; the
  SurfaceView's window queued about 160 frames a second on `/animation` (808 in 5 s, `video`'s `nativewindows` count;
  `fps` counts HWUI's frames only, and pacing to 120 is B's vsync). No text is drawn, with Impeller and with the Skia
  software profile build alike, so not an EGL matter (C's fonts, or the engine's font manager: not traced).
  `GlesTest.nativeEglDrawsIntoAWindow` (`loaderfixture.c` `eglWindow`) failed before with "eglGetDisplay: no display";
  alone it passes as "ok pbuffer"; with B (e8be05cd) it takes the window path and reads the ImageReader's frame (blue
  top quarter, green below).
  - *Shared with Java.* `dev.apksim.gl.Gl` no longer loads the library itself: `Native.open` asks egl_angle.c to load it
    (the same search as before: `-Dapksim.gles.dir`/`$APKSIM_GLES_DIR`, `work/runtime/gles`, the SDK's emulator, Mesa on
    Linux; the first caller's choice stays, and native code that loads first does not see `-Dapksim.gles.dir`), and
    `Native.proc` gives the native functions an app's code gets, so Java and native code have one library, one display
    (ANGLE's Metal one: native `eglGetDisplay(EGL_DEFAULT_DISPLAY)` asks for it as `ShadowSimEGL14` does) and one lock.
    rendering.md "GLES"'s lock moved into native code with its exceptions (`glFinish`, `glClientWaitSync`, and
    `eglClientWaitSync` too, flush under the lock, wait without it); `scripts/check-gles-race.sh` passes (0 of 150).
    The GL functions do nothing before the library is loaded (an app that only calls `glGetError` does not map ANGLE);
    `eglTerminate` keeps the shared display.
  - *Window surfaces*, over B's `native/nativewindow.h`. `eglCreateWindowSurface` takes a window `apksim_window_is`
    knows, of a nonzero size, and holds a reference to it while the surface lives. The surface is a pbuffer of the
    window's size whose handle is the EGLSurface (so `eglMakeCurrent` and the queries are the library's).
    `eglSwapBuffers` dequeues a buffer, copies the pbuffer into it in a private context that shares the app's, waits for
    a fence outside the lock, and queues it with `eglPresentationTimeANDROID`'s time (`APKSIM_TIMESTAMP_AUTO` without
    one). The copy flips the picture: ANGLE puts GL's row 0 in an IOSurface's row 0, and a window buffer's row 0 is the
    top. On the Mac every buffer is a BGRA IOSurface (B's contract), which takes a blit into a framebuffer of it. A
    multisampled config (Impeller asks for 4 samples) is resolved first with a blit of the same rectangle: a flipped
    blit from a multisampled framebuffer is `GL_INVALID_OPERATION`, which queued empty buffers until a copy with a GL
    error was made to fail the swap. A dequeued buffer of another size or format drops what was made for the old ones;
    a buffer of another size than the pbuffer is scaled into (Flutter makes a new surface when its view is resized).
    `-ENODEV` from the window is `EGL_BAD_NATIVE_WINDOW`. Windows are reference-counted, so a swap on one thread and a
    destroy on another do not free one in use. One GPU copy per frame (0.2-0.6 ms a swap at 64x48 with the wait, not
    measured at phone size); the thread that swaps waits for the GPU there, where a device hands the compositor a fence.
    On Linux the copy is a `glReadPixels` into the buffer's memory, flipped (first run on the Mac with ANGLE,
    `-DEGL_ANGLE_MEMORY_BUFFERS`; in the image since track D, "D" below). Where `nativewindow.c` is not linked in, weak
    stand-ins in egl_angle.c answer no window. The surface sets the window's format from its config (`apksim_window_set_format`: RGBA_8888 with alpha,
    RGBX_8888 without, RGB_565), as a device's EGL does, leaving a size the app set. A multisampled config is resolved
    into a texture of its own colour format (a blit between formats is an error). `-EBUSY` from dequeue (no buffer free
    in 100 ms) drops that frame and its presentation time, says so once on stderr, and the swap succeeds. A swap's copy
    and an `eglDestroyContext` on another thread that drops the copy contexts are serialised per window.
  - *ELF callers' stack arguments.* The GLES wrappers are Apple functions; ELF code calls them per AAPCS64, which gives
    each stack argument an 8-byte slot and need not extend 8- and 16-bit ones, while Java's FFM downcalls use Apple's
    ABI. So 74 functions (`glBlitFramebuffer`'s `mask` and `filter`, `glTexSubImage3D`, `glColorMask`, every
    `transpose` ...) have an adapter `e_` for ELF code (the tables `gles_lookup` and `gles_ext_proc`, and
    `eglGetProcAddress`) that takes those as 64- or 32-bit values and calls the plain `w_`, which Java gets
    (`gles_host_proc`). `GlesTest.nativeGlStackArgumentsArrive` (`loaderfixture.c` `glStackArgs`: a `GL_LINEAR`
    blit, `glTexSubImage3D`, `glColorMask`) failed with `GL_INVALID_ENUM` without the adapters;
    `javaGlStackArgumentsArrive` makes the same calls from Java. Of the other shims' and host-same functions, none has
    an argument on the stack. Narrow ones: `c16rtomb` takes a 32-bit value and cuts it to 16 bits, as the adapters do
    (with a `uint16_t` parameter the Mac's compiler passed an ELF caller's upper bits on, and `loaderfixture`'s
    `multibyte` check's `'A'` with them set came back as a 3-byte sequence, `f0 81 81`, with no error); `htons`/`ntohs`
    (host-same) are a `rev16`, whose low half depends on the
    low half alone; `mode_t` is 16 bits on macOS but 32 on Android, and a mode fits in 16 (`mkdirat`, `fchmodat`, and
    host-same `chmod`, `fchmod`, `mkdir`, `mkfifo`, `umask`, `creat`: the kernel reads the low 16 bits).
  - *ANGLE's Metal display corrected.* A pbuffer there has its storage, but `eglQuerySurface` says 0x0 and a context's
    first `GL_VIEWPORT` is 0x0 (a 64x48 one cleared green reads back green at (63,47)). egl_angle.c remembers the
    sizes of the pbuffers it made and answers them where the library says 0, and sets the viewport and scissor box at a
    context's first make-current where the library left them 0x0. Calling the library's own
    `eglGetDisplay(EGL_DEFAULT_DISPLAY)` before `eglInitialize` gives the platform display the default backend's
    attributes (desktop OpenGL through CGL), so egl_angle.c never does.
  - *Not done.* Display extensions are the library's: ANGLE's Metal display has `EGL_KHR_image_base`, not
    `EGL_ANDROID_get_native_client_buffer`/`EGL_ANDROID_image_native_buffer` (made here: below). EGL's stream, `eglLockSurfaceKHR`, `eglSetDamageRegionKHR` and the NV time functions are
    missing (ANGLE lacks them). ANGLE's Metal contexts lack `GL_OES_EGL_image_external(_essl3)`, which Impeller's
    `TiledTextureFillExternal` pipeline and imported images need: where the library lacks it, gles_procs.c emulates it
    with 2D textures (a shader's `#extension` line dropped and `samplerExternalOES` made `sampler2D`,
    `GL_TEXTURE_EXTERNAL_OES` and its binding query made 2D's, the names added to the extension strings); a unit with a
    2D and an external texture bound at once sees only the last. A texture first bound as external gets the extension's
    defaults (linear filtering, edge clamping), and `GL_REQUIRED_TEXTURE_IMAGE_UNITS_OES` answers 1 from
    `glGetTexParameter*`. `GlesTest.externalTexturesCompileAndSample` (failed before: not in `GL_EXTENSIONS`; then the
    defaults) compiles ESSL 1 and 3 external shaders and checks the defaults; it samples only where a GL texture's
    EGLImage can be made, which here it cannot, so the sampling is the next test's. Impeller's pipeline now compiles. ANGLE's Metal display cannot make an EGLImage of a GL texture (`EGL_GL_TEXTURE_2D_KHR`).
  - *Hardware buffers as images* (E's texture import). `eglGetNativeClientBufferANDROID` gives the buffer itself, and an
    `EGL_NATIVE_BUFFER_ANDROID` image is the library's `EGL_METAL_TEXTURE_ANGLE` image of a Metal texture made over the
    buffer's IOSurface (B's `apksim_hardware_buffer_describe`) on ANGLE's own Metal device (`eglQueryDisplayAttribEXT`,
    `eglQueryDeviceAttribEXT`); Metal is reached through the Objective-C runtime and loaded at the first such image,
    so no process maps it otherwise. The display names `EGL_ANDROID_get_native_client_buffer` and
    `EGL_ANDROID_image_native_buffer` only when this can work (the library has `EGL_ANGLE_metal_texture_client_buffer`
    and B's function is linked, not the weak stand-in). `GlesTest.hardwareBufferImportsAsAnExternalTexture` fills a
    buffer red on the CPU and samples it through an external texture whose filters it never set (black before the
    defaults); it runs on the Mac only: the Linux image has hardware buffers since track D, but no import of them. All of `GlesTest` (9) passes, the
    window test over B's ImageReader. Linux: refused (Mesa would need a dma-buf). GL and EGL
    callbacks the library calls synchronously (`glDebugMessageCallback`, blob cache) run under the lock: one that calls GL
    would deadlock (Impeller's only log). Linux: run in the image by track D ("D" below).

### B. Surfaces: `ANativeWindow_*`, SurfaceView, TextureView and ImageReader composition, vsync, input (issues 899, 900)

- **Owns:** a new `native/nativewindow.c` (asked in `bionic_lookup` ahead of the platform's names, as issue 899's local
  build did), a new `dev.apksim.surface` package (a registry of producer buffers per `Surface`), the changes to
  `ShadowSimSurfaceView`, `ShadowSimTextureView`, `ShadowSimSurface`, `VideoSurfaces`, `ShadowSimImageReader`, the
  window's composition in `simwindow.m`, and the capture side (`shot`, `wshot`, `record`, `FrameStream`).
- **Provides (the window contract, C, used by A and by any NDK code):**
  - `ANativeWindow *` is a struct of ours holding a global reference to the `Surface`, its consumer (SurfaceView,
    TextureView, ImageReader, MediaCodec or nothing), size, format, and a queue of 2-3 buffers.
  - `apksim_window_dequeue(win, &buf)` / `apksim_window_queue(win, buf, timestamp_ns)` / `apksim_window_cancel`: a
    buffer is an `IOSurfaceRef` on the Mac (width, height, BGRA or RGBA 8888, stride) and a plain memory block on
    Linux. A's `eglSwapBuffers` queues; `ANativeWindow_lock` dequeues and maps; `unlockAndPost` queues.
  - `ANativeWindow_fromSurface`, `release`, `acquire`, `getWidth/Height/Format`, `setBuffersGeometry`, `lock`,
    `unlockAndPost`, and for `dlsym` `AHardwareBuffer_*` over the same buffers.
- **Provides (Java):** a `Surface` from a SurfaceView, TextureView, `SurfaceTexture` or `ImageReader` is registered with
  its consumer; a queued buffer reaches its consumer: a SurfaceView's composes into the window (the proposal below), a
  TextureView's becomes the picture `VideoSurfaces` gives the view, an ImageReader's becomes the next `Image` (its
  `getHardwareBuffer()` a stand-in `Bitmap.wrapHardwareBuffer` can draw).
- **Vsync:** the Choreographer's frame time and the shim's `CLOCK_MONOTONIC` agree (the clamping lines above), and
  nothing but Host's loop moves the clock (AGENTS.md). `AChoreographer_*` may stay missing: the engine's Java path
  works.
- **Input:** reaches the engine (above), and typed text reaches Flutter's `TextInputPlugin` over an `InputConnection`
  ("vsync clock and text input" below); `nodes` shows Flutter's accessibility bridge once `screenreader on` is set.
- **First failing fixtures:** issue 899's two-halves app as a `loader-fixture` case (red and green halves in a headless
  `shot`, again after the surface is recreated); issue 900's TextureView app (EGL with A, or the stand-in pbuffer
  until then); and the Flutter fixture's diagnostic profile build, which draws through `ANativeWindow_lock` and needs
  no EGL: its home screen in `shot` is B's end-to-end check, independent of A.
- **Done when:** the three fixtures above pass, `scripts/observer-gate.py` still passes (an observer must not change
  what it observes), the test app's `bench.py` and `fps` are unchanged, and `record` shows a SurfaceView's frames.
- **Depends on:** nothing to start. A and E use its contract.
- **Estimate:** 2-3 weeks.

### C. The Dart VM as a guest: release AOT, then debug JIT and hot reload

- **Owns:** `bionic.c`'s `s_mmap`/`s_mprotect` and anything new for JIT memory, a new `native/bionic_inotify.c` (Mac:
  kqueue `EVFILT_VNODE`; Linux has glibc's), `__poll_chk`, the device files the engine reads (`DevicePaths`/`SysFiles`:
  `/system/etc/fonts.xml` and the fonts it names, from the runtime's own fonts), `Build.SUPPORTED_ABIS` from the
  framework's `ro.product.cpu.abilist*` (the misleading message above; `HostOs.apkAbi()`), and the Flutter rows of
  corpus.md.
- **Provides:** a release or profile engine that runs with nothing missing but A's and B's names; a debug engine whose
  VM starts; `flutter attach` against an apksim instance.
- **Receives:** nothing from A or B for the release half (the diagnostic profile build runs without them).
- **Debug JIT, the options to try in order:** (1) `s_mmap` maps an anonymous read-write-execute request `MAP_JIT`
  (the JVM has the entitlement for its own JIT) and the threads that touch it switch with
  `pthread_jit_write_protect_np`: a write fault on a JIT page in execute mode switches the faulting thread to write,
  and an execute fault switches it back (a signal per switch; Dart writes code in bursts, so few); (2) set
  `FLAG_write_protect_code` in the loaded engine before `Dart_Initialize` (find the flag through the Dart flag table
  by name), which takes Dart's own mprotect path; (3) both on Linux are unnecessary if the Linux image runs it as is
  (the hypothesis above). Each with a `loader-fixture` case first.
- **First failing fixtures:** `loader-fixture` `jitRwx`: an anonymous mapping with Linux's `PROT_READ|PROT_WRITE|
  PROT_EXEC` and `MAP_PRIVATE|MAP_ANONYMOUS`, write `mov w0, #42; ret`, call it, expect 42, then rewrite it to 43 on
  another thread and call it from the first (today: EACCES); `inotify` (a watched folder, a file created in it, one
  `IN_CREATE` read; today: missing); the fixture's debug build reaching `fixture: main() mode=debug`.
- **Done when:** the fixture's debug build runs `/animation`, and `flutter attach --debug-url` (or through `--adb`)
  hot-reloads a changed string in `main.dart` into a running instance; the release fixture logs no missing import
  but A's and B's.
- **Depends on:** nothing for release and JIT; hot reload needs a debug build that draws (A and B) to be useful.
- **Estimate:** release half 3-4 days; debug JIT 1-2 weeks; hot reload 3-5 days after.
- **Status, release half (2026-12-21): done.** `inotify_*` (`native/bionic_inotify.c`), `__poll_chk` with `ppoll` and
  the rest of its family (native.md), `/system/etc/fonts.xml` and `/system/fonts` (storage-and-device.md, `DevicePaths`),
  and the ABIs (`DeviceIdentity.abis`: `Build.SUPPORTED_ABIS`, `CPU_ABI` and `ro.product.cpu.abi*` are `HostOs.apkAbi()`
  alone; mac-window.md). The fixture's builds and the corpus's four Flutter apps now lack only A's and B's names in
  `libflutter.so` (131: 19 EGL, 105 GLES, 7 `ANativeWindow_*`; corpus.md). Without the local bypass the release
  fixture's error is the loader's EGL refusal itself, no longer FlutterLoader's `Looked for: [armeabi-v7a]`. Checked:
  `NativeLoaderTest.inotifyReportsAFoldersChanges` and `systemFontListAndFontsAreThere` (fails with
  `APKSIM_DEVICE_PATHS=0`), `DeviceIdentityTest.theAbisAreA64BitDevicesOfTheHostsArchitecture`, the profile fixture with the bypass to
  frame 3 as before. The Linux image was checked later: its test run is under the TLS status below.
  Not checked: text on screen (it needs B).
- **Status, TLS (2026-12-21): works.** Dart's `dart:io` TLS failed with `TlsException: Failed to find root cert cache`
  (the fixture, a large Flutter app and the corpus's apps): the engine looks for root certificates at
  `/apex/com.android.conscrypt/cacerts` and `/system/etc/security/cacerts`, which a Mac and the image lack. Both paths now
  show `work/runtime/cacerts`, the JDK's trust store in Android's `HASH.N` layout (storage-and-device.md, next to the
  fonts), and a second fault behind it is fixed: BoringSSL's `errno = 0` made a nonblocking read's `EAGAIN` read as 0
  (native.md "errno after the code's own assignment"). The profile fixture with a local `main.dart` that fetches
  `https://example.com` got `200` over `HttpClient`, connected with `SecureSocket`, refused a self-signed loopback server
  with `HandshakeException`, in 5 of 5 runs after the second fix (before: `TlsException`, then `Read failed`).
  Linux (arm64 image, built 2026-12-21): `work/runtime/cacerts` held 143 certificates, `NativeLoaderTest` and
  `DeviceIdentityTest` ran 87 tests (73 passed, 14 skipped, 0 failed) and the corpus's four Flutter apps were `ok`.
  Not checked: Dart's TLS end to end on Linux, and the large app's own network stack (Cronet's Java-side certificate
  checks are separate).
- **Status, debug JIT (2026-12-21): the VM starts and runs.** `native/bionic_jit.c` (native.md): option (1), MAP_JIT
  with `pthread_jit_write_protect_np` switched on faults, was tried in a standalone program and left (a switch back to
  execute made inside the handler did not last past it, and a thread HotSpot also runs would have its own switching
  broken); option (2), the engine's `FLAG_write_protect_code`, was not needed. Instead an RWX page takes turns between
  read-write and read-execute for the whole process, one fault a turn, which also answers the `jitRwx` fixture as it
  is written. With the local bypass and the profile build's two diagnostic manifest entries copied into a debug build
  (Impeller needs A's EGL first; the release and debug builds as committed still stop in EGL setup), the fixture's debug
  build logs `fixture: main() mode=debug`, its routes, and on `/animation` 480 frames in 4 s.
- **Status, hot reload (2026-12-21): works with `--adb`, with or without `--debug-url`.** `./apksim --adb PORT ...`,
  `adb connect localhost:PORT`, then in `testapks/flutterapp`: `flutter attach -d localhost:PORT`. The tool reads the VM
  service address the engine logs (`The Dart VM service is listening on ...`) from `adb logcat -s flutter`: native log
  lines reach the ring `adb logcat` reads (native.md `nativelog.c`), so no `--debug-url` is needed (it still works).
  It forwards a port through apksim's adb, makes its DevFS in the app's code cache folder and syncs; `r` on its input
  reloads: `Reloaded 1 of 733 libraries in 404ms`, and a string changed in `main.dart` (the `fixture: route` line) is
  the one the running instance logs for the next route. With and without DDS. Checked: the debug-sw build with
  `APKSIM_SPIKE_FLUTTER_EGL=1`, `flutter attach` without `--debug-url` connected, a changed string showed in `adb
  logcat -s flutter` after `open flutterfixture://open/list`; `observer-gate.py` and `adb-check.py` pass. The Linux
  image's shim puts its native log lines in the same ring since track D; `flutter attach` against the image is not
  tried. Seen once and not apksim's: SIGUSR1 to the `flutter` tool (its documented hot reload signal) ended its
  frontend server here; feed `r` through its stdin instead (a fifo).
- **Hot reload in a large Flutter app (2026-12-22).** A debug build of a flavored app (3,963 Dart libraries, Impeller
  on GLES, Flutter 3.50.0, built from a copy of its source) ran with `--adb`; `flutter attach -d localhost:PORT
  --app-id PACKAGE` found the VM service from `adb logcat` and synced in 15 s. A changed `Text` string in a widget on
  its first screen showed on the next screenshot after `r`: `Reloaded 1 of 3963 libraries in 753ms (compile: 48 ms,
  reload: 335 ms, reassemble: 144 ms)`. `R` (hot restart) restarted it in 2.3 s, but as the app with no flavor:
  `flutter attach` has no `--flavor` and refuses `--dart-define=FLUTTER_APP_FLAVOR=...`, and `appFlavor` is a
  `const` from that define, so every library the attach's compiler builds sees it null: all of them on a hot
  restart, and on a hot reload the changed ones (the reloaded widget above did not read it). That is the tool's
  doing, so a device should behave the same (not checked on one). An app whose `pubspec.yaml` names a
  `default-flavor` gets that flavor from `flutter attach` too, as from `flutter run`. Flutter 3.50.0's debug engine
  imports `__pread64_chk` (and the NDK declares `__pwrite64_chk` beside it): the Mac shim now answers both with the
  `__pread_chk` and `__pwrite_chk` checks, and Linux's `__pwrite64_chk` (glibc's own `__pread64_chk` takes bionic's
  arguments; `off64_t` is `off_t` on both hosts; native.md), `loaderfixture.c` `bionicExtras`; the reload above did
  not call it.

### D. The Linux image, headless (x86_64 and arm64)

- **Owns:** `native/linux/` and `bionic_linux.c` changes the tracks above need there, the `ci-smoke.sh` leg for the
  fixture (`SMOKE_PARTS`), the image's Flutter SDK-free use of committed or downloaded fixture APKs, corpus.md's Linux
  rows.
- **Provides:** the fixture's release build, both ABIs, to a first frame in the image; the corpus's Flutter apps in the
  weekly launch run.
- **Receives:** A's EGL on Mesa (surfaceless, pbuffers; the window buffer is memory, so each swap reads back:
  acceptable headless, measure it), B's contract with memory buffers, C's ABI fix.
- **First failing fixture:** the fixture's release build in the image today: the EGL refusal and the `armeabi-v7a`
  message (the corpus's line). Then the x86_64 debug build, to test C's Linux hypothesis early.
- **Done when:** a `ci-smoke.sh` leg runs the fixture's arm64 and x86_64 release builds to `fixture: frame 1` and a
  `shot` of the home screen within the leg's time; the corpus run's Flutter rows are `ok`.
- **Depends on:** C's ABI fix to start; A and B for frames. The x86_64 debug check can run as soon as the image is
  built.
- **Estimate:** 1 week, after A and B.
- **Status (2026-12-21): done in CI.** The fixture's release builds reach `fixture: frame 1` in both images and `shot`
  shows the home screen's Scaffold drawn by Impeller on Mesa (llvmpipe): ci.yml's `flutter` (x86_64) and `flutter-arm64`
  jobs, ci-smoke.sh's `flutter` part, `scripts/flutter-fixture-check.py`; the corpus's four Flutter apps are `ok` in the
  arm64 image (corpus.md). What it took:
  - *B's windows on Linux.* The image builds `nativewindow.c` into `libelfloader.so`, `bionic_linux.c` asks
    `nativewindow_lookup` first, `jnibridge_linux.c` has `elf_loader_class`; the guards that kept Linux out (`GlWindows.open`,
    `HardwareBuffers.argb`, `libnativewindow.so` among `elf_system_lib`'s none, the census's `LINUX_WHOLE`, `NativeLoaderTest`'s
    hardware buffer test) are gone. The androidTest suite, `NativeLoaderTest` with it, passes in both images (ci.yml's
    `tests` and `serve-tests` legs).
  - *The crashes C saw* (a profile build's SIGSEGV at `libflutter.so+0x996330`, a debug build's "Unexpected tag 0" while the
    VM service isolate compiled, each at a different function a run): the engine gives back the pages of a Dart snapshot once
    the VM has read it, `madvise(MADV_DONTNEED)` on libapp.so's isolate snapshot data (profile, 2.8 MB) or on the snapshot
    inside libflutter.so (debug, 10.9 MB), and the VM reads them again later. The Linux loader had copied every segment
    into anonymous memory, which comes back as zeros: the crash site is `ReversePc`'s binary search of an instructions
    table whose length read 0 (its upper bound 0xffffffff, a read 16 GB past the table). The loader now maps every
    segment that is not writable from the file, as a device's linker does (native.md). Found by logging the shim's
    `madvise` on the Mac, where the call lands but changes nothing. Checked in the arm64 image, three runs each: with the
    segments copied as before, the debug build aborted every time (once "unreachable code" in kernel reading) and the
    profile build crashed at `libflutter.so+0x996330` every time; mapped from the file, both logged frames 1-3 and ran to
    the 20 s timeout. `NativeLoaderTest.readOnlyDataSurvivesMadviseDontNeed` checks it in the androidTest runs.
  - *Mesa's multisampled pbuffers.* Impeller asks for a 4-sample config; A's swap copies the pbuffer in a context of its
    own, and on Mesa that read all zeros (every frame transparent black) and `glDiscardFramebufferEXT` on it crashed in
    libgallium. On Linux a config for windows is chosen without samples (`w_eglChooseConfig`); single-sampled, the copy
    reads what Impeller drew and the discards work (both checked in the amd64 image). Edges are drawn without
    multisampling there, unlike a device's; not compared.
  - *The x86_64 debug build runs in the image as it is* (C's hypothesis): `fixture: main() mode=debug`, its frames and
    `/animation`, with glibc's read-write-execute pages; no JIT handling is needed there.
  - *Pace headless, and the swap's read-back.* `/animation` on GitHub's runners queued 445-483 frames in about 3.3 s
    (amd64, interval p50 4.6-5.6 ms, p95 9-11 ms) and 1,386 in about 10 s (arm64, p50 6.4 ms, p95 10.5 ms). A swap there,
    the `glFinish`, a `glReadPixels` of the whole pbuffer (5.9 MB at 822x1782) and the row flip, took 2.28 ms on
    average (arm64, over 1,300 swaps; timed in `swap_window` for the measurement, not kept).
  - *A TextureView's frames from native code keep their colours on Linux*: `Surfaces.textureFrame` asks a Bitmap for its
    byte order (`NativeBitmaps.bgra`) instead of taking B, G, R, A for the Mac's alone; the image's Skia is B, G, R, A
    too, so native red showed blue there. `SurfaceCanvasTest.nativeCodeDrawingIntoATextureViewKeepsItsColours`.
  - *Native log lines in `adb logcat` on Linux too*: `bionic_linux.c` hands them to `nativelog.c` as `bionic.c` does,
    and `NativeLoaderTest.nativeLogLinesReachLogcat` runs in both images.
  - *Not done.* Java EGL into a window (`--gles on`: `GlWindows`, `apksim://gltexture`) is on in the image now too,
    as `GlWindows.open` no longer leaves Linux out, but is not checked there, and `ShadowSimEGL14.pbufferConfig` still
    passes a window config's `EGL_SAMPLES` to Mesa: a GLSurfaceView that asks for 4 samples may meet the problem
    above (its read-back runs in the app's own context, unlike the native swap's copy; not tried). The partial pages
    at a segment's ends are still copied, unlike a device's linker (native.md). The profile and debug builds are not in CI (the fixture's profile build is diagnostic, Skia software
    rendering); platform views in the image are E's.

### E. Platform views, WebView and Google Maps

- **Owns:** what the two platform-view modes need on the Java side beyond B's ImageReader consumer (Flutter's
  `PlatformViewWrapper` drawing an Android view into a `Surface` with `lockHardwareCanvas`: `ShadowSimSurface` refuses
  that today for a SurfaceTexture's surface), the virtual display fallback, and the feasibility answers below.
- **Provides:** `/hybrid` and `/texture` show the red and green halves between the two text lines, take touches, and
  do not hang.
- **Receives:** B's ImageReader and HardwareBuffer stand-ins; A's EGL images from `AHardwareBuffer` for Impeller's
  texture import.
- **WebView:** the gaps plan's F1 (`android.webkit.WebView` over WKWebView, its layer through B's surface). A Flutter
  `webview_flutter` view is a platform view around it, so E needs F1, and F1 needs B. Not part of this plan's
  estimate. Both landed: how `webview_flutter` shows is webview.md "Flutter's webview_flutter".
- **Google Maps:** the Maps SDK (`com.google.android.gms.maps`) loads its renderer from Google Play services at run
  time (a dynamite module in the services APK); apksim has no real Play services, and shipping Google's binaries is not
  allowed (gaps plan G0's reading applies). Decided 2026-12-21: apps that need real maps run with the droidsim engine
  (`--engine droidsim`); apksim gets no Maps SDK stand-in (no placeholder view, no OpenStreetMap tiles), only the
  announcement. What apksim does now: the first time the Maps SDK looks for Google Play services, `KnownGaps` says so
  once (`google-maps`: "the app called the Maps SDK's Google Play services check. Google Maps draws no map: there is
  no real Google Play services to load its renderer from (--play-services sim draws none either), and apps that need
  real maps run with --engine droidsim", with a link to limitations.md#google-maps), in `gaps` and after the exit line.
  Under `--play-services sim` (play-services.md) both lookups succeed, the stand-in has no renderer module, and the
  line and the empty map are the same (`known-gaps-check.py`'s `maps-sim` case). It is detected where the SDK fails, in
  `ShadowSimPackageManager.getPackageInfo` (both overloads): the SDK's `GooglePlayServicesUtil.isGooglePlayServicesAvailable`
  asks the package manager for `com.android.vending`, then `com.google.android.gms`, and takes the
  `NameNotFoundException` for "missing" (result code 9 or 1, and `zzcc` throws `GooglePlayServicesNotAvailableException`);
  the hook runs on that exception only, for those two packages, and walks the stack for a frame under
  `com.google.android.gms.maps.`, so an app's own Play services check is not reported. The exception and every answer
  are unchanged. Checked: the bytecode of play-services-maps 20.0.0
  (`maps.internal.zzcc` calls `isGooglePlayServicesAvailable(Context, int)` before it loads the renderer) and
  play-services-basement 18.4.0 (the two lookups above), and `scripts/known-gaps-check.py`: `testapks/gaps-fixture` has
  a class of its own in the SDK's package (`com.google.android.gms.maps.PlayServicesCheck`, the same two lookups, not
  the SDK) behind the `maps` case, which must give exactly one line and an entry after the exit line, and a
  `play-services` case, the app's own lookups of the same packages, which must give none. Not checked: a run with a
  real Maps app (expect the line on stderr once at the first map), an app whose R8 build moved the SDK out of
  `com.google.android.gms.maps` (then there is no line), and a Maps SDK version whose first lookup is not
  `getPackageInfo` (`createPackageContext` is not hooked: `GooglePlayServicesUtil.getRemoteContext` comes after the
  availability check in 20.0.0).
- **First failing fixture:** the fixture's `/hybrid` and `/texture` (today: exit 11, the stacks above).
- **Done when:** both routes pass on the Mac and in the image; WebView and Maps as decided.
- **Depends on:** B (ImageReader), A (Impeller's texture import).
- **Estimate:** 1-2 weeks after B, without WebView and Maps.

## Surfaces after B0's no-go: a proposal

B0 (hwui-gpu-spike.md) kept HWUI on its CPU pipeline: a GPU pipeline cost 37-132 MB more and a later first frame.
Flutter does not need HWUI on the GPU: the engine draws its own frames into a `Surface`, and HWUI only has to leave
room for them. So:

- **One buffer type.** Every graphic buffer a producer outside HWUI fills (an `ANativeWindow` buffer, an
  `AHardwareBuffer`, an `ImageReader` image, a `SurfaceTexture` frame) is an IOSurface on the Mac and memory on Linux,
  in B's queue. ANGLE renders into an IOSurface without a copy (`EGL_ANGLE_iosurface_client_buffer`), and the CPU
  maps it without a GPU readback, which B0 measured at 9-11 ms through ANGLE.
- **A SurfaceView is a layer of the window, not a bitmap in HWUI's frame.** On a device a SurfaceView's buffers go to
  the compositor, below the window with a hole punched (or above with `setZOrderOnTop`). `simwindow.m` does the same:
  a `CALayer` per visible SurfaceView, its contents the latest queued IOSurface, placed at the view's window rectangle
  and z-order, beside the layer HWUI's frames already go to. Nothing is copied per frame on the screen path, and
  `FlutterActivity`'s default render mode is a SurfaceView, so this is Flutter's path.
- **A TextureView's frames go through HWUI**, as video does today (`VideoSurfaces.publish`): the view can be
  transformed, faded and clipped, which a layer of the window cannot follow. One copy per frame (a phone-size frame
  is 5.9 MB) on the producer's thread.
- **Captures compose on demand.** `shot`, `record`, `FrameStream` and headless runs have no `CALayer`s: they compose
  HWUI's frame with the mapped SurfaceView buffers on the CPU when they take a frame, so an instance that nobody
  watches pays nothing. The observer gate covers it.
- **The Linux image** has no window: memory buffers, composed only for captures, and A's swap reads the pbuffer back
  into the queued buffer.

What this does not change: HWUI, `HwRenderer` and the CPU pipeline stay as they are; the Metal paths of rendering.md
are untouched; a process that never makes a Surface pays nothing.

## Surfaces: phase 1 (2026-12-21)

Built: `native/nativewindow.c` (the window contract of `native/nativewindow.h`, and the NDK's `ANativeWindow_*` over it: `fromSurface`,
`toSurface`, `acquire`, `release`, `getWidth`, `getHeight`, `getFormat`, `setBuffersGeometry`, `lock`, `unlockAndPost`, and the
transform, data space and frame rate calls, which accept), `dev.apksim.surface` (`Surfaces`: the registry of consumers;
`NativeWindows`: the natives), a CALayer per SurfaceView in `simwindow.m` and compositing into captures; native.md,
rendering.md "SurfaceViews' frames" say how. `AHardwareBuffer_*` and the ImageReader consumer came in phase 2 (below). `Surface.lockCanvas` on a
SurfaceTexture's Surface came with the platform views (below), for a TextureView's, and on a SurfaceView's holder after them (rendering.md "Java drawing into a consumer's Surface").

- **issue 899 as a fixture.** `libnativewindowfixture.so` and `apksim://nativewindow` (`?view=texture` for a TextureView):
  `scripts/nativewindow-check.py` starts a headless instance (port 7420) and reads `shot`: red above, green below, the blue
  View square over them; again after `recreate` and `rotate` (the `video` report shows one window and at most three buffers,
  the old window's freed); no window and no buffer after `back`; the same with the TextureView. Passes.
- **The Flutter fixture's profile build draws its screens.** With the refusal bypass above and
  `APKSIM_SPIKE_FLUTTER_EGL=1 APKSIM_STANDBY=0 APKSIM_LOGCAT=1 ./apksim --no-defaults --headless --control PORT --fresh
  work/flutter/app-arm64-v8a-profile.apk`, `shot` shows the home screen's Scaffold (the surface colour the colour scheme gives;
  there are no fonts yet, so the AppBar's title and the list's texts are missing, and the AppBar has the Scaffold's own colour) and
  `open flutterfixture://open/animation` the rotating square, the progress bar and the back arrow, 300 Dart frames in 2.5 s.
  The window run (`--window background`, `wshot`) shows the same under the system bars.
- **What Flutter needed that the proposal did not say**: the engine's software surface (`android_surface_software.cc`) draws only
  into RGB_565 and RGBA_8888 buffers. A SurfaceView's window is RGB_565 on a device until the holder is asked otherwise
  (SurfaceView's `mRequestedFormat`), not RGBX_8888 as nativewindow.h's comment and the first version said; with RGBX the engine
  locked and posted each frame and drew nothing. `SurfaceHolder.setFormat` now sets the window's format.
- **Still open for B**: the hole and the layer follow a view only when it draws (a view that scrolls with its parent, or turns
  INVISIBLE, keeps its last place or frame); a `setZOrderOnTop` view's layer is above all of `appLayer` (z 5), which also holds
  the home screen and the keyboard, so it can show over those where a device would not (the app's windows: below); the Linux image links `nativewindow.c` since track D ("D" above); `observer-gate.py` and `bench.py` have not been run on this.

## Surfaces: phase 2, the consumers (2026-12-21)

- **issue 900.** A window surface over a view's or an ImageReader's window is read back after each swap (rendering.md "Java EGL into a
  window"). `apksim://gltexture` (`GlTextureActivity`: an app thread with EGL14 into a TextureView, `?view=surface` a GLSurfaceView) is
  green in `shot` with `--gles on`, and the app's `getBitmap()` centre pixel is `#ff00cc00`. `dev.apksim.gl` changed only in
  `ShadowSimEGL14`: `eglCreateWindowSurface` (asks `GlWindows` for the window and gives `windowPbuffer` its size), `eglSwapBuffers`
  (`GlWindows.swapped` after a good swap) and `eglDestroySurface` (`GlWindows.destroyed`), each behind the flag `consumerWindows`
  that no process sets before a consumer's window exists, and the class comment.
- **ImageReader consumer.** `?view=imagereader` on `apksim://nativewindow`: native code draws into `reader.getSurface()` through
  `ANativeWindow_lock`; the log shows the first Image's pixels (red above, green below), the last of three solid frames as
  `acquireLatestImage` with the listener called for every frame, five posts into a reader whose two Images the app holds returning in a few
  ms, and the Image's `HardwareBuffer` read by native code. `CameraTest` and the other readers are unchanged.
- **AHardwareBuffer_\***: `allocate`, `acquire`, `release`, `describe`, `getId`, `isSupported`, `lock`, `lockAndGetInfo`, `lockPlanes`,
  `unlock`, `fromHardwareBuffer`, `toHardwareBuffer` in `native/nativewindow.c` (native.md). The buffer's memory is in its own format
  (RGBA, RGBX, RGB 888, RGB 565 or BLOB), rows of 16-pixel stride, and unlock after a write converts it into an IOSurface of the same size
  (the buffer a consumer of the GPU's copy is given). `NativeLoaderTest.hardwareBuffersAreAllocatedLockedAndDescribed` (by `dlsym`) and
  the `imagereader` page (JNI: a buffer native code wrote becomes a `HardwareBuffer` that `Bitmap.wrapHardwareBuffer` draws) check it.
  Not done: `getNativeHandle`, `readFromParcel`, `writeToParcel` and the unix socket calls; layers above 1; GPU use of
  the IOSurface (track A).
- **The Flutter profile build's platform views** no longer hang the main thread (`/hybrid`, `/texture`, 8 s each, `--anr-timeout 5`).
  The `nativewindows` report shows the engine's SurfaceView window and the ImageReader's (`kind=ImageReader`) with frames queued.
  Drawing a platform view is E's.

## Surfaces: vsync clock and text input (2026-12-21)

- **The clamping lines were the shim's clock, not the frame times.** The engine's Java vsync path (`VsyncWaiter`) hands it
  `delay = System.nanoTime() - frameTimeNanos` and the engine takes `frame_time = Now() - delay`. `System.nanoTime` is the
  Mac's uptime clock, `frameTimeNanos` is Host's simulated clock (whole ms from 0 at start: 116 ms, 166 ms, ... in a
  trace of `VsyncWaiter$FrameCallback.doFrame`), and `Now()` was the shim's `CLOCK_MONOTONIC`, the Mac's
  `CLOCK_MONOTONIC`, which counts sleep and slew and read 6.18 s behind the uptime clock on the measuring machine (`clock_gettime`
  of both, side by side). So `frame_time = frameTimeNanos - 6.18 s` was negative for the first 6.2 s of simulated time, and
  the engine (`platform_configuration.cc`, which compares microseconds with the last frame's 0) clamped every frame in that
  time: two at start-up when the route opens later (the messages' `-6049629 < 0` is that offset in microseconds), 542 in 10 s of
  `/animation` opened right after launch. Never a frame time that went backwards.
  The fix is `clock_a2d` in `bionic.c` (native.md "Clocks"): Android's `CLOCK_MONOTONIC` is the uptime clock, `CLOCK_BOOTTIME` the
  Mac's `CLOCK_MONOTONIC`. After it, the same runs log 0 clamping lines, the Dart frame count is the same (frame 1440 in the
  10 s run before and after) and the test app's Shader tab holds 120.0 fps.
  The engine's frame time was still `frameTimeNanos` (seconds since the JVM started) minus a delay on the other clock, while its `Now()`
  is the uptime clock (days): every frame looked ten days old to the engine, which only matters for what it reports (frame timings,
  the profile's jank counts). In the profile build's `/animation` the delay `VsyncWaiter` passed to `nativeOnVsync` was 893428.455 s
  (10.3 days) at every frame, which is the uptime clock minus a frame time of the simulated clock, and the two clocks differ by
  the same amount to within 1-55 us (`System.nanoTime()` against the `ShadowSystemClock.nanoTime()` that framework code reads as
  `System.nanoTime()`, taken at the call).
  **Done, narrowly:** the translator sends the delay argument of `FlutterJNI.nativeOnVsync(JJJ)V`, a native whose name JNI keeps in a
  minified build, through `VsyncClock.delay`, which takes the difference between the two clocks out of it: the delay is then how late
  the callback ran after Host's loop moved the clock to the vsync's line, which is what a device reports (see "Vsync clock, revised" below
  for how: it was first the difference of two reads at the call, which put Dart's frame times on the callback's wall time). No clock
  moves, and no time an app reads changes: only what the engine is told about when a frame was due. The wider ways
  were left alone, by reading and not by trying them: a `Choreographer.FrameCallback` is handed the same frame time that Compose's
  `withFrameNanos` clock, ValueAnimator and `AnimationUtils` read, and an app that compares it with `SystemClock.uptimeMillis` is
  right today, so moving the frame time of every app callback onto `System.nanoTime`'s base would break exactly the callers that mix it
  with the simulated clock, and nothing in a callback's class says which clock it mixes it with (Compose's callbacks, which drive its
  animations, are app classes like any other, so "app callbacks only" does not avoid them); and rewriting `System.nanoTime` in
  `io.flutter.view.VsyncWaiter` by name
  would miss a minified app. After the change the same 10 s of `/animation`: 0 clamping lines and Dart frame 1440 (as before), and the
  test app's Shader tab at 119.9 fps; `MainActivityTest`, `ComposeClockStepTest`,
  `RealTimeClockTest`, `AnimScaleOptionTest` and `DrawerSettleTest`: 16 passed, 10 skipped; `ComposeUiConformanceTest`: 13 passed.
  The fixture's release build (not run: its Dart code is AOT, track C) has no `VsyncWaiter` by that name any more, and still has
  `FlutterJNI.onVsync` calling `nativeOnVsync(JJJ)V`, which is why that call is the hook. Not checked: what the engine reports in a
  profile's timeline.
  **Why the translator, and not the runtime.** Each way on the runtime's side was looked at against the APKs, none run:
  - *A shadow of `FlutterJNI` or `VsyncWaiter`:* shadows apply only to the framework, which is instrumented ahead of time
    (`FrameworkFlattener`, `shadowedTargets=662`, all `android.*`); `AppClasses` defines an app's classes straight from the
    translated DEX in the system class loader, so Robolectric never sees them and there is nothing to shadow.
  - *The Choreographer's frame time:* the callback class is unrecognisable. The caller of `FlutterJNI.onVsync` is
    `io.flutter.view.VsyncWaiter$FrameCallback` in the fixture's debug and profile builds, but `io.flutter.view.r` in its release
    build, localsend and trudido, `io.flutter.view.o$c` in sossoldi and `wu0` in the root package in tu-expense, so neither a
    class name nor a package says it is Flutter's; Compose's and every other app callback are app classes as well, and they want
    the simulated clock (above).
  - *The native's registration:* libflutter binds its natives in `JNI_OnLoad` with `RegisterNatives` (no `Java_io_flutter_...`
    symbol in the library; `nativeOnVsync` is in its method table next to `asyncWaitForVsync`), which `s_register_natives` in
    `jnibridge.c` already sees, with the class, name, signature and address. A wrapper around that one address, calling
    `VsyncClock.delay` over JNI before the real function, would work. It was not done: it adds an upcall to every vsync and the
    same wrapper twice (`jnibridge.c` and `linux/jnibridge_linux.c`, which do not share code), against one `if` at the
    translator's call site that the JIT compiles to a static call. Both hooks name the same
    class and method, and `FlutterJNI` and `nativeOnVsync` are the two names every minified build keeps, because JNI looks them
    up (all seven Flutter APKs checked: the fixture's three builds, localsend, trudido, tu-expense, sossoldi; the class also keeps
    `onVsync`).
  `scripts/translate-all.java` on this branch and on the commit before it gives the same sha1 for every class but `FlutterJNI` in
  each of the seven Flutter APKs (the fixture's release, profile and debug builds, localsend, trudido, tu-expense, sossoldi) and for
  all of the test app's 34,872 classes.
  `testapks/translator-fixture` has the case (`src/io/flutter/embedding/engine/FlutterJNI.java`, a private `nativeOnVsync(JJJ)V`
  called by a public `onVsync`, as `invoke-direct` as in the engine): the translated call passes the delay through the clock and the
  other two arguments on unchanged. The runtime's `VsyncClock` needs Robolectric's clock, so the fixture brings a stand-in of that
  name which `TranslatorCheck` loads ahead of the runtime's. Run on the commit before the translator change it fails (`expected 15,
  got 7`); on this one it passes.
- **Typed text reaches Flutter's text field.** `type hello` on `/text` logs `fixture: text "h"` ... `"hello"`, `key DEL`
  `"hell"`: `ShadowSimInputMethodManager` (robolectric-overrides.md) makes `restartInput` and `showSoftInput` create the focused
  view's `InputConnection`, and `isAcceptingText()` true, so `TextInputPlugin.handleKeyEvent` takes the key events `Host.sendChar`
  sends. FlutterView does not say it is a text editor (`onCheckIsTextEditor` is false), so the focused view qualifies too.
  `screenreader on` then `nodes` shows the typed text in the semantics tree: `[32,192,790,304] field ... text="hell" hint="Type here"
  role="EditText"` and `desc="Echo: hell"`.

## Surfaces: Java Canvas into a window (2026-12-21)

- **`Surface.lockCanvas` draws into the consumer.** `lockCanvas`, `unlockCanvasAndPost` and `SurfaceHolder.lockCanvas` on a Surface made of
  a SurfaceView's or a TextureView's SurfaceTexture, or of an ImageReader, draw with a Java Canvas and the result reaches the consumer:
  the SurfaceView shows a layer, the TextureView its picture and the reader an `Image`. One class, `CanvasFrames`, does it for all three
  (rendering.md "Java drawing into a consumer's Surface"): the track E's version for an ImageReader's and a TextureView's Surface (in every
  run, Linux and test runs included), this track's window path for a SurfaceView's, on a Mac outside a test run, through the same window
  and buffers a native producer uses (on Linux and in test runs the view draws a SurfaceView's frames as pictures). `NativeWindows.postBitmap`
  and `windowSize` are the two new natives (`nativewindow.c`; `post` shares its row copy). A SurfaceTexture nobody consumes still refuses a
  canvas. `lockHardwareCanvas` answers the software Canvas on all of them.
- **Checked.** `apksim://nativewindow?draw=canvas` (SurfaceView, with `&view=texture` a TextureView, with `&view=imagereader` a reader):
  `scripts/nativewindow-check.py` passes with the three new cases (red above, green below, blue square over them in `shot`; the dirty
  rectangle widened to the window; a second lock refused; the Image's first pixels; no window or buffer after `back`, and none for a
  TextureView or a reader, whose frames do not go through a window). The old
  cases and `NativeLoaderTest`, `GlesTest`, `CameraTest`, `NativeBitmapTest` are unchanged (77 passed, 16 skipped); the stub census
  table is current.
- **Not done.** `TextureView.lockCanvas()` (the view's own, over its own native window, not a Surface), a hardware canvas with HARDWARE
  bitmaps and a canvas into an ImageReader of YUV or JPEG format.

## Surfaces: the checks track B was to pass (2026-12-21)

- `scripts/nativewindow-check.py` (issue 899's halves, again after `recreate` and `rotate`, every buffer freed on
  leaving; the TextureView, issue 900's TextureView and GLSurfaceView with `--gles on`, the ImageReader and
  `AHardwareBuffer` cases) passes; `NativeLoaderTest`, `GlesTest`, `CameraTest` and `NativeBitmapTest`: 77 passed, 16
  skipped.
- The diagnostic profile build draws in a headless `shot` (`/animation`: the turning square and the progress bar; the
  home screen's text is missing, the font list is track C's), and a 2 s `record` of `/animation` has the engine's frames,
  moving: 60 frames headless (AVI) and 112 in the window (QuickTime), frame 5 and frame 40 differing where the square is.
- `scripts/observer-gate.py` with CI's classes plus `NativeLoaderTest`, `GlesTest` and `CameraTest`: 168 tests, the same
  outcome for each with every observer on, wall time x1.11.
- The test app's launch times, `bench.py` against the base commit interleaved (5 rounds of 5 cold and warm, then 3 of 10
  warm) on a machine at load 35-85: cold medians 1216 ms (base) and 1231 ms, warm 514 ms and 541 ms, with rounds going
  either way by up to 60 ms; nothing beyond the noise there, so CI's `startup-gate` decides. The Shader tab's `fps` in
  the window: 117.9 and 119.3 (base), 118.4 and 119.8.

## Surfaces: what the review of the first two phases changed (2026-12-21)

- **`Surface.release` closes an ImageReader's reader again.** `ShadowSimSurface.release` replaced Robolectric's filter of the
  same name, which closes the reader a Surface came from, and `ShadowSimImageReader.getSurface` had skipped the call that tells
  the Surface its reader: neither ran, so releasing a reader's Surface left its native buffers. Both call Robolectric's now
  (an `ImageReader`'s `mIsReaderValid` is false after `surface.release()`; `CameraTest` and the other reader tests pass).
- **A producer's frame never redraws the app.** The earlier `postInvalidate` on each frame while a capture was on made the app's
  traversals, draws, `frames` and `fps` depend on the capture. The first frame still invalidates (the hole and the place); later
  ones go to `HwRenderer.recapture`, which composes the latest app frame with the new one for the captures only (rendering.md
  "SurfaceViews' frames"). A window recording is not a capture there: it blends in `simwindow.m` and is asked from a producer's
  present after the window's lock is let go.
- **Locks.** `nativewindow.c` converts rows (`unlockAndPost`, `post`), copies a TextureView's or ImageReader's frame (`tex_mu`
  taken before `mu`, `mu` let go for the copy; the buffer is the producer's until it is settled) and blends a capture's views
  (a retained IOSurface copied from with no lock held) outside a window's `mu`, and `place`/`configure` raise the window's
  reference under `g_lock` and take `mu` after letting it go: the Android main thread, which lays views out, waits for none of a
  frame's work. The presenter's PRESENT, PLACE and REMOVE stay under `mu`: they are a few assignments and a message to the
  window's thread, and their order against a view's end (a PRESENT after REMOVE would bring its layer back) is what `mu` keeps.
- **IOSurface lifetimes in `simwindow.m`.** `applySurfaceLayer` retains the surface it copied under `svLock` until the layer has
  it (the producer's next frame or the view's end could release the last two references in between); a window recording reads
  the surface `nativePresent` wrote last (`lastWritten`, under `recLock`), not the one it is writing; the recorder blends a copy of
  the views' layers, so a producer's present does not wait for a frame to be blended.
- **Smaller.** The Linux image's `dlopen("libnativewindow.so")` answered NULL until track D linked `nativewindow.c` there ("D"
  above); it loads on both hosts now. The presenter is bound at the first window or frame after the host window
  exists (a standby's warm-up asked for a window first). `ANativeWindow_fromSurface` on a window that exists keeps the size and
  format the consumer's `configure` gave it; the registry sends a changed size through `configure` itself. `SurfaceHolder.setFormat`
  maps the alpha formats (`RGBA_F16`, `RGBA_1010102`, `RGBA_4444`, `RGBA_5551`) to RGBA instead of 565. A dequeue's 100 ms wait is
  on the monotonic clock. A TextureView's pictures never write to the one the view shows and are recycled when the view lets
  go; a Surface nothing consumes loses its registry entry when its last window is freed.
- **Not done.** A TextureView's ring of three pictures still lets a producer three frames ahead of the main thread write into
  one HWUI has not rasterized yet (the draw records the Bitmap, the raster thread reads it later).

## Surfaces: counting and pacing the engine's frames (2026-12-21)

- **`fps` and `frames` see a native producer's frames.** HWUI draws nothing of a SurfaceView's or TextureView's native frames, so both
  commands read about 0 fps on the Flutter fixture. Once native code has a window they end with `producers: fps=F frames=N interval p50
  p95 p99 max, later than 9.5ms: A, than 16.7ms: B | per frame: dequeue=.. draw=.. convert=..`: the frames queued into a view's window
  since the same command last ran (`fps` and `frames` each keep their own start, so the first call says fps=0.0), the spread of the
  time between them, how many missed a 120 Hz frame and a 60 Hz one, and the average cost of a frame's dequeue, of the producer's own
  drawing (between `ANativeWindow_lock` and `unlockAndPost`) and of the conversion in `unlockAndPost`. The counters are in
  `nativewindow.c` (`pace_*`); a counted frame requests and invalidates nothing. `screen N Hz: new frame on X% of vsyncs` counts a
  producer's layer swap as a new frame as well (`layerCommits` in `simwindow.m`; the fold animation still waits for HWUI's own commits).
  The leading `fps=` and `avg=` stay HWUI's, so `bench.py` and the scripts that parse them read what they did.
- **Measured** (2026-12-21, window `--window background`, the diagnostic profile build on `/animation`, a loaded Mac, load 13-35):
  135-145 producer frames a second, interval p50 7.5-8.1 ms, p95 10-11 ms, a new frame on 97-99% of the display's vsyncs; headless 133-142.
  A frame costs 0.6-1.0 ms of drawing and 0.8-1.4 ms of conversion on the engine's raster thread, and a dequeue never waits (0.00-0.04 ms),
  so neither the software raster, the conversion nor the buffer queue limits the rate: the earlier ~60 a second did not come back in
  any of the window and headless runs here. The Dart frame counter (`fixture: frame N`) and the queue counter move together (1440 and 1402 in 10.5 s). Under load 35-40
  the same build gave 77-91 a second and a new frame on 67-74% of vsyncs, with the test app's Shader tab at 116; draws of 1.2-1.5 ms and
  conversions of 2 ms there. Raising the raster thread's priority the way `ThreadQos` does for the app's drawing threads changed nothing
  in three interleaved pairs of 15 s runs at load 13-20 (141 a second with it, 139 without), and was not kept.
- **More than 120 (fixed 2026-12-22).** The same run queued 157 frames a second and replaced 385 of them before they were shown (10 s).
  Temporary counters in `VsyncClock.delay` and Host's loop: 158 `onVsync`s a second, never two in one turn, but 245 turns a second
  that moved the clock, on a 120 Hz display. So it was not one turn running two engine frames. The engine asks for its next vsync from a
  thread of its own, in a message that can still be queued when a turn starts; Host then saw no vsync pending, moved the clock by the
  real time passed, and the request, handled inside that step, got a Choreographer frame 1 ms later, in the same step, between two of
  the display's vsyncs. With no vsync pending Host now runs the queued messages before the clock moves (`looper.idle()`), so such a
  request waits for the display's next vsync (the next grid line without one) like any other. After: 120 `onVsync`s and 121 frames a
  second, 14 replaced, a new frame on 99% of vsyncs; headless 122 a second (133-142 before); the test app's Shader tab stays at 120
  (1 replaced). The catch-up after an idle sleep, which a message ends, runs the queued messages first in the same way, and after a
  sleep of up to 50 ms leaves the frame to the step: a request 3 ms after the last frame had run it inside the catch-up (host.md
  "Rules"). A request that arrives while the step itself runs still gets its frame in that step. Putting the Choreographer's frame
  delay on the 120 Hz grid for every frame, tried before, gave 83-114 a second: the simulated clock's grid lines and the display's
  vsyncs are not in phase.
- **Track A's window test on this tip.** `origin/flutter/a-egl` merged with this branch (the census header regenerated) passes
  `GlesTest.nativeEglDrawsIntoAWindow` through the window path (`ok window`: the reader's first row blue, the rest green). The 1x1
  surface it failed with came from before the ImageReader consumer: the registry had no kind for an ImageReader's Surface, so the
  window had the default size and no reader to read it.

## Platform views (2026-12-21)

On `origin/main` 75a6b6f1 (A and B merged), the fixture's `/hybrid` already drew and took touches; `/texture` ended with exit 11
under `--anr-timeout 5` in the release and the profile build alike. Flutter 3.35's Texture Layer composition on API 29 and up
draws the Android view through `PlatformViewWrapper.draw` into a `SurfaceProducer`'s Surface with `lockHardwareCanvas`, and the
producer is a PRIVATE `ImageReader` (6 images, `USAGE_GPU_SAMPLED_IMAGE`) whose `OnImageAvailableListener` calls
`acquireLatestImage` on the main thread; Robolectric's HWUI drew the frame into Robolectric's reader, whose `acquireLatestImage`
never ran out of Images. The new `/virtual` screen (a SurfaceView in the platform view sends Flutter to `configureForVirtualDisplay`:
`DisplayManager.createVirtualDisplay` on the same kind of reader, and a `SingleViewPresentation` on it) did not hang, but Host showed
the Presentation's window at the top of the screen, over the app bar, and it took the screen's taps.

- **Built.** `CanvasFrames` (rendering.md "Java drawing into a consumer's Surface"): Java drawing into an ImageReader's or a
  TextureView's Surface is a software Canvas whose frame becomes the reader's next Image or the view's picture. A PRIVATE Image keeps
  its pixels for `getHardwareBuffer()`, which the engine imports through A's `EGL_NATIVE_BUFFER_ANDROID` images, so Impeller draws it
  as a texture. `VirtualDisplays` (host.md "Virtual displays"): a virtual display's windows are not the screen's, and are drawn into
  the display's Surface after a loop turn changes them. Touches needed nothing: Flutter dispatches them to the wrapper view, or to the
  Presentation for a virtual display, with the view's own coordinates. Both are drawn on the main thread, as the app's own drawing of
  the view is there on a device; the copy into the reader is one per frame.
- **Checked.** `scripts/flutter-platform-views-check.py` (port 7440): one instance opens `/hybrid`, `/texture` and `/virtual` in turn and
  checks in `shot` a red band over a green band of the same height below the first text line (232-532 and 532-832 on the phone), a
  tap in each half reaching the view at its own coordinates (150 and 450 from its top) and the instance alive 3 s later. Passes with
  the release build headless and with `--window` (`wshot` has the same bands), and with the profile build. Before the change it
  failed at `/texture` (exit 11) and, with the Texture Layer fixed, at `/virtual` ("the view starts at y=0"). `SurfaceCanvasTest` (4
  tests, rendering.md; the HardwareBuffer one on the Mac only) passes. `scripts/observer-gate.py` with CI's classes plus `SurfaceCanvasTest`, `CameraTest`,
  `NativeLoaderTest` and `GlesTest`: 176 tests, the same outcome for each with every observer on, wall time x1.10. The test app's
  launch times, `bench.py 5` against the base commit interleaved, 3 rounds each at load 22-80: cold first-frame medians 1093-1172
  ms (base) and 1024-1448 ms (the 1448 the first round), warm 435-514 ms and 446-518 ms, rounds going either way: nothing
  beyond the noise (the test app locks no canvas of an ImageReader's Surface and makes no virtual display).
- **The diagnostic profile build** draws only `/hybrid`: Skia's software rasterizer cannot draw an external texture
  (`ImageExternalTextureGLSkia` borrows a GL texture through the null `GrDirectContext`), so `/texture` and `/virtual` show the
  Scaffold where the view is, take touches and do not hang. By Flutter's source a device does the same (not run on one): the fixture
  passes the software switch as a shell argument, which `PlatformViewsController` does not see (it reads the intent's extra), so it
  still asks for Texture Layer composition.
- **Not done.** The canvas is not hardware-accelerated, so a TextureView, a SurfaceView's frames or a hardware layer inside a
  Texture Layer or virtual display platform view draws nothing there; a SurfaceTexture no TextureView shows still refuses a canvas
  (Flutter uses one only below API 29); the Linux image (D): `CanvasFrames` and `VirtualDisplays` are Java and run there, and the
  native windows and hardware buffers are linked there since D (a PRIVATE Image's `getHardwareBuffer()` holds its pixels
  there too, `SurfaceCanvasTest.lockHardwareCanvasIntoAPrivateReaderGivesAHardwareBuffer`), but EGL cannot import a
  hardware buffer on Mesa (A's `EGL_NATIVE_BUFFER_ANDROID` images are Mac only), so Impeller there has nothing to
  import; not run in the image. A
  Flutter 3.50 build's platform views were not run.

## Surfaces: what the second review changed (2026-12-21)

- **Vsync clock, revised.** `VsyncClock.delay` first took the difference of the app's `System.nanoTime()` and the simulated clock *at the
  call*. That made the delay 0, so the engine's frame time (`Now()` minus delay) was the wall time at which the callback ran, which
  Dart's `Ticker` and `AnimationController` take as the frame's time: on a loaded Mac the animation's steps followed the callback's
  lateness, and in a test run (a simulated clock that jumps over idle time, 15 ms per frame) a Flutter animation needed its length in
  wall time. Now `Host` records, when it moves the simulated clock (`VsyncClock.clockMoved`, one volatile `long`, read only by the
  callback), how far the app's `System.nanoTime()` is ahead of the clock where it is about to stand, and the delay is the app's less that
  offset: how long ago the vsync's line was in real time, as on a device, so the engine's frame time is a real time on the vsync grid.
  The offset is taken from the line's own real time (`Host`'s `last`), so a loop turn that wakes late adds nothing to the frame time.
  In a test run (`apksim.instrument`) the delay is passed on as it is: the engine's frame times stay a constant offset from the
  simulated clock, and Dart's time follows it. Still no clock moves and no time an app reads changes.
  *Running instance, profile build, headless:* `/animation` for 10 s: 0 `clamping` lines, Dart frame 1440 as before. The delay the engine
  is given over 2011 vsyncs: median 81 us, 90th percentile 156 us, 99th 317 us, largest 2.2 ms (the same run with the JDI trace on
  `VsyncClock` returns, `scripts/jdi/Ret.java`, which slows every call: 2.0-2.4 ms median, 42 ms largest, 1 clamping line at start-up).
  The fixture's `/timed` (`flutterfixture://open/timed`, five seconds of `AnimationController`, then `fixture: timed done dart=5000 ms
  wall=5001 ms`): Dart's clock and the wall's agree. *Test run:* the same route launched by `ActivityScenario` in a throwaway androidTest
  (`--instrument`, the profile build): the animation ended at Dart time 5.0 s with the wall clock at 39-44 ms (105 frames), where the
  delay of the first revision (the old behaviour, tried again) had Dart's time follow the wall: 22,000 frames in 100 s, each 0.2 ms of
  Dart time, and 4.5 s of Dart time after them. No passing test is committed: `ActivityScenario.launch` did not return then (the next
  section says why and what changed).
- **`unlockCanvasAndPost` runs Robolectric's filter again.** `ShadowSimSurface.unlockCanvasAndPost` replaced Robolectric's (a filter that
  tells an ImageReader's listener a frame came) like `release` did, so a hardware canvas into an ImageReader's Surface called no
  `onImageAvailable` in a test run or on Linux. Where `CanvasFrames` does not take the frame it calls `super.unlockCanvasAndPost` now. Of the shadows
  `ShadowSimSurface` overrides, `release` and `unlockCanvasAndPost` are the ones with a filter in Robolectric's (`javap` of
  `ShadowNativeSurface`: `@Filter` on `transferFrom`, `unlockCanvasAndPost` and `release`; `transferFrom` is not overridden).
  `ImageReaderCanvasTest` (a hardware canvas into an RGB_565 reader, a format `CanvasFrames` leaves to Robolectric, whose HWUI is the
  one lock that works there) fails without the call and passes with it; a frame of an RGBA reader tells the reader's listener itself.
- **The SurfaceView holder is a device's.** `lockCanvas` catches every `RuntimeException` and answers null, holds a `ReentrantLock` (the
  device's `mSurfaceLock`, read from `SurfaceView$1` with `javap`) from a returned Canvas to `unlockCanvasAndPost`, and
  `onDetachedFromWindow` takes it to release the surface; `surface` is volatile; `unlockCanvasAndPost` of a released surface throws
  `IllegalStateException` after unlocking, as the device's does through `Surface.checkNotReleasedLocked`.
- **A Canvas into a window has no density,** and what a Surface keeps for it is freed with it (a `Cleaner` frees the window of a
  SurfaceView's Surface dropped without `release`; the first lock and `release` are ordered: `release` drops the Surface's target after
  the Surface is invalid, and a lock that races it throws `IllegalStateException`). `scripts/nativewindow-check.py` checks the density.
- **An ImageReader's `lockHardwareCanvas` is the software Canvas of `CanvasFrames`** (this track's review had made it Robolectric's HWUI
  again, and the two were put together afterwards in favour of the platform views' path): the frame is the reader's next `Image` and its
  listener is called (`?draw=hardware`: `listener=1`), as Flutter's `PlatformViewWrapper` needs, in every run. What Robolectric's HWUI
  would draw there that a software Canvas does not (render nodes, HARDWARE bitmaps) is rendering.md's "Not done".

## Surfaces: a Flutter activity in a test run (2026-12-21)

`ActivityScenario.launch` of the fixture's `MainActivity` (a throwaway androidTest, `--instrument`, the profile build) never returned:
the main thread ran at 100% CPU (16.7 s of CPU in 17 s) in `ActivityController.visible` -> `ShadowPausedLooper.idle`, and every
`Choreographer.doFrame` ended in `ViewRootImpl.performTraversals` -> `scheduleTraversals` -> `nativeScheduleVsync`.

- **Mechanism.** The traversal cancelled its draw each time: `ViewRootImpl.mLastPerformTraversalsSkipDrawReason` read
  `predraw_io.flutter.embedding.android.FlutterActivityAndFragmentDelegate$2`, the pre-draw listener `FlutterActivity` registers to hold
  every draw of the window until the engine has shown its first frame. A cancelled draw schedules the next traversal at once, which on a
  device waits for the next vsync and here (a test run's Choreographer is not paused: a frame asked for runs at once and moves the
  clock 15 ms) never lets `idle()` return. The engine never showed a frame because it never got a surface: `FlutterRenderer.surface` was
  null and `FlutterSurfaceView.mSurfaceCreated` false. A test run kept Robolectric's `SurfaceView` holder (a fake one that never calls
  `surfaceCreated`), and apksim's own holder makes its surface in `draw`, which a cancelled draw never reaches.
- **Fix.** `ShadowSimSurfaceView` has its holder in test runs as well, and makes the surface from a pre-draw listener (the
  device's `SurfaceView` updates its surface there too, and every pre-draw listener runs even when one of them cancels the draw), so a
  layout with a size is enough. A running instance has the listener too (2026-12-22; until then only `draw` made the surface there, so a
  view in an INVISIBLE parent, or a ViewPager's off-screen page, had none until it was first drawn). The producer's layer is placed by
  `draw` (`Surfaces.drawn`), so it stays off screen until the view is drawn. It moves only when the view is drawn again: a page that
  was first drawn as its edge came in, during a drag, can keep that place while its parent scrolls it (not done: placing it from the
  pre-draw listener as well). `surfaceCreated`, `surfaceChanged` and
  `surfaceDestroyed` now come in a test run as on a device, for every app with a SurfaceView, GLSurfaceView or VideoView; an app's
  device test never reached Robolectric's `getFakeSurfaceHolder`, which only a Robolectric-style test could use.
  *Measured:* the fixture's `/timed` launch returns after 190-245 ms (it did not return in 100 s); `FlutterRenderer.isDisplayingFlutterUi`
  is true afterwards; `scripts/nativewindow-check.py` and `MainActivityTest`, `ComposeClockStepTest`, `ImageReaderCanvasTest`,
  `RealTimeClockTest` (with `--realtime-clock`) pass.
- **The animation advances after the launch.** This was first recorded as open (no `timed done` and no `frame 120` in a test that
  sleeps 40 s); an APK built before the fixture had `/timed` shows exactly that, because the link then opens a static screen and the
  engine has nothing to ask a frame for. The APKs under `work/flutter/` are not rebuilt by anything, so rebuild them after
  `testapks/flutterapp/lib` changes (`strings lib/arm64-v8a/libapp.so | grep 'timed done'` finds the screen in a release or profile
  build). *Checked* (the profile build, arm64, a throwaway androidTest that launches `/timed` and sleeps 8 x 1 s), counting the
  engine's `FlutterJNI.asyncWaitForVsync` calls that reached `Choreographer.postFrameCallback` and the `nativeOnVsync` calls:

  | run | `/timed` in the APK | requests | deliveries | `fixture: timed done` |
  |---|---|---|---|---|
  | test run | no | 2 | 2 | none (static screen) |
  | running instance (route changed from `/`) | no | 58 | 58 | none |
  | test run | yes | 324 | 324 | `dart=5009 ms`, wall 1.4-2.0 s |
  | running instance (route changed from `/`) | yes | 739 | 739 | `dart=4988 ms`, wall 5.0 s |

  Every request is answered in both kinds of run. In a test run the animation ends in simulated time: each frame the engine asks for
  runs at once and moves the clock 15 ms (the test's `Thread.sleep` itself does not move it), so the five seconds pass in under two.
  With `--realtime-clock` the same test logs `dart=5018 ms wall=5046 ms`. No code changed for this.
- **The collector crash is not reproduced.** No run without a debugger agent crashed (about ten). Two runs with `--jvm -agentlib:jdwp` died at
  0.6 s with SIGSEGV in `JvmtiTagMapTable::add` called from `libjdwp`'s `addPreparedClass` (a class being prepared in
  `FlutterView.attachToFlutterEngine`): a JDWP agent artifact, not the app's or apksim's; attach the debugger after start-up (or use
  `jstack`, `sample` and the JDI scripts' `suspend=n` with a delay) for a Flutter activity.

## Surfaces: the two canvas paths made one (2026-12-21)

The track E's `CanvasFrames` (an ImageReader's and a TextureView's Surface) and this track's `CanvasWindows` (a SurfaceView's, a
TextureView's and an ImageReader's, through native windows) both took `Surface.lockCanvas`. They are one class now, `CanvasFrames`; a
Surface's consumer is decided once, in `targetOf`, so no Surface is in both:

| consumer | where | the frame goes to |
|---|---|---|
| ImageReader (RGBA_8888, RGBX_8888, PRIVATE) | every run | the reader's next `Image` (`offerWindowFrame`) |
| TextureView's SurfaceTexture | every run | the view's next picture (`VideoSurfaces.publish`) |
| SurfaceView's holder | a Mac, outside a test run | the SurfaceView's native window (`postBitmap`) |
| SurfaceView's holder | Linux, test runs | the view's next picture (`VideoSurfaces.publish`) |
| anything else | | the framework's lock, Robolectric's |

`ShadowSimSurface` overrides each Surface method once (`lockCanvas`, `lockHardwareCanvas`, `lockHardwareWideColorGamutCanvas`,
`unlockCanvasAndPost`, `release`), and the last two run Robolectric's filters again where the frame is not `CanvasFrames`'s. What changed
for an app: a TextureView's or an ImageReader's canvas on a Mac no longer goes through a native window (no `nativewindows` entry for
it), an ImageReader's `lockHardwareCanvas` is the software Canvas, and a reader of a format other than the three is Robolectric's.

## Surfaces: the surface's other users in a test run (2026-12-22)

With the surface up in a test run, what uses it has to work there too (rendering.md "GLES" and "Java drawing into a consumer's
Surface" describe each).

- **Swaps wait there as well,** in real time (`ShadowSimEGL14.awaitDisplay`): a GLSurfaceView in its default continuous mode drew
  unpaced, a core busy.
- **One `surfaceCreated` per surface and callback.** A callback added before the view was attached (from a constructor or
  `onCreate`, as most are) heard it twice in a test run: the pre-draw listener made the surface in the traversal, and the callback's
  posted replay came after it. `surfaceChanged` follows `surfaceCreated` and is sent once for a size.
- **The holder's canvas works everywhere:** without a native window the frames are the view's pictures; `lockHardwareCanvas` is the
  software Canvas, and a null lock waits 100 ms.
- **`setZOrderOnTop` shows the layer above the app's frame:** `Surfaces` reads SurfaceView's `mRequestedSubLayer`. The `mSubLayer`
  it read before follows it only where the framework makes a surface of its own, so every view counted as below its window.
  A sub-layer of 0 or more is above (`setCompositionOrder(0)` too, as `isAboveParent`), and `setZOrderOnTop` and
  `setCompositionOrder` redraw the view, which the framework does only with a surface control, so a change while the surface
  is up shows at once. `scripts/nativewindow-check.py` checks it (`?ontop=1`, `?toggle=1`, `?toggle=order`).
- **An on-top view stays under the windows over its own** (dialogs, popups). The layers have one place above the whole app
  frame, so while a later window overlaps the view or dims the screen, the renderer (`Surfaces.stack`, after it draws the
  view's window) puts the layer below the frame and punches a hole through all drawn so far; the windows drawn after it,
  and the dim, are over the surface, and the view still covers its own window. The difference from a device: a translucent
  surface then shows black, not its window's views, through its transparent pixels (a HUD drawn over the app's UI blacks it
  out while a dialog is up). Keeping both needs the windows over the view as a layer of their own above the SurfaceView's,
  in `simwindow.m`, and in `nativewindow_compose` for captures. `scripts/nativewindow-check.py` checks a Dialog and a
  PopupWindow (`?ontop=1`, `?ontop=popup`).
- **An on-top view that is not on screen has its layer off screen** (a parent GONE or INVISIBLE, scrolled away: not
  `isShown`, or no part in `getGlobalVisibleRect`), as a hidden WebView's is, so its last frame shows nowhere, also not through
  another view's hole; a device hides its surface then. It does not draw, so `Surfaces.stack` looks each frame, and
  `Surfaces.order` moves the layer, after the previous frame is on screen. `?ontop=hide` hides and shows the parent of an
  on-top view over a SurfaceView below the window. Not done: an on-top view's layer moves only when the view draws, so
  while its parent scrolls it stays at its old place as long as a pixel of the view is on screen, then goes at once; when a
  window comes over the view the layer goes under the app's frame before the frame with its hole is shown, so the view can
  be missing for up to a frame (and a view first shown under a dialog is over it for up to a frame): placing the layer in
  the same transaction as the app's frame would end both.
- **The surface goes as on a device:** when the view or its window stops being visible, and when the activity stops (Robolectric
  preserves a stopped activity's window, so `Instrumentation.callActivityOnStop` tells the SurfaceViews of the windows with the
  activity's token, its dialogs' too, and their popups, before `onStop` as a device's `Activity.performStop` does; an overlay
  window keeps its surfaces). A surface is made for a view that is itself VISIBLE in a visible window, whatever its parents' visibility,
  as on a device. The holder's lock is fair, so a drawing thread that locks again at once does not hold the main thread out of a
  surface's release.
- **Checked.** `scripts/replaced-class-check.sh` (in its test run a GLSurfaceView hears `surfaceCreated` and `onSurfaceCreated` once,
  draws under 150 frames a second and its GL thread ends with the activity; a VideoView is prepared once), `SurfaceCanvasTest`.
- **Not done.** A window added with `WindowManager.addView` and no activity is not removed between tests, so a GL thread in one goes
  on drawing (paced) into the next test. An ancestor that turns invisible keeps a surface that exists (only the view's own, its
  window's and its activity's state take it down, as a device's `SurfaceView` does). In a test run each frame posted through the
  holder's canvas is a frame of the view, which moves the test clock 15 ms as any frame there does. A framework
  `android.app.Fragment` hears `onStop` before its `SurfaceView`'s `surfaceDestroyed` (a device stops the windows before it stops the
  fragments; androidx Fragments, stopped from the activity's `onStop`, are in order).

## The first screen: shader programs (2026-12-23)

A release app's first screen took 3.5-5 s here while its Dart `frame 1` came after under 1 s: Impeller links all its
pipelines' programs (67 in the fixture) before the first frame, and the main thread waits in `nativeSurfaceCreated` for the
raster thread. Each `glLinkProgram` took 15-100 ms, in Metal's `newLibraryWithSource`, on the second launch as on the
first. Now the programs are cached (rendering.md "GLES", "Linked programs are cached on disk"): `glLinkProgram` sums to
about 10 ms on a launch after the first.

`first-frame`, medians of 7 interleaved `--fresh --exit-after-first-frame` launches, `APKSIM_STANDBY=0`, on an M1 Max
whose 1-minute load was 28-85 (other work ran), before against after; "1st" after removing `cache/shaders`:

| App (engine) | before 1st | before 2nd | after 1st | after 2nd | after, never run, the fixture's programs cached |
|---|---|---|---|---|---|
| fixture release (Flutter 3.35) | 4668 ms | 4568 ms | 4660 ms | 927 ms | |
| trudido (Dart 3.9.2) | 4726 ms | 4513 ms | 4599 ms | 1069 ms | 1175 ms |
| localsend (Dart 3.11.5) | 4963 ms | 4675 ms | 4809 ms | 1106 ms | 1608 ms |

Into a standby (the default), the fixture's first frame went from 3664 ms to 297 ms (medians of 6, load 30-70).

The first launch ("1st" above) followed: a link no longer waits for Metal to compile (rendering.md "GLES", "A link does
not wait for Metal"), so the programs' shaders compile ten at a time and only a draw waits for its own. (A shader Metal
refuses then links, with an empty info log and a `glValidateProgram` that succeeds, and fails its draws.) Medians of
interleaved launches from an empty `cache/shaders`, before against after, same machine:

| Launch | before | after | runs, load |
|---|---|---|---|
| fixture release, `APKSIM_STANDBY=0` | 4357 ms | 1165 ms | 6, 36-39 |
| localsend, `APKSIM_STANDBY=0` | 4353 ms | 1257 ms | 5, 28-33 |
| fixture release, into a standby | 3730 ms | 507 ms | 5, 14-55 |

With the programs cached the fixture took 969 ms before and 983 ms after (7 runs, `APKSIM_STANDBY=0`, load 27-28).

## Order and estimates

A, B and C's release half start at once. With one session per track: the diagnostic profile build draws its home
screen when B lands (2-3 weeks); a release build with Impeller draws when A and B both have (about 3 weeks); debug
builds and hot reload follow C's second half (3-4 weeks in); D and E start as A and B land (4-5 weeks in) and take
1-2 weeks each. WebView (F1) and real maps are outside these estimates.
