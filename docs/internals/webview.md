# WebView: `android.webkit.WebView` over the Mac's WKWebView

An app's `WebView` shows a real page on the Mac: each one is backed by a `WKWebView` of its own in an off-screen window
of this process. WebKit renders out of process (its WebContent, Networking and GPU processes), so this process only
holds the view objects and a frame or two: about 20 MB for WebKit's code and one page in the prototype, against the
231 MB Chromium that droidsim bundles. Linux has no WKWebView: there the view stays Robolectric's stand-in and `gaps`
says so (KnownGaps `webview`). Test runs (`--instrument`) keep the stand-in as well: an app's tests may drive it, and
thousands of tests should not start WebKit processes.

This file is the design (2026-12-21) and then, as parts land, what was built and checked ("Built" at the end).
`-Dapksim.webview=false` keeps the stand-in on a Mac too (`known-gaps-check.py` uses it to see the known gap line).

## Shape

```mermaid
flowchart LR
  subgraph Android main thread
    WV[WebView] --> S[ShadowSimWebView]
    S --> P[WebPage]
  end
  P -- WebNative calls, never wait --> M[native/webview.m on the Cocoa main thread]
  M --> WK[WKWebView in an off-screen window]
  WK -- snapshots --> Q[the page's native window, B's queue]
  Q --> L[a layer of the Mac window / captures compose it]
  M -- WebHost.* callbacks --> H[WebHost: posts to the Android main thread, or the bridge thread]
  H --> P
```

- **Java, `dev.apksim.web`.** `ShadowSimWebView` (`@Implements(WebView.class)`, extends Robolectric's `ShadowWebView`, in
  SimRunner's lazy table where `ShadowKnownGaps$ShadowAnnouncedWebView` was) keeps Robolectric's behaviour, with the known
  gap announced, whenever `WebHost.available()` is false (Linux, a test run, the library not loading). Otherwise each
  WebView gets a `WebPage`: the native page's handle, the state the getters answer without asking WebKit (URL, original
  URL, title, progress, back and forward, content height, page scroll), its clients, its JavaScript interfaces and its
  window. `WebHost` loads `libwebview.dylib` at the first WebView (an app that never makes one loads nothing of this),
  receives every callback from native code and hands it to the page's thread. `WebNative` holds the natives. `SimCookieManager`
  (`RoboCookieManager` plus the mirror below) is what `CookieManager.getInstance()` answers, through `ShadowSimCookieManager`.
- **Native, `native/webview.m` → `work/runtime/libwebview.dylib`** (Cocoa, WebKit, IOSurface). Every call from Java copies
  its arguments and queues a block on the Cocoa main thread's run loop (`CFRunLoopPerformBlock`, as `simwindow.m`'s
  `onMain`: that thread runs NSApp's loop with a window and the java launcher's park loop without one), so the Android main
  thread never waits for WebKit and the order of calls is kept. Every callback into Java comes from that thread and only
  posts work elsewhere: the Cocoa main thread never waits for the Android main thread either.

## The page's window

- One borderless `NSWindow` per page, at (-20000, -20000), ordered back with alpha 0, out of the Windows menu and window
  cycling, ignoring the mouse, holding the `WKWebView` as its content view. Off screen and unordered, WebKit says
  `document.visibilityState` is `hidden` and runs no `requestAnimationFrame`; ordered, with the window occlusion detection
  of the view turned off (`_setWindowOcclusionDetectionEnabled:`, SPI, called only when the view answers it), the page is
  `visible` and animates. With no NSApp yet (headless) one is made with the prohibited activation policy; `simwindow.m`
  sets its own policy later when a window opens.
- The view's frame is the WebView's size in CSS pixels (device pixels / density) and its device scale factor is the
  density (`_setOverrideDeviceScaleFactor:`, SPI), so `window.innerWidth` and `devicePixelRatio` are a device's and a
  snapshot is the view's size in device pixels whatever the Mac's screen. The prototype: 411 x 891 points at 2.625 gave
  a 1078 x 2338 snapshot.
- `WKWebsiteDataStore.nonPersistentDataStore`, one per process: nothing of the app's pages is written under the Mac
  user's Library (WebKit's processes are outside the launcher's sandbox and would write there), and nothing survives the
  process (cookies and storage are not kept across launches: not done).
