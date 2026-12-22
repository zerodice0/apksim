#!/usr/bin/env python3
"""Flutter's webview_flutter shows its page and takes input, in both ways Flutter composes it, on a Mac.

The Flutter fixture (testapks/flutterapp, docs/internals/webview.md "Flutter's webview_flutter") has two screens with a
`WebViewWidget` 450 logical pixels high between two lines of Flutter text, showing a page of its own (a red block 300 CSS
pixels high with a text field and a button, over a green block; a `Fixture` JavaScript channel):
  - `/webview`: the plugin's default, Texture Layer Hybrid Composition: Flutter draws the WebView into an ImageReader's
    Surface with lockHardwareCanvas (a software canvas here) and samples it as a texture;
  - `/webview-hc`: `displayWithHybridComposition: true`: the WebView itself in the window, over Flutter's SurfaceView.
For each this starts from one headless instance (port 7455, --anr-timeout 5) and checks:
  - onPageFinished reached the app, and runJavaScriptReturningResult('6*7') answered 42;
  - in `shot`: the red band (600 device pixels) over the green one (300), across the screen, below the app bar;
  - a tap on the page's button reaches the app through the channel; a tap on the text field and `type` as well;
  - a `swipe` scrolls the page (less red), and the instance still answers;
  - after `home` and `resume` (Flutter's SurfaceView makes a new surface) the page still shows;
  - with --window, the bands in `wshot`, the window's own picture, too.
The instance is quit at the end (its own control port only). Linux has no WKWebView: the check says so and passes.

  scripts/webview-flutter-check.py [--apk APK] [--port 7455] [--window] [--keep-shots DIR]

APK defaults to the fixture's arm64 release build (FLUTTER=path/to/flutter testapks/flutterapp/build.sh). Exits non-zero
with the reason on the first failure.
"""
import argparse
import importlib.util
import os
import platform
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ROUTES = ("webview", "webview-hc")
# Device pixels at the phone's density of 2.
RED, GREEN = 600, 300

# The control connection, the PNG and PPM reader and the log waits of the platform views check.
spec = importlib.util.spec_from_file_location("platform_views_check", ROOT / "scripts/flutter-platform-views-check.py")
views = importlib.util.module_from_spec(spec)
spec.loader.exec_module(views)


def fail(why):
    print(f"webview flutter check FAILED: {why}", file=sys.stderr)
    sys.exit(1)


views.fail = fail


def until_bands(ctl, path, when, command="shot", ready=None, seconds=15):
    """(red top, red end, width) once a capture has a red band right over a green one that `ready` accepts."""
    end = time.time() + seconds
    while True:
        answer = ctl(f"{command} {path}")
        if answer != "ok":
            fail(f"{when}: {command}: {answer}")
        got = views.bands(path)
        if not isinstance(got, str):
            (rt, re_), (gt, ge), w, h = got
            if re_ != gt:
                got = f"red {rt}-{re_} and green {gt}-{ge} do not meet"
            elif rt < h // 10:
                got = f"the page starts at y={rt}, over the app bar"
            elif ready and not ready(re_ - rt, ge - gt):
                got = f"red {rt}-{re_}, green {gt}-{ge}"
            else:
                return rt, re_, ge, w
        if time.time() >= end:
            fail(f"{when}: {got} in {path}")
        time.sleep(0.5)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=7455)
    ap.add_argument("--apk", default=str(ROOT / "testapks/flutterapp/build/app/outputs/flutter-apk/app-arm64-v8a-release.apk"))
    ap.add_argument("--window", action="store_true", help="run in a background window and check wshot as well")
    ap.add_argument("--keep-shots")
    args = ap.parse_args()
    if platform.system() != "Darwin":
        print("webview flutter check passed: not a Mac, so no WKWebView (nothing checked)")
        return
    if not Path(args.apk).exists():
        fail(f"{args.apk} is not built (FLUTTER=path/to/flutter testapks/flutterapp/build.sh)")
    shots = Path(args.keep_shots) if args.keep_shots else Path(tempfile.mkdtemp(prefix="webview-flutter-check-"))
    shots.mkdir(parents=True, exist_ok=True)
    log = shots / "instance.log"
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
    mode = ["--window", "background"] if args.window else ["--headless"]
    with open(log, "w") as out:
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", *mode, "--anr-timeout", "5", "--control", str(args.port),
                                 "--fresh", args.apk], stdout=out, stderr=subprocess.STDOUT, env=env)
    ctl = None
    try:
        ctl = views.Control(args.port, proc)
        views.log_line(log, "fixture: frame 1", 60)

        def act(command):
            answer = ctl(command)
            if answer != "ok":
                fail(f"{command}: {answer}")

        for n, route in enumerate(ROUTES):
            clicks = len(views.log_lines(log, "fixture: webview message click"))
            typed = len(views.log_lines(log, "fixture: webview message input=hello"))
            print(ctl(f"open flutterfixture://open/{route}"))
            views.log_line(log, "fixture: webview finished", 30, n)
            line = views.log_line(log, "fixture: webview result", 10, n)
            if not line.endswith("fixture: webview result 42"):
                fail(f"{route}: runJavaScriptReturningResult('6*7'): {line}")
            full = lambda red, green: abs(red - RED) <= 2 and abs(green - GREEN) <= 2
            rt, re_, ge, w = until_bands(ctl, shots / f"{route}.png", route, ready=full)
            print(f"  {route}: finished, 6*7 = 42; red {rt}-{re_}, green {re_}-{ge}")
            if args.window:
                until_bands(ctl, shots / f"{route}-window.ppm", f"{route} (window)", "wshot", full)
                print(f"  {route}: the same in wshot")
            # The button's and the field's middles: CSS (120, 165) and (120, 65) of the page.
            act(f"tap 240 {rt + 330}")
            views.log_line(log, "fixture: webview message click", 10, clicks)
            act(f"tap 240 {rt + 130}")
            time.sleep(0.5)
            act("type hello")
            views.log_line(log, "fixture: webview message input=hello", 10, typed)
            print(f"  {route}: the button and the typed text reached the app through the channel")
            act(f"swipe {w * 3 // 4} {re_ + 200} {w * 3 // 4} {re_} 300")
            top, end, _, _ = until_bands(ctl, shots / f"{route}-scrolled.png", f"{route} after a swipe",
                                         ready=lambda red, green: red < RED - 100)
            print(f"  {route}: a swipe scrolled the page (red now {end - top} pixels)")
            for command in ("home", "resume"):
                act(command)
                ctl("settle")
                time.sleep(1)
            same = lambda red, green: abs(red - (end - top)) <= 2
            until_bands(ctl, shots / f"{route}-resumed.png", f"{route} after home and resume", ready=same)
            if args.window:
                until_bands(ctl, shots / f"{route}-resumed-window.ppm", f"{route} after resume (window)", "wshot", same)
            print(f"  {route}: the page still shows after home and resume; {ctl('video').split('nativewindows ')[-1]}")
            time.sleep(1)
            if ctl("ping") == "" or proc.poll() is not None:
                fail(f"{route}: the instance stopped (exit {proc.poll()})")
            print(ctl("back"))
            time.sleep(1)
        print(f"webview flutter check passed ({', '.join(ROUTES)}); shots in {shots}")
    finally:
        if ctl and proc.poll() is None:
            try:
                ctl.f.write("quit\n")
                ctl.f.flush()
            except OSError:
                pass
        try:
            proc.wait(timeout=20)
        except subprocess.TimeoutExpired:
            proc.terminate()


if __name__ == "__main__":
    main()
