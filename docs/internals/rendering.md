# Rendering: HWUI, AGSL on Metal, GPU bitmaps, GLES

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `HwRenderer`: Android's real HWUI pipeline (CPU Skia). A window ViewRootImpl did not make hardware accelerated
  (no FLAG_HARDWARE_ACCELERATED: every window of an app targeting API 13 or lower, `android:hardwareAccelerated="false"`)
  has no ThreadedRenderer, so `updateDisplayListIfDirty` records nothing for it and it drew blank; `displayList`
  records it with `View.draw` into a node of its own while it is dirty (the views keep their software path, the canvas
  records), and HWUI draws it with the rest. Test app: `apksim://software` (`SoftwareWindowActivity`,
  `scripts/software-window-check.py`, in `ci-smoke.sh`). Dimming is one layer, drawn just under the top-most drawn window with `FLAG_DIM_BEHIND` at its `dimAmount`, as the window manager's Dimmer keeps it (issue 507). `syncAndDraw` runs on its own thread; the main thread
  waits only for HWUI's sync (the `FrameDrawingCallback`), so recording overlaps raster.
- `SharedSurface` (`surfacewatch NAME`, `native/sharedsurface.m`): after `SimWindow.present`, the frame is copied into a free surface of a ring of four IOSurfaces whose Mach rights went to a host on the same Mac; the host's client is `native/surfaceclient.m`. The raster thread only copies and queues: a writer thread sends. A surface is reused only after the host's `r SEQ` and while no process has it in use; otherwise the frame is dropped and the writer asks for the screen again after 8 ms, backing off to 250 ms, until a surface is free. A watch the instance ends (host not reading, ring refused) closes its connection. docs/shared-surfaces.md.
- `gpu/`: AGSL → Metal. `AgslTranslator` puts uniforms and functions in one MSL struct. `TrackedRuntimeShader`
  renders on the GPU one frame ahead (`submit`/`collect`) and is drawn as a BitmapShader; a shader not drawn for a
  second has its frame collected by `sweep` (each one left behind mid-animation held a full-size Metal texture for
  good: the owner's app grew ~16 MB per visit to a shader screen). One shader drawn at several places in a frame (a
  shared RuntimeShader whose uniforms change between cards) gets a slot per draw site, keyed by the RenderNode and
  its draw's order in the frame, each with two bitmaps (HWUI may still be drawing the last frame's); past 32 draw sites
  of one shader in a frame, and in test runs past 32 draws (no frame boundary moves slots on), HWUI's CPU shader
  draws the rest. A software Canvas (`Canvas(bitmap)`) draws at once and shares one bitmap per shader; a Picture's canvas,
  which records for later, goes to the CPU. A node that does not clip to its bounds is not clipped to them (a glow past
  a card's edge), but a clip the app set inside it still bounds the shaded area (a clip that contains the node's
  bounds, mapped back through the canvas matrix, counts as none); strokes are padded by half their width times the miter limit or sqrt(2) for square caps.
  Self-test `shared+bleed shaders` (three unclipped cards of one shader): mean 0.144 max 2 against HWUI's CPU, the
  bleed edges' sampling. `uniform shader` inputs
  become textures (`AgslChild`: bilinear, transparent outside, as Skia samples an effect's input).
  `GpuRenderNode` (Compose's graphicsLayer nodes) runs `createRuntimeShaderEffect(shader, "content")` on Metal:
  the app's drawing goes into a separate content node, which `HwRenderer.draw` (`beforeSync`, before HWUI syncs)
  rasterizes every frame with its own HardwareRenderer, uploads, shades, and records into the layer as a bitmap.
  Anything it cannot do goes to HWUI's CPU effect as before. `-Dapksim.cpuLayerEffects=true` turns it off for A/B
  runs; `-Dapksim.effectSelfTest=true` compares it with HWUI's CPU result at startup (log: mean diff under 0.12),
  alone and inside a parent as scaled, rotated and nested layers. `shaders` reports `rasters` (open content
  rasters) and `discards`. Memory freed only at GC: HotSpot does not count native memory (Bitmap pixels, renderers)
  towards collecting as ART does, so free native-backed objects eagerly where the code knows they are done.
  `GpuBitmaps`: every `drawBitmap` recorded into a RenderNode (`ShadowGpuRecordingCanvas`, a shadow of
  BaseRecordingCanvas and RecordingCanvas: framework Views such as ImageView and BitmapDrawable backgrounds, Compose's
  drawImage, app code; the src/dst Rect(F), x/y and Matrix overloads) that scales a filtered bitmap onto whole device
  pixels (canvas and Matrix scale+translate only) gets a copy already that size, resampled once on the CPU
  (`GpuNative.resampleCpu`, bilinear in float matching Skia; Metal in 0.95 and earlier), which HWUI then blits 1:1; Skia's CPU bilinear was most of a map screen's frame, and of a 2560x1600
  tablet screen with a full-screen background (raster ~36 → ~2.3 ms, test app `apksim://bitmaps`). Copies are cached
  (96 MB, LRU), and so are the uploaded originals (their own 96 MB); no table holds a Bitmap itself (copies are keyed
  by Skia's process-wide generation ID), so an app drawing a new bitmap every frame keeps nothing alive. They are made for every size asked for in the frame a bitmap is first drawn (a View records its
  background once and HWUI redraws that recording every frame, so it is never asked for twice), then only for a
  size asked for again within 8 frames, so zooms and per-frame content (video) stay on the CPU after their first
  frame. sRGB ARGB_8888 only (other colour spaces and configs stay HWUI's, counted under `config`). A draw off whole pixels is left to HWUI, except a big one (256K device pixels or more: a full-width
  CENTER_CROP header, 1782 x 1002.4) which is snapped to the pixel grid, edges moving half a pixel at most and the size by under 0.2% (for the clipped CENTER_CROP case maxDelta 4 of 255
  against HWUI's own sampling; an unclipped fractional edge becomes a hard one; raster 8.3 → 2.2 ms on `apksim://bitmaps?header=1` in landscape, issue 491;
  `-Dapksim.gpuBitmapsSnap=false` keeps them HWUI's). A copy dropped from the
  cache stays alive in display lists still drawing it. `-Dapksim.gpuBitmaps=false` turns it off; `shaders` shows
  hits and why draws went to HWUI (`small`, `config` by Bitmap.Config, `new`, `budget`, `unaligned`). Metal targets
  are linear (buffer-backed, pooled): reading back a tiled texture made the CPU untile it, ~3 ms per full screen.
- `gpushader.m` & `AgslCpuCompiler`: Metal compute pipelines (`MTLComputeCommandEncoder`, `apksim_kernel`) are the
  default for translated AGSL, writing packed BGRA straight to shared `MTLBuffer`s (`POOL_MAX = 4`, avoiding
  `MTLRenderCommandEncoder`'s ~115 MB Apple Silicon TBDR parameter buffer; ~77-80 ms first shader draw, `nativeTrimPools()`
  releases pools and sets `queue = nil` on idle to drop Metal graphics memory to 0 B). Opt-in `-Dapksim.agslCpu=true`
  on Apple Silicon macOS (outside `apksim beam`) instead compiles the APK's AGSL shader text to native code via
  `clang++` (`AgslTranslator.translateCpu` produces a zero-header 4-wide NEON C++20 `.cpp` file compiled to a `.dylib`
  in the process's private temp directory, unlinked immediately after `dlopen`, with output discarded unless
  `-Dapksim.agslCpu.log=true` so the 10 s `waitFor` timeout covers the whole call; the token filter is a syntax guard,
  not a security boundary). That trades ~310-730 ms on first shader draw (macOS `dlopen` syspolicyd scan on a fresh dylib) for
  **0 B** Metal AGX driver memory (~95 MB lower active shader footprint). `collectView`/`releaseHandle` expose zero-copy
  buffer views to `TrackedRuntimeShader` and `GpuRenderNode` (no persistent 4.5 MB scratch `DirectByteBuffer`s);
  `TrackedRuntimeShader$Slot` double-buffers lazily (only allocating `bitmaps[1]` when `HwRenderer` is still
  rasterizing the prior frame) and drops stale/idle bitmap references for GC.
  `GpuBitmaps.scaled` uses `GpuNative.resampleCpu` (CPU bilinear matching Skia/Metal texel centers) so bitmap-only and
  video screens never initialize Metal's ~76 MB AGX driver context or upload `SOURCES` textures (budget 32 MB), and
  drops its direct scratch buffers via `DirectBuffers.free` (`Unsafe.invokeCleaner`, guarded by `SCRATCH_LOCK`) after 2
  idle frames. `ShadowSimMediaCodec$Decoder` uses a 2-bitmap pool, sizes default input buffers from `w * h`, drops
  pooled bitmap references without recycling in `close()` (so attached views keep their last published frame), and frees
  `rgba` and `input` via `DirectBuffers.free` under per-buffer locks.
- `gl/`: GLES20/30 and EGL14 on a real GLES (ANGLE) for offscreen rendering in test runs (see "GLES").

## GPU fallbacks and shader profiles

`GpuFallbacks` counts one decision to use HWUI per rejected paint draw, filtered bitmap scale or
effect installation, plus a GPU layer giving up at sync. A display list played again without being
recorded makes no new decision. Empty draws, unfiltered and 1:1 blits and the disabled bitmap path
never try to scale. A shader that never compiled counts on each use. Reusing a GPU result is a hit.
`ShadowGpuRenderEffect` tags blur and chain effects on the effect itself, so an unused one adds nothing.
`ShadowGpuRenderNode` counts changes on plain nodes (including View.setRenderEffect) as `layerPlainNode`.
`GpuRenderNode` counts its own changes, including a CPU effect pending a new recording (`layerWaiting`).
The existing bitmap report groups source upload failures and source budget misses with the copy budget.
The new counts split out `bitmapSource` and `bitmapBudget`. Totals and affected frames include
deliberate CPU choices, such as small icons (`bitmapSmall`), waiting for a repeated size or content
(`bitmapNew`), and `shaderDisabled` on Linux. Use the reasons and frame times together to spot regressions.

Only a rejection takes the counter lock. After beforeSync, one volatile read tells whether there was
work to count for that frame. `frames` reports the interval, `shaders` the totals and `stats` their sum.
Decisions made between syncs (including offscreen draws on workers) count toward the next sync in
the interval. A read before that sync gets the reasons but no affected frame. `selftest gpu` records
a gradient input and a small scale, sets blur and chain effects and a View effect, and checks the counts.
The test's own decisions are visible in the reports.

On Mac, `--jvm -Dapksim.prewarmShaders=record` saves the AGSL sources with positive GPU runs on
normal Host exit. Closing the window and `quit` save the profile. `quit fast` bypasses Host.exit,
and crashes and nonzero exits skip the save. `ShaderProfile` replaces `metal-shaders-v1` in the APK cache atomically (last writer
wins). Most runs first, ties by source, at most 32 programs, 65535 modified UTF-8 bytes each and
256 KiB total. No uniforms, input textures or native code. The source determines the descriptor
(entry points, math mode and BGRA format fixed in gpushader.m). With `=true`, Host validates the
sources as RuntimeShaders and runs this build's translator and compiler before starting the first
activity. A miss compiles on demand as usual. No profile work by default, on Linux or in snapshot mode.

Test app, headless Mac, cold JVM, interleaved three-second Shader tab samples (2026-12-19).
Three runs on the parent averaged 120.0–120.1 fps, p95 10.4–11.8 ms. Three with counters averaged
119.6–120.0 fps, p95 11.2–11.6 ms. Four with the one recorded pipeline prewarmed averaged
120.0 fps, p95 10.3–11.2 ms. Warming took 25–26 ms before the first activity. From sending the tap
to observing a GPU run via `shaders`, 53–67 ms warmed and 70–117 ms on demand. Small samples on a
busy machine, including control and scheduling delays. No claim of a steady-state speedup.

## GLES (offscreen)
`dev.apksim.gl`: android.opengl.GLES20/GLES30/EGL14 on a real GLES 3 in test runs (or `-Dapksim.gles=true`), for
code that renders into a pbuffer and reads it back. ANGLE on Metal from `work/runtime/gles` or the Android SDK's
`emulator/lib64/gles_angle` (`-Dapksim.gles.dir` to choose), the system's libEGL/libGLESv2 on Linux (the image has
Mesa's llvmpipe with `EGL_PLATFORM=surfaceless`: pbuffers, no display server), called through the JDK's foreign function API (hence `--release 22`). `ShadowSimGLES20/30` are generated by
`scripts/gen-gles-shadows.py` from the framework jar's signatures, mapping Java to C as Android's bindings do
(array+offset and Buffer arguments are pointers, an int where another overload has a Buffer is a buffer-object
offset, GLsizeiptr widened to 64 bits); `ShadowSimEGL14` is by hand, and a window surface is a pbuffer of its size
(nothing presents GLES to the Mac window). So `eglChooseConfig` asks the real EGL for pbuffer configs where the app asked
for window ones or named no surface type (EGL's default is windows), and drops `EGL_RECORDABLE_ANDROID`: Mesa's
surfaceless platform has no window configs, and WebRTC's `EglBase.create()` threw "Unable to find any matching EGL
config" in every journey that showed a live camera. On a Mac `eglGetDisplay` asks for ANGLE's Metal display
(`eglGetPlatformDisplayEXT`): the default one is desktop OpenGL (CGL), which remembers the threads its one context is
current on by the thread's address and is never told that a thread ended, so a new thread at an old address was taken to
have the context and its `eglCreatePbufferSurface` wrote through freed memory (`rx::PbufferSurfaceCGL::initialize` in
the crash report). ExoPlayer's placeholder surface has a thread per player, and a suite of players died at a random
one; `GlesTest` makes pbuffers on 180 threads in turn.
Since the Flutter work (flutter.md, track A) the library is loaded, and every call made, by the native loader
(`native/egl_angle.c`, `native/gles_procs.c`): `Gl.Native.open` loads it with the search above (the first caller's
choice stays, whether Java or an app's native EGL), `Gl.Native.proc` gives the same functions an app's native code
imports, so both share one library, one display and the lock below. Native `eglGetDisplay(EGL_DEFAULT_DISPLAY)` is the
same Metal display; the library's own `eglGetDisplay` is never called on a Mac (before `eglInitialize` it gives the
platform display desktop OpenGL's attributes). On that Metal display a pbuffer's `eglQuerySurface` size and a context's
first viewport are 0x0 although the pbuffer has its storage: egl_angle.c answers the sizes it made the pbuffers with and
sets the first viewport and scissor box (flutter.md).
ANGLE's Metal display has a race of its own: its sampler states (`rx::mtl::StateCache::getSamplerState`) are in an unlocked
map that all its contexts share, and a context's first `glClear` puts one there. Two threads doing so at once freed
the empty map's static table ("pointer being freed was not allocated", signal 6) or wrote past the new one (SIGSEGV): `GlesTest` died so
once in 116 runs of the suite, less than half a second after its process first used GL. So on a Mac every call into the library is made one at a time (a lock in
egl_angle.c, around each function `Gl.call` and an app's native code reach; until track A it was `Gl.call`'s own), but waits
without it: `glFinish`, `glClientWaitSync` and `eglClientWaitSync` flush under the lock and then wait outside it (the flush can use those maps
too). Measured 2026-12-20 with three threads that clear at once on a new display, through `Gl`, 60 rounds a process, old and new interleaved:
22 of 500 processes died before, 0 of 500 after. In C, with GuardMalloc (`DYLD_INSERT_LIBRARIES=/usr/lib/libgmalloc.dylib`), one round a process: 38 of 100 without a
lock around `glClear`, 0 of 100 with it. `scripts/check-gles-race.sh` (by hand, on a Mac) runs the first of these (0 of 150 with the lock in
egl_angle.c, 2026-12-21). Not done: `eglWaitClient` and `eglWaitGL` keep the lock, for as long as ANGLE waits in them (not measured); `glReadPixels` holds the lock while it waits for the GPU, so other GL threads wait too,
and so does a `glFlush` (also the one before `glFinish`) after a `glWaitSync` on a fence whose context has not flushed it: ANGLE gives up on that after 5 s,
with or without the lock, but with it an unrelated context's `glClear` waits those 5 s too (without it, it returned at once). On Linux Mesa is called without a lock.
macOS stops writing a program's crash reports when there are many of them (that run's abort left none): what it found is then only in the unified log
(`/usr/bin/log show --predicate 'process == "ReportCrash"'`: "ASI found", "Log limit exceeded").
Without a library the shadows fall back to Robolectric's stand-ins.
Native `glGetString` (issue 811) is the library's (gles_procs.c), which answers for the thread's current context
whoever made it current. With Robolectric's stand-in EGL there is none: `ShadowSimEGL14` binds the requested ES
version on a make-current (`Gl.current`, `jnigraphics.c` `gl_stub_string`), and only GL_VERSION is known, labelled as
a stub. macOS's desktop GL entry points assume a CGL context and crashed on this call: `bionic_lookup` keeps the
gl* names the shim lacks (GLES 1's) out of desktop GL. `GlesTest` compares the Java and native version strings on a
pbuffer and checks unbinding.
The legacy `javax.microedition.khronos.egl.EGL10` (`EGLContext.getEGL()`) works too (issue 574): apksim.jar carries its
own `com.google.android.gles_jni.EGLImpl` and `EGLContextImpl` ahead of the framework's (that jar's EGLImpl is not
instrumented, so its natives cannot be shadowed, and its class initializer, like GLImpl's, called one nothing
implements: touching EGL10 ended the app). EGLImpl is EGL10 over `android.opengl.EGL14`, so a real EGL where
`ShadowSimEGL14` has one and Robolectric's stand-ins otherwise; a window surface is EGL14's pbuffer (512 square for a SurfaceTexture: its
default buffer size is not read). Not done: pixmap surfaces, `eglCopyBuffers`, `EGLContext.getGL()` (null; the GL10/GL11 interface). `GlesTest`
renders through it.
GLSurfaceView (issue 898) runs its own code on `ShadowSimSurfaceView`'s surface in running instances: the GL thread makes
its context when the surface comes up, and the renderer's three callbacks run, through onPause and onResume. Without
`--gles on` that is Robolectric's stand-in GL: calls are accepted and nothing is drawn, and **the view stays blank**. With it,
ANGLE or Mesa draws into a pbuffer of the window's size, and **each `eglSwapBuffers` of a window a view shows or an ImageReader
reads is read back into that consumer's native window** (issue 900; "Java EGL into a window" below). For it:
- `eglSwapBuffers` of a window a view shows (a SurfaceHolder, or the Surface or SurfaceTexture of a SurfaceView or
  TextureView) waits for the display (`awaitDisplay`, the instance's `--max-fps`): a pbuffer's returns at once, so a
  view in its default continuous mode would keep a core busy. A video encoder's, an ImageReader's or a lone
  SurfaceTexture's does not wait, nor does any in a test run.
- The stand-in's configs answer `eglGetConfigAttrib` with what `eglChooseConfig` was asked for, and as a device's do about
  the surface type, ES versions, id and buffer size (`standInAttribute`). On a real EGL a pbuffer config says it draws
  into windows too, as it does here. A context without a
  client version is made (GLSurfaceView's defaults for both failed: "No config chosen", then a NullPointerException).
- A config chosen for an alpha size of exactly 0 says it has none. ANGLE's all have alpha, and GLSurfaceView's default
  chooser takes only one without.
- Test runs keep Robolectric's SurfaceHolder, so there no surface comes up and the renderer is not called.
- Not done: `EGLContext.getGL()` is null, so an OpenGL ES 1 renderer that uses its `GL10` argument fails.
`scripts/replaced-class-check.sh`.

## SurfaceViews' frames (native producers)
A Surface that ELF code asks `ANativeWindow_fromSurface` for gets a window (`native/nativewindow.c`) with a queue of three
buffers and the consumer the Java side found for it (`dev.apksim.surface.Surfaces`: the SurfaceView or TextureView whose
SurfaceTexture the Surface was made from, `VideoSurfaces.textureOf`). A buffer is an IOSurface on the Mac, 'BGRA' always, which
Core Animation shows and ANGLE wraps as it is; `ANativeWindow_lock` gives the app memory in the window's own format (RGBA,
RGBX or 565) and `unlockAndPost` converts it into a free buffer, so no format is shown differently from a device. A SurfaceView's
window is RGB 565 until its holder is asked for another format (`SurfaceHolder.setFormat`; the default of a device's SurfaceView, and
the one Flutter's software rasterizer needs: it draws only 565 and RGBA_8888 and left the window empty with RGBX); a TextureView's is RGBA.
- **A SurfaceView's frames are not drawn by HWUI.** The view punches a hole in its window's frame (`PorterDuff.CLEAR`, its
  bounds from `getLocationOnScreen`; none for `setZOrderOnTop`) from its first queued frame on, and `simwindow.m` shows the
  producer's latest buffer as a CALayer under the app's frame (above it for `setZOrderOnTop`). The first view moves the app's
  frame into a layer of its own (`appLayer`; before that it is the root layer's contents, so an app with no native window pays
  nothing). The layer's contents are the IOSurface, with nothing copied per frame; `nativePresent` of the app's frame is as it was.
  A hidden (INVISIBLE or GONE) view keeps its last frame on screen: not done.
- **A TextureView's frames** are copied on each queue into one of three ARGB Bitmaps and published as the view's picture
  (`VideoSurfaces.publish`), so HWUI draws them with the view's transform and alpha; one copy, plus one into memory of the
  window's own so Java reads it after the window's lock is let go.
- **Captures compose.** `shot`, `Host.screen()`, `shot --skin`, headless `record` (the AVI), `FrameStream`, `SharedSurface` and the flight
  recorder take the app's frame over the views' latest buffers (`Surfaces.compose` over `nativewindow_compose`: the views below, then
  the frame, then the views above; nearest-neighbour when a buffer is not the view's size) as the frame is rasterized or read;
  with no native producer `WindowLayers.composing()` is false and nothing of it runs. The window's own `record` blends the layers
  in `recordFrame` (simwindow.m; a producer's present asks for it through the presenter's RECORD call, made after the window's
  lock is let go: copying and encoding a frame must not hold up the main thread's layout). A producer's frame after the first
  never redraws the app: the first one has the view punch its hole, and later ones reach `MjpegRecorder`, `FrameStream`,
  `SharedSurface` and the flight recorder through `HwRenderer.recapture` (thread `apksim-recapture`), which composes the app's
  latest frame (`current`, under `frameLock`) with the new one. Frames that arrive while one is composed are taken together. The
  app's frames, `frames` and `fps` do not change with a capture on (the Flutter fixture's `/animation`, which queues a frame
  every 16 ms into a still SurfaceView: 0 app frames in 5 s with and without a headless `record`). `shot --display` and `wshot` read the window's layers, where the views are layers of their own;
  `shot --display`'s sublayers are ordered as well as given a zPosition, since `renderInContext` follows the order.
- `video` ends its first block with `nativewindows windows=N buffers=M [id=.. kind=.. WxH format=.. buffers=.. refs=.. frames=..
  placed ..]` (then ` hardwarebuffers=K` while AHardwareBuffers live, which `buffers` does not count); a window is freed when its view lets go of the Surface (`onDetachedFromWindow`, `releaseSurfaceTexture`) and the app
  has dropped its references (`scripts/nativewindow-check.py`).
- A producer that queues faster than the window server lets go of buffers waits up to 100 ms in dequeue (`IOSurfaceIsInUse`).
- **An ImageReader's Surface** gets a window of kind `ImageReader` (`ShadowSimImageReader.getSurface` notes which reader a Surface
  belongs to; `Surfaces.register` finds it there). Each queued buffer is copied as RGBA into the reader's next `Image`
  (`ShadowSimImageReader.offerWindowFrame`: the plane's rows, pixel stride 4, the reader's `maxImages`, `OnImageAvailableListener` on
  its handler); the window's buffer goes straight back to the free ones, so a producer never waits on an app that keeps its Images. When
  every buffer is taken the oldest Image not yet acquired makes room, and if the app holds them all the frame is dropped.
  RGBA_8888 and RGBX_8888 readers get planes, PRIVATE ones Images without (as the camera's) that still hold the pixels for their
  `HardwareBuffer`, YUV and JPEG readers none from native code. `Image.getHardwareBuffer()` is a `HardwareBuffer` that holds the
  Image's pixels (`dev.apksim.surface.HardwareBuffers`, Mac only): the
  AHardwareBuffer native code gets from `AHardwareBuffer_fromHardwareBuffer` reads them, and `Bitmap.wrapHardwareBuffer`
  (`ShadowSimBitmap`) answers an ARGB_8888 copy of what a HardwareBuffer holds (not HARDWARE-config, and later writes to the buffer are not
  seen). Closing a HardwareBuffer (`ShadowSimHardwareBuffer`) lets go of its AHardwareBuffer. A reader no native code asked a window of,
  and the camera's, are as before.
- **Java drawing into a consumer's Surface** (`dev.apksim.video.CanvasFrames`, from `ShadowSimSurface.lockCanvas`,
  `lockHardwareCanvas` and `unlockCanvasAndPost`). When the Surface is an RGBA_8888, RGBX_8888 or PRIVATE ImageReader's, or was made
  from the SurfaceTexture of a TextureView, the canvas is a software one over an ARGB Bitmap of the consumer's size (for
  `lockHardwareCanvas` too), the dirty rectangle is the whole surface, and the post delivers the frame on the posting thread: to the
  reader as `offerWindowFrame` (RGBA, R and B swapped from Skia's native order when a one-pixel probe finds it BGRA, as it is
  on the Mac and in the Linux image alike), to the TextureView as the next of three pictures
  (`VideoSurfaces.publish`, the one it shows never drawn into). Before, Robolectric's own HWUI drew such a frame into its own reader,
  whose `acquireLatestImage` then handed out Images without end on the main thread (Flutter's Texture Layer platform views hung there,
  exit 11), and a SurfaceTexture's Surface refused both calls. Any other Surface (a SurfaceView's holder, a MediaCodec or
  MediaRecorder input, HWUI's own reader) is as before, and so is a SurfaceTexture no TextureView shows (still refused); its
  `unlockCanvasAndPost` still goes through Robolectric's filter of that name, which the override would hide and which tells an
  ImageReader's listener of the frame. As a device's: the canvas has no density (`DENSITY_NONE`), a second `lockHardwareCanvas`
  throws `IllegalStateException` and a second `lockCanvas` `IllegalArgumentException`, and a released Surface gives no canvas (the
  framework's `IllegalStateException`); releasing it while locked leaves the Bitmap drawn into to the collector, and the unlock
  throws. The registry holds Surfaces and readers weakly (a reader holds its Surface), and a test run empties it between tests.
  `SurfaceCanvasTest` (an RGBA reader's planes and an empty queue after `acquireLatestImage`, a PRIVATE reader's HardwareBuffer on the
  Mac, a TextureView's `getBitmap()`, an RGB_565 reader's listener, the locked and released cases) checks it. Not done:
  `isHardwareAccelerated()` is false on the canvas, so what needs a hardware canvas (a TextureView, a hardware layer or a HARDWARE
  Bitmap inside the drawn view) draws nothing there or throws.
- **Windows on a virtual display** (`dev.apksim.VirtualDisplays`, host.md) are drawn into the display's Surface the same way.
- **Java EGL into a window (issue 900).** `ShadowSimEGL14.eglCreateWindowSurface` (EGL10 and GLSurfaceView go through it) asks
  `dev.apksim.surface.GlWindows` for the consumer's window when the real GLES is on: a SurfaceView's holder, a TextureView's
  SurfaceTexture or the Surface made of it, an ImageReader's Surface. The pbuffer has the window's size (512 square for a view not laid
  out) and the window's buffers are set to it; each `eglSwapBuffers` then does `glReadPixels` of the pbuffer (the default framebuffer
  is bound for it and restored) into a direct buffer and `NativeWindows.post` queues it, rows turned over, as a native producer's frame:
  the SurfaceView shows it as its layer, the TextureView as its picture (`getBitmap()` sees it), the reader as an Image. This stands in
  for a native EGL on the window's own buffers (track A): a copy of every frame, held to the display's rate by `awaitDisplay`. Not
  done: nothing reads when the context is not bound to the swapped surface, a window of a video encoder or a lone SurfaceTexture is
  unseen, a bound pixel pack buffer or a separate read framebuffer is not restored, and a test run (`apksim.instrument`) reads nothing
  back. Without `--gles on` (Robolectric's stand-in) nothing has pixels, so nothing is shown. `scripts/nativewindow-check.py` checks it on
  `apksim://gltexture` (a TextureView and, with `?view=surface`, a GLSurfaceView, both cleared to (0, 204, 0)): the view is green in
  `shot` and `getBitmap()`'s centre pixel is `#ff00cc00` in the log.
- **Java Canvas into a window (`Surface.lockCanvas`).** `ShadowSimSurface.lockCanvas`, `unlockCanvasAndPost` and the hardware canvas
  calls go to `dev.apksim.surface.CanvasWindows` for a Surface whose consumer is a view or an ImageReader (a SurfaceView's holder, a
  TextureView's SurfaceTexture, an ImageReader's Surface), on a Mac outside a test run. The first lock asks the registry for the
  Surface's window (`NativeWindows.openWindow`, as `ANativeWindow_fromSurface` does) and keeps it until `Surface.release`. The Surface's
  own `mCanvas` is set over one ARGB_8888 Bitmap of the window's size, kept between locks and made again when the window's size
  changes (Skia's order here is BGRA, the order of the window's buffers); `dirty` becomes the whole window, whose old content is
  there, as on a device. `unlockCanvasAndPost` copies the Bitmap's pixels into memory of its own and `NativeWindows.postBitmap`
  dequeues a buffer, copies the rows into it and queues it: the SurfaceView shows it as its layer, the TextureView as its picture, the
  reader as its next Image, as for a native producer. A second lock of a locked Surface throws `IllegalArgumentException`, an unlock of
  one not locked `IllegalStateException`, and a Surface whose consumer is gone (the post answered `-ENODEV`) refuses the next lock.
  The Canvas has no density (`Bitmap.DENSITY_NONE`, as the native lock leaves it): a Canvas over a Bitmap takes the Bitmap's, which scaled
  every bitmap drawn with another density. What a Surface keeps (the window, the Bitmap, the pixels) is a `State` its shadow holds, so it
  goes with the Surface: `release` frees it, and a Surface dropped without `release` has it freed by a `Cleaner` (thread
  `apksim-surface-cleaner`); a lock that loses a race with `release` throws `IllegalStateException`, as a device's does.
  `SurfaceHolder.lockCanvas()`, `lockCanvas(Rect)` and `unlockCanvasAndPost` are the holder's, as a device's SurfaceView does them: the
  lock catches every exception from the Surface and answers null, a Canvas is returned with the holder's lock (the device's
  `mSurfaceLock`) held until `unlockCanvasAndPost`, and the main thread takes the same lock to release the surface when the view leaves
  its window, after `surfaceDestroyed`: a render thread that does not stop there gets null or waits, and is never in a released Surface.
  `lockHardwareCanvas` on a view's Surface answers the same software Canvas: HWUI has no renderer for such a window, so an app that draws
  a `Bitmap.Config.HARDWARE` bitmap into it gets Skia's refusal. On an ImageReader's Surface it is Robolectric's, as before: its HWUI draws
  render nodes and HARDWARE bitmaps (Flutter's `PlatformViewWrapper` draws an Android view into a reader's Surface this way) and
  announces the frame to the reader's listener, but the pixels do not reach what a native consumer of that reader reads (the reader's own
  `Image`s here are Robolectric's, not the window's). A Surface no view or reader consumes, Linux (no native windows: the holder's
  `lockCanvas` is null, a Surface's throws) and test runs (Robolectric's holder; a software lock has no native implementation there) are as
  before, and in them `unlockCanvasAndPost` still runs Robolectric's own, which tells an ImageReader's listener (`ImageReaderCanvasTest`,
  with a hardware canvas); an app that never locks a canvas never loads the class.
  `scripts/nativewindow-check.py` checks a SurfaceView (`?draw=canvas`), a TextureView (`?view=texture&draw=canvas`) and an ImageReader
  (`?view=imagereader&draw=canvas`): red above and green below in `shot`, the dirty rectangle widened, the Canvas's density 0, a second
  lock refused, the first Image's pixels, and no window or buffer left after leaving the page; `?view=imagereader&draw=hardware` has the
  reader's listener called by a hardware canvas.

## Rules
- **Native memory counts towards collection** (`NativeMemory`, running instances on macOS via `phys_footprint` and on
  Linux via `RssAnon` from `/proc/self/status` plus `HeapTrim.trimMalloc()`, from 2 s after the
  first frame). HotSpot never counts a Bitmap's pixels or HWUI's buffers, which a Cleaner frees only once the Java object
  is collected: flinging the test app's `apksim://bitmaps?list=1` (a new 720x400 bitmap per bound row) reached 8.5 GB
  and stayed at 6.2 GB idle, since a scroll allocates too little Java heap to fill the 64 MB young generation. Its
  shadow of `VMRuntime` gets what `NativeAllocationRegistry` reports (every allocation of 300 KB or more, every 384th
  smaller one) and reads the footprint, at most every 5 ms; past `-Dapksim.nativeGcMB` (64; 0 off; cold launches
  only, a standby reads it at boot) above what the last collection left, a thread `apksim-native-gc` runs a young
  collection (HeapTrim's eden fill), and a full one (at most every 2 s) when the young one freed under a quarter of
  that or what young ones leave has added up to twice it. A collection that frees nothing doubles the threshold (up to
  8 times). 25 flings, two interleaved pairs (2026-12-12, cold, headless): peak 521-559 MB against 2.6-5.0 GB, idle
  after 476-512 MB against 4.8-7.3 GB, 113 fps average and p95 13.2-13.3 ms against 97-102 fps and 18-21.5 ms (the
  footprint without it is what slows frames: page faults and memory pressure). The full collections show as single
  frames of up to ~70 ms; an app that legitimately grows by 64 MB and more after its first frame (data, a picture
  cache) pays up to four of them (+64, +128, +256, +512 MB) until the threshold has doubled past its growth. `-Dapksim.nativeGc.log=true` prints each collection.
- Some apps step their shader clocks at 30 Hz on purpose (the owner's does): idle shader screens at 30-60 fps can be
  by design. Measure 120 fps on interactions or the test app's Shader tab.
- A RenderNode whose last parent goes away (removed from every renderer's tree, or its renderer destroyed) loses its
  display list in HWUI and draws nothing until recorded again. `GpuRenderNode` closes a content raster only a frame
  after the content is drawn in the screen's tree again; destroying a HardwareRenderer also deletes the display lists
  of everything it draws, so it empties its root first.