- `customUserAgent` is `WebSettings.getUserAgentString()`, sent with each load. The default user agent is a device
  WebView's: `Mozilla/5.0 (Linux; Android <release>; <model> Build/<id>; wv) AppleWebKit/537.36 (KHTML, like Gecko)
  Version/4.0 Chrome/130.0.6723.102 Mobile Safari/537.36`, the version of the stand-in provider package
  (`InstallState.standInWebView`); Robolectric's default is Android 4.0.3's.

## Frames: through track B's window layers

A WebView is to the screen what a SurfaceView is (docs/internals/flutter.md "Surfaces after B0's no-go"): its pixels come
from a producer outside HWUI, they are a layer of the Mac window under a hole the view punches in the app's frame, and
captures (`shot`, `record`, `FrameStream`, headless runs) compose them on demand. Its layer is stacked among the
SurfaceViews' as the views are drawn (rendering.md "SurfaceViews' frames"), so a SurfaceView behind it stays behind and
one drawn over it covers it. On a device the page is part of the window, over every SurfaceView but those drawn after it.

- `WebPage` makes a `SurfaceTexture` attached to the WebView (`VideoSurfaces.attach`), a `Surface` over it, and asks
  `NativeWindows.openWindow` for its native window; `Surfaces` counts a WebView's surface as a SurfaceView's (kind
  `SurfaceView`: placed, composed and reported the same way). `ShadowSimWebView.onDraw` calls `Surfaces.drawn` (the hole
  and the place) once a frame was queued, and fills the view with its background colour (white unless
  `setBackgroundColor`) before that, as a device's WebView does until the page paints.
- `webview.m` is the producer: `takeSnapshotWithConfiguration` (7 ms for a phone-size page in the prototype, mostly in
  WebKit's processes), drawn on a serial queue into a buffer from `apksim_window_dequeue` (an IOSurface; the functions
  are found with `dlsym`, libelfloader being loaded by `NativeWindows`), then `apksim_window_queue`. A snapshot equal
  to the last queued one is cancelled, not queued.
- **When it snapshots.** Only while the page is active (attached, visible, its window shown: `setActive`). For 1 s after
  anything that may change the page (a load, a navigation event, input, `evaluateJavascript`, a bridge call, a resize, a
  message from the page's script that the DOM changed or an animation or transition started) snapshots run back to back,
  at most one per 8 ms; then every 250 ms for 5 s, then once a second. An idle page so costs one snapshot a second and a
  compare.
- Not done: the window path could show the live `WKWebView` instead of snapshots (no copy, every page frame); a WebView
  with a transparent background shows the window's black under the page, not the views behind it (a SurfaceView's hole
  is opaque); a WebView moved by a scroll of its parent keeps its last place until it draws (as a SurfaceView).

**A view drawn into a Bitmap** (a canvas whose `isHardwareAccelerated()` is false) gets the background and the latest
frame painted into it instead, with no hole and no layer: see "Flutter's webview_flutter".

## Input

Coordinates reach native code in CSS pixels of the page (the view's local pixels / density).
- **Touch** (`onTouchEvent`): a touch that stays within the touch slop is a click at its end (mouse down and up, the
  click count 2 for a second tap within 300 ms and 20 CSS pixels); one that moves past the slop scrolls: scroll-wheel
  events in pixel units at the finger's position (so the element under it scrolls, an inner `overflow: scroll` box
  included), the finger's own deltas, and on release a fling with the `VelocityTracker`'s speed, decaying in native code
  (by 0.95 each 120th of a second, until under 20 CSS pixels a second or 3 s) at 120 Hz, as plain wheel events (no
  momentum phase). A mouse down is never sent before the gesture is known, so a scroll never
  starts a text selection. The first touch asks the view for focus. Not done: touch events in the page (`touchstart`;
  pages get mouse and pointer events of type `mouse`), long press, pinch zoom, text selection handles.
- **Wheel** (`onGenericMotionEvent`, `ACTION_SCROLL`: the `wheel` command, a Mac trackpad): scroll events at the pointer.
- **Keys and text** (`dispatchKeyEvent` while focused, and `onCreateInputConnection`'s `commitText`): printable
  characters go in with `insertText:`; Delete, forward delete, Enter, Tab, Escape and the arrows as key-down events with
  the Mac's key codes. NSEvents are made with the page window's number and sent to the view itself (`mouseDown:`,
  `scrollWheel:`, `keyDown:`); a scroll event comes from `CGEventCreateScrollWheelEvent`, whose location is the point in
  window coordinates, since such an event has no window. In the prototype a click focused an `<input>` and typing filled
  it without the window being key; the events were trusted (`isTrusted`).
- The page tells Java when an editable element gains or loses focus (the injected script), so `onCheckIsTextEditor`
  answers as a device's does and the soft keyboard (`keyboard`) shows.

## JavaScript

- `evaluateJavascript` answers the result as JSON (as Android does: a string comes back quoted, `undefined` as `null`)
  to its callback on the main thread; WebKit's result objects are turned into JSON in `webview.m`.
- **`addJavascriptInterface`, synchronous.** An injected user script (at document start, every frame) defines
  `window[name]` with one function per public method of the object (annotated `@JavascriptInterface` when the app targets
  17 or later), each calling `prompt()` with a marker and the call as JSON. WebKit's `prompt` waits for the UI delegate's
  completion handler, which is what makes the call synchronous for the page: `webview.m` hands the call to
  `WebHost.bridgeCall`, which runs the method on a `HandlerThread` named `apksim-webview-bridge` (a device runs them on a
  JavaBridge thread, not the main one, and that thread has a Looper, so an interface may make a `Handler`) and answers
  through `WebNative.bridgeReturn`. The stubs keep the page's own `window.prompt` from when the script runs, so a page that
  replaces it later does not break them. Arguments convert as far as Chromium's Java bridge does: a number to a numeric
  primitive or its box, and to a `char` as the character with that code; a boolean to a boolean; a string to a `String` or
  `CharSequence`; null to a reference. Choices, where its rules were not found: a string for an `Object` parameter stays
  a string; JS objects, arrays and other values for an `Object` or other reference parameter are null, and arrays are
  not converted to Java array parameters (null). A String, primitive or null comes back. An interface added
  appears at the next load, as on a device: `WebPage` copies the interface map when native code reports the commit (on the
Cocoa thread, before the page's scripts can run), and a call is answered from that copy, so a raw `prompt` marker for an
interface added since is "not found". A `char` an interface method returns is its code, a number, as Chromium returns it. Prototype: 55 ms round trip with a 50 ms delay on the Java side.
- `console.*` reaches `WebChromeClient.onConsoleMessage` (a script message handler); if it is not consumed it is logged
  as a device's is (`chromium` tag, `[INFO:CONSOLE(line)] "message", source: url (line)`).
- `alert`, `confirm` and other `prompt`s reach `onJsAlert`, `onJsConfirm`, `onJsPrompt` with a `JsResult`; with no
  client, or one that returns false, they are answered at once (OK, false, null): no dialog is shown (not done).
- `setWebContentsDebuggingEnabled(true)` makes the pages inspectable from Safari's Develop menu (`inspectable`).

## The store's keeper view

Loads wait for the cookie operations before them, so a completion that never comes would leave every later WebView
blank. That was seen (2026-12-24, one Mac with a locked screen and a high load): after the last page was destroyed, the
next `setCookie` or `removeAllCookies` got no answer, in the test app's page opened again 10 s later and in Google's
add-account screen opened twice. It was not seen again the next day at a low load, and the cause is not known. Two
guards, both in `webview.m`:

- An operation that has no answer in 10 s is given up (`kCookieSeconds`): a line in the log, and the loads go on, at
  once from then on until the store answers again. A `removeAllCookies` or `removeSessionCookies` whose list of cookies
  comes later removes nothing. `onPageFinished`, which waits for the store's cookies, waits no longer either. The app's
  cookie callbacks do not come from the store (`SimCookieManager` calls them). `scripts/webview-check.py` loses one
  answer, then every one (`APKSIM_TEST_DROP_COOKIE_ANSWER=1`, `=all`), and waits for the page.
- When a page is first destroyed, one more `WKWebView` is made and kept for the process: an empty document in an
  off-screen window of its own (`keepStoreAnswering`), one more WebKit content process (about 12 MB). On the Mac where
  the answers stopped, keeping the old view in its window also answered; an empty view with no document, or one in no
  window, did not.

## Navigation and the clients

| WebKit | Android |
| --- | --- |
| `decidePolicyForNavigationAction`, main frame, not a load the app asked for | `shouldOverrideUrlLoading` on the main thread; WebKit's decision waits for the answer |
| `didStartProvisionalNavigation` | `onPageStarted(url, null)`, progress 10 |
| `estimatedProgress` (observed) | `onProgressChanged` |
| `didCommitNavigation` | `doUpdateVisitedHistory`, `onPageCommitVisible` |
| `title` (observed) | `onReceivedTitle` |
| `URL` changes within a document (pushState, fragments) | `doUpdateVisitedHistory` |
| `_webView:navigation:didSameDocumentNavigation:` (SPI), a fragment move | `onPageFinished` too, as Chromium's (not for pushState); Google's sign-in ends by moving to `#close` |
| `didFinishNavigation` | `onPageFinished`, progress 100; the store's cookies are read first, so `getCookie` there has the load's |
| `didFail(Provisional)Navigation` | `onReceivedError` (Android's `ERROR_*` code for the NSURLError), then `onPageFinished` |
| `decidePolicyForNavigationResponse`, a response WebKit cannot show | `DownloadListener.onDownloadStart`, and the load is cancelled |
| `createWebViewWithConfiguration` (`window.open`, `target=_blank`) | loaded in the same view (`setSupportMultipleWindows(false)`, the default) |
| `webViewWebContentProcessDidTerminate` | `onRenderProcessGone` |

`canGoBack`, `goBack`, `goForward`, `reload`, `stopLoading`, `getUrl`, `getTitle`, `getProgress` answer from the state the
callbacks keep. The back-forward list (`copyBackForwardList`, `canGoBackOrForward`, `getOriginalUrl`) is WebKit's own: each
HISTORY event carries its index and items (`{"index": i, "items": [{"url", "original", "title"}]}`) and `WebPage` takes the
list from it, so a page's own `history.back()` adds no entry. Back, forward, reload and non-GET navigations (a form's POST)
are not asked through `shouldOverrideUrlLoading`, as on a device. `loadUrl` with `javascript:` evaluates it. `loadData` without a base URL loads
the data as `data:` would (no origin); `loadDataWithBaseURL` with `text/html` is `loadHTMLString:baseURL:`.

