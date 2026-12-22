package dev.apksim.composeapp

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * apksim://webview: a WebView under a white header, with a blue square of ordinary Views over its bottom right corner,
 * showing a page of the app's own (loadDataWithBaseURL at https://apksim.test/): a red block 300 CSS pixels high with a
 * text field and a button in it, then a green block 2000 high. scripts/webview-check.py drives it and reads the log
 * (tag "webview"):
 *   - "at X Y W H density D": where the WebView is on screen, once it is laid out, and "marker X Y W H" the square;
 *   - the WebViewClient and WebChromeClient callbacks: "started URL", "progress N", "title T", "finished URL";
 *   - what the page says through the JavaScript interface `Android`, whose calls return a value to the page at once:
 *     "page echo java:hi" and "page add 5" as it loads, "page input TEXT" as the field changes, "page clicked" for the
 *     button, "page scroll N" as it scrolls, "page cookie C" with what document.cookie holds at load;
 *   - "console M" for console.log;
 *   - "evaluate R", what evaluateJavascript answers once the page has finished ("\"Fixture|42\"");
 *   - "cookies C", what CookieManager has for the page's URL afterwards: the cookie set here before the load and the one
 *     the page set;
 *   - "override URL" for a link to a scheme of the app's own, which shouldOverrideUrlLoading keeps.
 * `?retain=N` keeps the WebView (by N) across a restart of the activity (the page is not loaded again). For `?retain=1`
 * the log has "field V" once a second while the activity is resumed: what the page's text field holds (JSON). Any other N
 * keeps it for good, and when the activity is left calls it 700 ms later, detached: evaluateJavascript, a javascript: URL
 * and a null URL ("detached loadUrl" after them), so that a later `?retain=N` finds the page as it was. `?leak=1` leaves
 * the WebView without destroy(), as many apps do.
 * `?file=1` writes a solid cyan page into the app's external files directory ("file path P", a device path) and loads it
 * as file://P; `?file=push` does too and the page then changes its URL to P?detail=1 with history.pushState (a "console
 * pushed" line). The page's "Blank" link (at css 40,255) moves it to its own fragment `#moved` ("visited URL" for each
 * doUpdateVisitedHistory); with `?fail=URL` the page then navigates to URL itself (one that fails: "error URL ...").
 * `?layout=capped` puts it, wrap_content high, in a box a third of the screen high (measured AT_MOST: the page scrolls
 * inside); `?layout=below` puts it, half the screen high, under a View one and a half screens high in a ScrollView, and
 * logs "at ..." as that scrolls. `?load=data` shows a solid magenta page through loadData instead (no base URL). `?layout=scroll` puts the WebView,
 * wrap_content high, in a ScrollView (it measures as tall as the page). `?url=URL` loads that URL, with `?header=1` adding the
 * request header "X-Fixture: 1".
 */
class WebViewActivity : android.app.Activity() {
  private lateinit var web: WebView
  private var retainMode: String? = null
  private var leak = false
  private val handler = android.os.Handler(android.os.Looper.getMainLooper())
  private val fieldTick = object : Runnable {
    override fun run() {
      web.evaluateJavascript("(document.getElementById('field') || {}).value") { log("field $it") }
      handler.postDelayed(this, 1000)
    }
  }