Not done: `shouldInterceptRequest` (WebKit cannot intercept http(s) loads of its own; `WebViewAssetLoader` apps get
nothing), `file:///android_asset/` and `file:///android_res/` URLs, `onReceivedHttpError`, `onReceivedSslError`,
HTTP authentication, `WebMessagePort`s, `postWebMessage`, geolocation, file choosers, full-screen video, `WebView.getScrollY`
(the page's scroll is answered by `computeVerticalScrollOffset` and `canScrollVertically`, not by the view's own scroll),
printing, accessibility (`nodes` does not see into the page), saving and restoring state.

## Appearance

A page's `prefers-color-scheme` is the app's, not the Mac's: dark when the view's theme says it is not a light one
(`android:isLightTheme`), else by the night mode of its configuration, as a device's WebView decides it for an app that
targets 33 or later. It follows a configuration change (`appearance` command). Checked: with the test app's light theme,
example.com shows light where the Mac is dark.

## Cookies

`CookieManager.getInstance()` is a `SimCookieManager` over the WebKit store of the process.
- **Before WebKit is loaded** (the app's first WebView) it is Robolectric's store, and what the app sets goes into a queue
  for WebKit: by URL and cookie name (a later set replaces and moves to the end), at most 256 (the oldest go first); a
  removal drops the queued cookies. The first page replays the queue in order under the lock every cookie operation
  holds, and only then is WebKit "live", so a cookie set meanwhile cannot overtake an older one.
- **Once live** `getCookie`, `hasCookies` and the removals answer from the last list WebKit reported
  (`WKHTTPCookieStoreObserver` and `getAllCookies`, after every change of its store: a response, `document.cookie`): each
  cookie with its name, value, domain, whether it is host-only, path, Secure and expiry, matched against the URL by RFC 6265
  (domain, path, Secure, expiry; longer paths first), not by Robolectric's host comparison (which finds a domain cookie
  only for its exact host). The app's own changes since that list are laid over it: a `setCookie` or a removal shows at
  once, and stays pending until a list shows it (or ten seconds pass, for a cookie WebKit did not take), so a stale list
  does not undo it. The queue's cookies start as pending changes. WebKit is never told what it reported.
- **URLs without a scheme.** A device runs the URL of `setCookie` through `android.net.WebAddress` (Chromium's
  `CookieManagerAdapter`, `setCookieWithUrlFixup`), which gives it the scheme `http`: `setCookie("example.com", ...)` is
  `http://example.com/`, and that is what is pushed to WebKit. A Secure cookie for an `http` URL is refused, as on a device.
- `setCookie(url, value, callback)` is Robolectric's, which calls the two-argument one, so a cookie is pushed once.
Not done: cookies kept across launches.

## The network

WebKit's loads are made by its own Networking process, not by this one, so none of `docs/internals/network.md` sees them:
not the tap, not `record`/`replay`, not the conditions' rates, and not the launcher's sandbox, which denies this process's
sockets under `--no-network` but not WebKit's (checked: a page loaded under that profile). So:
- Offline (`network offline`, both radios off, `--no-network`, which the launcher now passes as `-Dapksim.noNetwork=true`)
  installs a content rule list that blocks every http(s) and ws(s) load in every page (two rules, `^https?://` and
  `^wss?://`: WebKit's rule syntax has no alternation; compiled into a store under `java.io.tmpdir`, the one folder the
  launcher's sandbox lets the process write), and a navigation it blocks is
  reported as `ERROR_HOST_LOOKUP`, `net::ERR_INTERNET_DISCONNECTED`, as a device reports one; `Net.onOfflineChange` turns it
  on and off.
- Not done: page loads in the network tap, record and replay, and the conditions' delays and rates.
- **A beamed instance has no WebKit** (`-Dapksim.beamSandbox=true`: `WebHost.enabled()` is false, so its WebViews stay the
  stand-in). It runs an APK a web site sent and promises it no access to the visitor's loopback or files, and WebKit's
  Networking and WebContent processes are outside its sandbox: a page could load `http://127.0.0.1:PORT/` and read the
  answer through `evaluateJavascript`. `apksim serve` sessions are not beamed ones and keep WebKit.

## Costs

- An app that never touches `WebView` loads none of this (the shadow is lazy, the library is loaded by the first
  `WebPage`).
- One page: about 20 MB more in this process (prototype: 1 MB before WebKit, 21-22 MB with a page loaded and snapshotted),
  plus WebKit's processes. A frame is the view's size in device pixels, in B's three buffers.

## Checks

`scripts/webview-check.py` (port 7450) on the test app's `apksim://webview`: the callbacks in order, the JavaScript
interface both ways, `evaluateJavascript`, the cookies, the page's pixels in a headless `shot` (the red block under the
white header, the blue square of Views over the page), a tap on the text field and `type`, a tap on the button, a
`swipe` that scrolls the page (the point that was red is green), a tap on a link that `shouldOverrideUrlLoading` keeps,
`?load=data`'s magenta page, `?layout=scroll`'s wrap_content WebView in a ScrollView measured as tall as its page (2300 CSS
pixels, 4600 at density 2) with the page drawn, and no native window left after `back`. `?layout=surface` (a WebView
between two SurfaceViews in a FrameLayout, one painted by native code and one with a Canvas): the page over the one
behind and under the one over it in `shot`, the same after `home` and `resume`, and after `bringToFront` of each;
`--window` runs that screen in a background window and checks `wshot` and the last frame of a window `record` too.