  @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = FrameLayout(this)
    root.setBackgroundColor(Color.BLACK)
    val column = LinearLayout(this)
    column.orientation = LinearLayout.VERTICAL
    val header = TextView(this)
    header.text = "WebView"
    header.setBackgroundColor(Color.WHITE)
    header.setTextColor(Color.BLACK)
    column.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels / 5))
    // ?retain=1 keeps the WebView across a restart of the activity (rotate, recreate), as apps do in a ViewModel or a retained
    // Fragment: it leaves the old layout, joins the new one, and does not load again.
    retainMode = intent?.data?.getQueryParameter("retain")
    leak = intent?.data?.getQueryParameter("leak") == "1"
    val reused = retainMode != null && kept[retainMode!!] != null
    web = if (reused) kept[retainMode!!]!!.also { (it.parent as? ViewGroup)?.removeView(it) } else WebView(this)
    if (retainMode != null) kept[retainMode!!] = web
    val fail = intent?.data?.getQueryParameter("fail")
    if (!reused) {
    web.settings.javaScriptEnabled = true
    web.addJavascriptInterface(Bridge(), "Android")
    web.webViewClient = object : WebViewClient() {
      override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = log("started $url")
      override fun onPageFinished(view: WebView, url: String) {
        log("finished $url")
        view.evaluateJavascript("document.title + '|' + 6 * 7") { log("evaluate $it") }
        view.postDelayed({ log("cookies ${CookieManager.getInstance().getCookie("https://apksim.test/")}") }, 500)
      }
      override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        log("visited $url")
        if (fail != null && url.endsWith("#moved")) view.post { view.evaluateJavascript("location.href = '$fail'", null) }
      }
      override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (request.url.scheme != "apksim-fixture") return false
        log("override ${request.url}")
        return true
      }
      override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
        log("error ${request.url} ${error.errorCode} ${error.description}")
    }
    web.webChromeClient = object : WebChromeClient() {
      override fun onProgressChanged(view: WebView, newProgress: Int) = log("progress $newProgress")
      override fun onReceivedTitle(view: WebView, title: String) = log("title $title")
      override fun onConsoleMessage(message: ConsoleMessage): Boolean {
        log("console ${message.message()}")
        return true
      }
    }
    }
    val layout = intent?.data?.getQueryParameter("layout")
    if (layout == "capped") {
      // wrap_content in a parent with a cap: measured AT_MOST, shorter than the page, so it is as tall as the cap and the
      // page scrolls inside it.
      val box = FrameLayout(this)
      box.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      root.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels / 3))
    } else if (layout == "below") {
      // The WebView starts below the screen and a scroll of the ScrollView brings it in; the scroll does not redraw it.
      val filler = View(this)
      filler.setBackgroundColor(Color.DKGRAY)
      val tall = LinearLayout(this)
      tall.orientation = LinearLayout.VERTICAL
      tall.addView(filler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels * 3 / 2))
      tall.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels / 2))
      val scroll = android.widget.ScrollView(this)
      scroll.addView(tall, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
      // apksim's frame loop dispatches pre-draw, not scroll-changed (ViewRootImpl's draw does that on a device), so both.
      var last = -1
      val moved = { val at = IntArray(2); web.getLocationOnScreen(at); if (at[1] != last) { last = at[1]; logPlace(web) } }
      scroll.viewTreeObserver.addOnScrollChangedListener { moved() }
      scroll.viewTreeObserver.addOnPreDrawListener { moved(); true }
    } else if (layout == "scroll") {
      // A WebView as tall as its page inside a ScrollView, as article and terms screens have it: measured UNSPECIFIED.
      column.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      val scroll = android.widget.ScrollView(this)
      scroll.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    } else {
      column.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
      root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
    val marker = View(this)
    marker.setBackgroundColor(Color.BLUE)
    val side = resources.displayMetrics.widthPixels / 8
    // Above the navigation bar, which an edge-to-edge window draws over its bottom.
    root.addView(marker, FrameLayout.LayoutParams(side, side, android.view.Gravity.BOTTOM or android.view.Gravity.END)
      .apply { bottomMargin = resources.displayMetrics.heightPixels / 8 })
    marker.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
      val at = IntArray(2)
      v.getLocationOnScreen(at)
      log("marker ${at[0]} ${at[1]} ${v.width} ${v.height}")
    }
    setContentView(root)
    if (!reused) web.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> logPlace(v) }
    // A kept WebView measured as before skips onLayout, and with it its listener: have it laid out, so it logs its place.
    else web.requestLayout()

    val data = intent?.data
    val url = data?.getQueryParameter("url")
    val fileMode = data?.getQueryParameter("file")
    if (!reused) when {
      url != null && data?.getQueryParameter("header") == "1" -> web.loadUrl(url, mapOf("X-Fixture" to "1"))
      url != null -> web.loadUrl(url)
      fileMode != null -> {
        val file = java.io.File(getExternalFilesDir(null), "webview-file.html")
        val push = if (fileMode == "push") "setTimeout(function () { history.pushState({}, '', '?detail=1'); console.log('pushed') }, 300)" else ""
        file.writeText("<html><body style='margin:0;background:#00ffff'><script>$push</script></body></html>")
        log("file path ${file.absolutePath}")
        web.loadUrl("file://${file.absolutePath}")
      }
      data?.getQueryParameter("load") == "data" ->
        web.loadData("<html><body style='margin:0;background:#ff00ff'></body></html>", "text/html", "utf-8")
      else -> {
        CookieManager.getInstance().setCookie("https://apksim.test/", "fromjava=1")
        web.loadDataWithBaseURL("https://apksim.test/", PAGE, "text/html", "utf-8", null)
      }
    }
  }

  override fun onResume() {
    super.onResume()
    if (retainMode == "1") handler.postDelayed(fieldTick, 1000)
  }

  override fun onPause() {
    handler.removeCallbacks(fieldTick)
    super.onPause()
  }

  override fun onDestroy() {
    val key = retainMode
    if (key != null && kept[key] === web) {
      // Kept: out of this layout, not destroyed. Left for good, the WebView is let go without destroy() too (retain=2 keeps
      // it, and calls it while it is detached).
      (web.parent as? ViewGroup)?.removeView(web)
      if (!isChangingConfigurations) {
        if (key != "1") {
          val w = web
          handler.postDelayed({
            Log.i("webview", "detached evaluate")
            w.evaluateJavascript("1 + 1") { Log.i("webview", "detached result $it") }
            w.loadUrl("javascript:Android.log('detached script')")
            w.loadUrl(System.getProperty("apksim.none"))  // no URL at all
            Log.i("webview", "detached loadUrl")
          }, 700)
        } else {
          kept.remove(key)
        }
      }
    } else if (!leak) {
      web.destroy()
    }
    super.onDestroy()
  }

  private fun logPlace(v: View) {
    val at = IntArray(2)
    v.getLocationOnScreen(at)
    log("at ${at[0]} ${at[1]} ${v.width} ${v.height} density ${resources.displayMetrics.density}")
  }

  private fun log(s: String) {
    Log.i("webview", s)
  }

  private inner class Bridge {
    @JavascriptInterface fun echo(s: String): String = "java:$s"

    @JavascriptInterface fun add(a: Int, b: Int): Int = a + b

    @JavascriptInterface fun log(s: String) = this@WebViewActivity.log("page $s")

    /** Not annotated: the page must not see it. */
    @Suppress("unused") fun hidden(): String = "hidden"
  }

  private companion object {
    /** The WebViews `?retain=N` keeps (by N), across a restart of the activity. */
    val kept = HashMap<String, WebView>()

    val PAGE = """
      <!doctype html>
      <html><head><title>Fixture</title><meta name="viewport" content="width=device-width">
      <style>
        body { margin: 0 }
        #top { height: 300px; background: #ff0000; position: relative }
        #field { position: absolute; left: 20px; top: 20px; width: 300px; height: 50px; font-size: 24px; box-sizing: border-box }
        #button { position: absolute; left: 20px; top: 100px; width: 300px; height: 50px; background: #ffffff; border: 0 }
        #link { position: absolute; left: 20px; top: 180px; font-size: 24px; color: #ffffff }
        #blank { position: absolute; left: 20px; top: 240px; font-size: 24px; color: #ffffff }
        #rest { height: 2000px; background: #00ff00 }
      </style></head>
      <body>
        <div id="top">
          <input id="field" placeholder="Type here">
          <button id="button" onclick="Android.log('clicked')">Button</button>
          <a id="link" href="apksim-fixture://next">Link</a>
          <a id="blank" href="#moved">Blank</a>
        </div>
        <div id="rest"></div>
        <script>
          Android.log('echo ' + Android.echo('hi'));
          Android.log('add ' + Android.add(2, 3));
          Android.log('hidden ' + typeof Android.hidden);
          document.cookie = 'fromjs=2; path=/';
          Android.log('cookie ' + document.cookie);
          console.log('console ok');
          document.getElementById('field').addEventListener('input', e => Android.log('input ' + e.target.value));
          var last = 0;
          window.addEventListener('scroll', () => {
            if (Math.abs(window.scrollY - last) < 50) return;
            last = window.scrollY;
            Android.log('scroll ' + Math.round(window.scrollY));
          });
        </script>
      </body></html>
    """.trimIndent()
  }
}