## Built (2026-12-21)

- `native/webview.m` (`libwebview.dylib`), `dev.apksim.web` (`ShadowSimWebView`, `WebPage`, `WebInput` for the gestures and
  keys, `WebHistory`, `WebHost`, `WebNative`, `SimCookieManager`, `ShadowSimCookieManager`), as above. `Surfaces` takes a
  WebView's surface as a SurfaceView's; `VideoSurfaces.attach`, `detach`, `bufferSize`, `format` and `NativeWindows.openWindow`,
  `closeWindow` are public for it. The page's window is RGBX_8888 (a SurfaceView's default is RGB 565).
- WebView's View methods go to its provider, Robolectric's deep proxy, which does nothing: the view measured and framed
  itself at 0x0 (the test app's page logged `at 0 0 0 0`). With WebKit, `onMeasure`, `setFrame`, `onSizeChanged`,
  `onDraw`, the touch, key and focus methods and the scroll computations are a plain View's or the page's; without it they
  stay the proxy's, as before.
- Beyond the design: `file://` URLs load with read access to their folder; a response with `Content-Disposition:
  attachment` is a download too; `window.onerror` reaches `onConsoleMessage` as an error; a stopped load, or one a
  download took, ends with `onPageFinished`, not an error. WebKit sets the view's `title` while it parses but tells its
  observers after `didFinishNavigation`: the end of a load reads `document.title` first, so `onReceivedTitle` comes before
  `onPageFinished` as on a device.
- **Checked.** `scripts/webview-check.py` passes headless: callbacks in a device's order (started, progress 10, title,
  progress 100, finished), the interface's synchronous `echo` and `add`, an unannotated method hidden, `console.log`,
  `evaluateJavascript` answering `"Fixture|42"`, both cookies in `document.cookie` and in `CookieManager`, the page's
  pixels composed under the header and the square of Views, a tap and `type hello` into the field, a tap on the button, a
  link kept by `shouldOverrideUrlLoading`, a swipe scrolling the page (114 CSS pixels), the window freed after `back`,
  and `loadData`'s magenta page. In the window (`--window background`): `wshot` shows the page, typing and a swipe
  (the page scrolled 404 CSS pixels with the fling) the same; 33 page frames queued over the run, the process at 146 MB
  with the page open (a machine at load 90-110).
- **Checked after the review's fixes** (2026-12-21, a machine at load 30-90): `webview-check.py` again; `https://example.com/`
  loads and renders light (the test app's theme is light; the Mac's appearance was dark), and with `network offline` or
  `--no-network` a load ends in `onReceivedError` -2 `net::ERR_INTERNET_DISCONNECTED`; `WebViewProviderTest` in a test run
  passes (the stand-in); `observer-gate.py` with CI's classes and `WebViewProviderTest`, 87 tests, the same outcome for
  each (x1.39 wall time); `known-gaps-check.py` with launches; `run-quick-checks.py` 65 of 65. Launch times of the test
  app, `bench.py 4` against the base commit, three interleaved rounds: cold first frame medians 1055, 952, 933 ms (base)
  and 946, 934, 911 ms; warm 432, 406, 388 ms and 412, 411, 402 ms. `wshot` was all black in a later window run with and
  without a WebView alike, so not the WebView's doing: the window path was checked in the first run only.
- **Wrap mode.** `onMeasure` tells native code when the height mode changes (`setWrap`): the page's layout height then
  does not follow the view's (a device's layout sizer keeps it at 0), and its content height is reported with no viewport
  floor, so a view can shrink and a page that fills its viewport (`min-height: 100vh`) does not grow it forever. When
  AT_MOST caps the content height the measured height has `MEASURED_STATE_TOO_SMALL`.
- **The slice.** Only the on-screen part of the view (its bounds inside the window and its parents' clips,
  `getGlobalVisibleRect`) has a buffer, a snapshot and a layer: a 10,000 CSS px page in a ScrollView made 822 x 20,000 px
  buffers (about 65 MB a frame, and over the texture limit). The page's window is the view's width by the slice's
  height, `WebNative.setVisible(top, height)` has native code snapshot that rectangle of the page, and the layer is
  placed at the slice (`Surfaces.drawn(surface, view, canvas, top, height)` punches the hole; `Surfaces.placed` moves the
  layer alone). Nothing on screen: no window yet (or the layer parked a pixel off screen) and `setVisible(0, 0)`. A parent
  that scrolls (ScrollView, RecyclerView) does not redraw the WebView, so a pre-draw and a scroll-changed listener on the
  view's `ViewTreeObserver`, added while it is attached, recompute the slice and move the layer; a slice that did not
  change costs a rectangle and a comparison. Only vertically: a view clipped at its sides still has a layer of its full width.
- **Height.** A WebView whose height spec is not EXACTLY (`wrap_content`, a scroll view's UNSPECIFIED) is as tall as its
  page: CSS height times density from the CONTENT event, up to the AT_MOST size; 0 before the page's size is known (the
  page is created and loaded regardless, and a CONTENT event that changes the height asks for a new layout). Width is a
  View's.
- **`file:` URLs** name paths as the app sees them, and WebKit's processes have no libc mapping (`devicepaths`), so
  `loadUrl`, `loadDataWithBaseURL` and the like give `/storage/emulated/0`, `/storage/self/primary` and `/sdcard` their host
  folder (`DevicePaths.toHost`, the data slot's `sdcard`) before native code gets the URL, and every URL native code
  reports (events, `shouldOverrideUrlLoading`, downloads, the back-forward list) goes back through `DevicePaths.fromHost`,
  so the app sees `file:///storage/emulated/0/...` and not the host's folder or user name (the app's own URL is what
  `getOriginalUrl` starts from). A page's link to `file:///sdcard/x.html` (WebKit cannot open it) is asked of the app with
  the device URL, cancelled and loaded as the host file, so links between local files work; `historyUrl` of
  `loadDataWithBaseURL` is mapped too. Not mapped: sub-resources (`<img src="file:///sdcard/...">`) of such a page; the app's own folders are
  host paths already. **WebKit's file access stays inside the launcher's sandbox** (checked: a file the profile denies
  fails to load even when read access is granted to its parent folder), so a page cannot read what the app's process
  cannot.
- **A WebView that left its window without `destroy()`** keeps a WKWebView, a window and a WebContent process until
  the Cleaner runs, which the garbage collector may leave for long. A page is registered with the activity its view is in
  (when it is made and each time it attaches; the activity is the one whose window the view's DecorView is, as
  `TestActivities.activityOf` has it, not the DecorView's own DecorContext). When that activity is destroyed, a message
  posted after the current one frees the page if its view is not attached to a window then (a view left in the layout of
  the finished activity is not). An activity that only restarts for a configuration change (`isChangingConfigurations()`)
  frees nothing at once, since apps keep a WebView across one (a ViewModel, a retained Fragment); once the next activity
  has resumed (two posts later, when its window is added) the pages of the old one that are not attached are freed. In
  both cases one page is kept, and registered with its activity: the one whose view is in the layout of an activity that
  is not destroyed (its root is that activity's DecorView). That is a covered activity restarted this way: it is resumed
  but gets no window until it is shown. A view taken out of its parent is not in any activity's layout, whichever context
  it was made with, and is freed. The cost: a WebView that is kept and only attached later than the new activity's resume
  (a tab not opened yet) is freed and loaded again, and loses its state; an app that does not keep its WebView and does
  not call `destroy()` has its old page until then.
  A freed page (not one the app destroyed, which stays destroyed) is made again when its view is attached again, and the
  view is registered with the activity it is in then. It takes up where the old one was:
  - The page has moved when the URL it is committed to now (pushState and fragment changes included) is not the one the
    app's last load first committed. Then that URL is loaded, as a GET: the app's headers are lost. Native code sends the
    number of the last load it began with each start and commit, so an earlier load's commit that the main thread hears
    only after the app asked for another does not count as that one's (`?late=URL`).
  - Otherwise (nothing followed, a reload, back to it, or the load failed and committed nothing) the app's last load is
    made again as it was given, headers kept.
  - Except a redirected `loadUrl`: when it was redirected within its origin and nothing was started since, the redirect's
    end is loaded with the app's headers (a one-time URL is used up). A redirect to another origin makes the original load
    again (and is followed again): apksim itself gives the headers only to the origin the app named.
  - Data from `loadData*` is made again from the data while it is all that was committed: a pushState or a fragment, and
    a navigation that failed, leave the same document.
  - A POST is never sent twice: its result is fetched with a GET, and one that never started is not sent.
  The page's state (scroll, form values, JavaScript) is lost either way. A load that fails leaves `getUrl` at the failed
  URL, not at none.
  The Java object stays usable as a device's does after its activity: a call on a freed page that is not attached
  (`evaluateJavascript`, `loadUrl("javascript:...")`, `loadUrl(null)`, `reload`, the keyboard's connection) does nothing and
  makes no page (a new load makes one). apksim differs from a device here: `evaluateJavascript` on a freed page does not
  call its callback, where a device runs scripts in a detached WebView that was not destroyed.
  `apksim://webview?retain=1` keeps its WebView in a static across `rotate` and `recreate`; `?retain=2` (and any N other
  than 1) keeps it for good and calls it while it is detached; `?leak=1` leaves it without `destroy()`; `?file=push`,
  `?retain=1` under another activity, `?retain=4&fail=URL`, `?url=` at a closed port and `?header=1` at a server that
  redirects cover the moved, covered, failed and redirected cases; `webview-check.py` goes through all of them, with the
  idle collection and trim off (`-Dapksim.idleTrimMs=0 -Dapksim.idleGcMB=1000000`) so that one cannot hide a page that
  is never freed. Not covered by a check: a POST made again, and a WebView in a popup or a window of the app's own.
- **Wrap and a cap.** Native code is told once per layout (from `setFrame`, when the measure that led to it is settled)
  whether the page's layout height is its own (`setWrap`): when the height spec is not EXACTLY and the page fits. A page
  that AT_MOST capped (`MEASURED_STATE_TOO_SMALL`) is not wrap: its viewport is the capped view's, and it scrolls inside
  it, as it does at a fixed height (a viewport as tall as the document, which wrap gives, cannot scroll).
- **The listeners** that follow a parent's scroll are on the view's `ViewTreeObserver` from the time it is attached
  (and from when its page is made, if later), with or without a window: a view that was off screen when it first drew
  gets its window when a parent scrolls it in.
- **File URL mapping** (`DevicePaths.toHost`, `fromHost`) is done only when the device-path mapping came up; when the app was
  told the host folder (`APKSIM_DEVICE_PATHS=0`, a mapping that failed) its URLs are left as they are. A dialog's URL and a
  console message's source are mapped back like the others.
- Not done: when the slice's height changes (a view scrolled partly out of the screen) the layer has the new size at
  once and the last frame stays until the next snapshot, stretched (`simwindow.m` shows a layer's contents resized, which is
  B's file); the slice is vertical only.
- **Server preconnect** is turned off in native code with the other things that could reach the network under
  `--no-network` and `network offline` (WebKit's UI process may connect to the host of a load before the policy decision,
  and a page's `<link rel=preconnect>` can bypass a content rule list): not observed in a packet capture.
- **`onRenderProcessGone`** returning false, or no client, ends the app as on a device: the event throws Chromium's
  `RuntimeException` ("Render process's crash wasn't handled by all associated webviews, triggering application crash.")
  on the main thread, and apksim's crash path takes it.
- **`CookieManager`:** the callbacks of `removeAllCookies` and `removeSessionCookies` are posted to the main looper;
  `setAcceptCookie` reaches WebKit (`WebNative.setAcceptCookie`, sent at the first page if it was set before) and
  `acceptCookie` answers it. The cookie manager of a test run is a new one for each test (`SimRunner.resetState`).
- **Process-wide effects of loading WebKit, measured** (2026-12-21): the images WebKit adds to the process (WebKit, WebCore,
  JavaScriptCore, libwebrtc, WebKitLegacy, its own libANGLE-shared) import no `setlocale`, `uselocale` or `newlocale`
  (`dyld_info -imports`), so the locale rule (nothing may change the process locale once threads run) holds; the
  libraries in the process that do import `setlocale` (CoreML, libJP2, CorePrediction, libllvm-flatbuffers, perfdata) were
  already loaded by apksim's own frameworks before WebKit. Under the `--no-network` profile WebRTC leaked (a srflx STUN
  candidate with the public address) until peer connections are turned off while offline; DNS prefetch is turned off
  while offline, but its leak was not observed directly (no packet capture). The web authentication anchor of
  `simwindow.m` prefers the app's window to a page's invisible one.
- `-Dapksim.webview=false` keeps the stand-in on a Mac (`known-gaps-check.py` uses it).
- After `destroy()` nothing calls native code with the page's handle: `WebPage` guards every native call (input, the
  keyboard's `InputConnection`, interfaces, settings, loads), and the native page is torn down under a lock that the loop
  over pages (`setWebContentsDebuggingEnabled`) takes too. `VideoSurfaces.attachProduced` marks a page's surface as having its
  producer, so the `video` report does not warn "no codec attached"; `video` lists the pages (`webview pages=N ...`) while
  one exists.
- Not done, besides the lists above: `WebSettings.getDefaultUserAgent(Context)` (a static call into the provider),
  `pageUp`/`pageDown`, `flingScroll`, `onScrollChanged`; WebKit's overlay scrollbars can show in a frame taken while it
  scrolls.

## Flutter's webview_flutter

`webview_flutter_android` composes its `WebViewWidget` in one of two ways, and both show the page and take input.

- **Default: Texture Layer Hybrid Composition.** Flutter's `PlatformViewWrapper.draw` draws the WebView into an
  ImageReader's Surface with `lockHardwareCanvas`, here `CanvasFrames`' software canvas over a Bitmap (rendering.md
  "Java drawing into a consumer's Surface"), and the engine samples it as a texture. A hole in that canvas and a layer of
  the window showed nothing: the texture was empty where the view is. So `ShadowSimWebView.onDraw` asks the canvas:
  one that is not hardware accelerated is pixels (a window's own canvas is a RecordingCanvas, a software window's
  included), and `WebPage.paint` draws the background and the latest frame as a Bitmap. A view the window has not drawn
  since it was attached, or one with a software layer, is shown through such canvases alone (`canvasOnly`): its buffer
  is the whole view, not the on-screen slice (where the wrapper lies says nothing about what Flutter shows), no layer is
  placed, and native code reports every queued frame (`setFrameEvents`, event `FRAME`), which invalidates the view and
  so has the wrapper draw it again. An idle page reports nothing: unchanged snapshots are not queued. The next draw by
  the window switches back. A view the window draws that the app also draws into a Bitmap (a screenshot of its own)
  gets the frame painted and keeps its layer.
- **The frame Java reads** is the snapshot's image, which `webview.m` keeps and draws into a direct buffer on the calling
  thread (`readFrame`, only when its number changed), so the window path pays no time for it. It does pay memory: every
  page holds its last snapshot (the slice's pixels, 4 bytes each: 5.9 MB for the default phone's screen of 822x1782, 10 MB for 1080x2340) until its window goes,
  covered pages included, because an app that draws a window's WebView into a Bitmap of its own needs the frame in that
  call. In the Bitmap case a frame is drawn twice (into the window's buffer, which also carries the unchanged-frame test,
  and into Java's); Java's buffer and Bitmap are freed with the page's window and when its size changes.
- **`displayWithHybridComposition: true`.** The WebView is in the window over Flutter's views, so the hole and the layer
  work as for any app. Flutter's SurfaceView stays under it with its last frame (the engine draws into FlutterImageViews
  meanwhile; after `home` and `resume` it has a new surface nothing is drawn into), under the page's layer because the
  WebView is drawn after it (rendering.md "SurfaceViews' frames").
  Captures once stacked the two by the age of their native windows, the older over the newer, and a `shot` showed the
  home screen where the page is, while the window was right.
- **Input** needed nothing: Flutter dispatches touches to the view with its own coordinates, and `type` reaches the
  focused field through the WebView's input connection.
- **Checked** (2026-12-22, Flutter 3.35.7, webview_flutter 4.13.1, webview_flutter_android 4.12.0, the fixture's release
  build): `scripts/webview-flutter-check.py` (port 7455) passes headless and with `--window`: on `/webview` and
  `/webview-hc` `onPageFinished`, `runJavaScriptReturningResult('6*7')`, the red and green blocks in `shot` (and
  `wshot`), a tap on the page's button and typing into its field through a `JavaScriptChannel`, a swipe that scrolls
  the page. Without the change it failed at `/webview` (no page in `shot`), and `/webview-hc`'s `shot` showed the home
  screen over the page. Both routes still show the page after `home` and `resume` (the check does both, in `shot` and with
  `--window` in `wshot`); also seen: no frames drawn while the page is idle.
- **Not run:** a WebView on a virtual display (its windows are drawn into a software canvas too, `VirtualDisplays`, so it
  takes the Bitmap path; the plugin does not use one for a WebView), a software layer (`LAYER_TYPE_SOFTWARE`) on a
  WebView, an app's own screenshot of one, the profile build, Linux (no WKWebView).
