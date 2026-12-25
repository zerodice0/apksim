#!/usr/bin/env python3
"""A WebView shows a real page with WebKit's WKWebView (docs/internals/webview.md), on a Mac.

On the test app's apksim://webview page (WebViewActivity: a white header, then a WebView showing a page of the app's own
through loadDataWithBaseURL: a red block 300 CSS pixels high with a text field, a button and a link in it, then a green
block 2000 high; a blue square of ordinary Views over the WebView's bottom right corner) this starts a headless instance
of its own and checks:
  - the callbacks, from the app's log (tag "webview"), in order: onPageStarted, onProgressChanged(10), onReceivedTitle,
    onProgressChanged(100), onPageFinished; no onReceivedError;
  - the JavaScript interface both ways: the page's calls reach the app and get their answers (a String, an int sum), a
    method with no @JavascriptInterface is not there, and console.log reaches onConsoleMessage; evaluateJavascript
    answers its result as JSON; the cookies are shared (the app's reaches the page, the page's reaches CookieManager);
  - in `shot`, the page's pixels: red under the white header, green below the red block, the blue square over the page;
    `video` says the page's window is a SurfaceView's and it has had frames;
  - a tap on the text field and `type` fill it (the page logs each input), a tap on the button clicks it, a tap on the
    link goes to shouldOverrideUrlLoading, which keeps it (the page does not navigate);
  - a `swipe` scrolls the page: the point that was red is green, and the page logged its scroll;
  - `back` leaves the page and no native window or buffer is left; opened again 10 s later, it loads again;
  - the same page with `?load=data`, loadData of a solid magenta page: magenta in `shot`, and again no window left;
  - with `?retain=1` the activity keeps its WebView across `rotate`, `recreate` and `rotate` back: the page is not loaded
    again, still shows (red in `shot`) and still answers (a tap on its button), and no window is left after `back`;
  - the same kept page under another activity (`open apksim://timer`), restarted by a `rotate` there: after `back` it has
    not loaded again and its text field still holds what was typed;
  - a WebView left without `destroy()` is freed with its activity (no page left in `video`), also one kept for good
    (`?retain=2`), which the app then calls while detached (evaluateJavascript, a javascript: URL, no URL): that makes no
    page, and attached again the page shows what it did (the load made again);
  - a page that moved is made again where it was: one that changed its URL with history.pushState comes back at that URL
    (a file: page, `?file=push`), one loaded with loadDataWithBaseURL that moved to its own #moved
    fragment shows its data (no request to the base URL);
  - a kept page is made again with the load that failed (not about:blank), and one that loadUrl, with a header, was
    redirected to is made again at the redirect's end with that header (a server of this script's on 127.0.0.1); a data
    page that moved to a fragment and then failed to leave it is made again from its data;
  - a file: URL names a device path (`?file=1`: the app's external files directory): onPageFinished gets that URL, not
    the host's path, and the page shows (cyan);
  - a load asked for while an earlier one commits (`?late=URL`, the main thread busy): the kept page is made again from
    the last load's data, not from the earlier load's commit;
  - `?layout=surface`, a WebView between two SurfaceViews in a FrameLayout: the layers are stacked as the views are
    drawn. The page shows over the SurfaceView behind it and under the small one over it, also after `home` and `resume`
    (both SurfaceViews make new surfaces), and follows `bringToFront` of the big SurfaceView and of the WebView.
The instance is quit at the end (its own control port only). macOS only (Linux has no WKWebView: the check says so and
passes).

With --window, only the last screen runs, in a background window, and its pixels are checked in `wshot` (the window's own
picture) and in the last frame of a window `record` (with ffmpeg, else skipped) as well as in `shot`.

  scripts/webview-check.py [--port 7450] [--apk APK] [--window] [--keep-shots DIR]

APK defaults to the test app's debug build (cd testapks/composeapp && ./gradlew :app:assembleDebug). Exits non-zero with
the reason on the first failure.
"""
import argparse
import http.server
import os
import platform
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
WHITE, RED, GREEN, BLUE, MAGENTA, CYAN = (255, 255, 255), (255, 0, 0), (0, 255, 0), (0, 0, 255), (255, 0, 255), (0, 255, 255)
YELLOW = (255, 255, 0)
PAGE_URL = "https://apksim.test/"


def fail(why):
    print(f"webview check FAILED: {why}", file=sys.stderr)
    sys.exit(1)


class Control:
    def __init__(self, port, proc):
        for _ in range(240):
            try:
                self.sock = socket.create_connection(("127.0.0.1", port), timeout=60)
                break
            except OSError:
                if proc.poll() is not None:
                    fail(f"the instance exited with {proc.returncode} before its control port came up")
                time.sleep(0.25)
        else:
            fail("no control port within 60 s")
        self.f = self.sock.makefile("rw")

    def __call__(self, cmd):
        self.f.write(cmd + "\n")
        self.f.flush()
        return self.f.readline().strip()


def read_png(path):
    """(width, height, rows of bytes, bytes per pixel) of a PNG with 8-bit RGB or RGBA pixels, not interlaced, or of a
    binary PPM (what `wshot` writes)."""
    d = Path(path).read_bytes()
    if d[:2] == b"P6":
        head = re.match(rb"P6\s+(\d+)\s+(\d+)\s+255\s", d)
        w, h = int(head[1]), int(head[2])
        return w, h, [d[head.end() + y * w * 3:head.end() + (y + 1) * w * 3] for y in range(h)], 3
    pos, idat = 8, b""
    while pos < len(d):
        n = struct.unpack(">I", d[pos:pos + 4])[0]
        kind, body = d[pos + 4:pos + 8], d[pos + 8:pos + 8 + n]
        if kind == b"IHDR":
            w, h, depth, ctype = struct.unpack(">IIBB", body[:10])
            assert depth == 8 and ctype in (2, 6), (depth, ctype)
        if kind == b"IDAT":
            idat += body
        pos += 12 + n
    bpp = 4 if ctype == 6 else 3
    raw = zlib.decompress(idat)
    rows, prev, i = [], bytearray(w * bpp), 0
    for _ in range(h):
        flt = raw[i]
        line = bytearray(raw[i + 1:i + 1 + w * bpp])
        i += 1 + w * bpp
        if flt:
            for k in range(len(line)):
                a = line[k - bpp] if k >= bpp else 0
                b = prev[k]
                c = prev[k - bpp] if k >= bpp else 0
                if flt == 1:
                    line[k] = (line[k] + a) & 255
                elif flt == 2:
                    line[k] = (line[k] + b) & 255
                elif flt == 3:
                    line[k] = (line[k] + (a + b) // 2) & 255
                elif flt == 4:
                    p = a + b - c
                    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                    line[k] = (line[k] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        rows.append(line)
        prev = line
    return w, h, rows, bpp


def pixel(rows, bpp, x, y):
    return tuple(rows[y][x * bpp:x * bpp + 3])


def windows(ctl):
    """(windows, buffers, [window lines]) of the `video` report's native window part."""
    report = ctl("video")
    m = re.search(r"nativewindows windows=(\d+) buffers=(\d+)((?: \[[^\]]*\])*)", report)
    if not m:
        if "nativewindows" in report:
            fail(f"unreadable nativewindows: {report}")
        return 0, 0, []
    return int(m[1]), int(m[2]), re.findall(r"\[([^\]]*)\]", m[3])


def until(ctl, what, test, seconds=20):
    end = time.time() + seconds
    while time.time() < end:
        got = windows(ctl)
        if test(*got):
            return got
        time.sleep(0.25)
    fail(f"{what}: still {windows(ctl)} after {seconds} s")



def messages(log):
    """What the app logged under the tag "webview", in order (the text after the tag)."""
    out = []
    for line in log.read_text(errors="replace").splitlines():
        m = re.search(r"[VDIWEF]/webview: (.*)$", line)
        if m:
            out.append(m[1])
    return out


def wait_message(log, since, test, what, seconds=30):
    """(index, message) of the first message from index `since` on that `test` accepts, once it is there."""
    end = time.time() + seconds
    while True:
        got = messages(log)
        for i in range(since, len(got)):
            if test(got[i]):
                return i, got[i]
        if time.time() >= end:
            fail(f"no log line {what} after {seconds} s; the app logged: {got[since:]}")
        time.sleep(0.25)


def close(a, b, tolerance=16):
    return all(abs(x - y) <= tolerance for x, y in zip(a, b))


class Screen:
    """Where the WebView is on screen, from the app's own "at X Y W H density D" line, and what a shot of it shows."""

    def __init__(self, ctl, log, shots, since):
        _, line = wait_message(log, since, lambda m: m.startswith("at "), "with the WebView's place")
        # The last one: a layout that changes it (a keyboard) logs again.
        line = [m for m in messages(log)[since:] if m.startswith("at ")][-1]
        m = re.fullmatch(r"at (-?\d+) (-?\d+) (\d+) (\d+) density ([0-9.]+)", line)
        if not m:
            fail(f"unreadable place: {line!r}")
        self.x, self.y, self.w, self.h = (int(m[i]) for i in range(1, 5))
        self.density = float(m[5])
        if self.w <= 0 or self.h <= 0:
            fail(f"the WebView was laid out at {self.w}x{self.h}: {line!r}")
        self.ctl, self.shots = ctl, shots
        print(f"  the WebView is at {self.x},{self.y} {self.w}x{self.h}, density {self.density}")

    def at(self, css_x, css_y):
        """Screen pixels of a point of the page (CSS pixels from the page's top left corner, unscrolled)."""
        return round(self.x + css_x * self.density), round(self.y + css_y * self.density)

    def tap(self, css_x, css_y):
        x, y = self.at(css_x, css_y)
        answer = self.ctl(f"tap {x} {y}")
        if answer.startswith("error"):
            fail(f"tap {x} {y}: {answer}")

    def look(self, name, points):
        """Takes a shot; {label: (x, y, color)} -> {label: (got, wanted)} for those that are not that color."""
        path = self.shots / f"{name}.png"
        answer = self.ctl(f"shot {path}")
        if answer != "ok":
            fail(f"{name}: shot: {answer}")
        w, h, rows, bpp = read_png(path)
        if w != self.x + self.w:
            fail(f"{name}: the shot is {w} wide, the WebView ends at {self.x + self.w}: the places are not in the shot's pixels")
        bad = {}
        for label, (x, y, want) in points.items():
            if not (0 <= x < w and 0 <= y < h):
                fail(f"{name}: {label} at {x},{y} is outside the {w}x{h} shot")
            got = pixel(rows, bpp, x, y)
            if not close(got, want):
                bad[label] = (got, want)
        return bad

    def expect(self, name, points, seconds=20):
        """Shots until every point has its color (the page's frames come when WebKit has drawn them), or the reason."""
        end = time.time() + seconds
        while True:
            bad = self.look(name, points)
            if not bad:
                print(f"  {name}: " + ", ".join(f"{label} {color}" for label, (_, _, color) in points.items()))
                return
            if time.time() >= end:
                fail(f"{name}: pixels (got, wanted) {bad} after {seconds} s, the last shot is {self.shots / (name + '.png')}")
            time.sleep(0.3)


def pages(ctl):
    """How many WebView pages the `video` report says there are (no line: none)."""
    m = re.search(r"webview pages=(\d+)", ctl("video"))
    return int(m[1]) if m else 0


def wait_pages(ctl, want, what, seconds=15):
    end = time.time() + seconds
    while time.time() < end:
        if pages(ctl) == want:
            return
        time.sleep(0.5)
    fail(f"{what}: `video` says {pages(ctl)} pages after {seconds} s, wanted {want}")


def at_lines(log, since=0):
    """(x, y, w, h) of each "at ..." line of the app's log."""
    out = []
    for m in messages(log)[since:]:
        parts = m.split()
        if parts[:1] == ["at"] and len(parts) >= 7:
            out.append(tuple(int(v) for v in parts[1:5]))
    return out


def shot_size(ctl, shots, name):
    path = shots / f"{name}.png"
    if ctl(f"shot {path}") != "ok":
        fail(f"{name}: shot failed")
    w, h, _, _ = read_png(path)
    return w, h


def leave(ctl, what):
    """`back` until the page's window and buffers are freed (the first back may only hide the keyboard)."""
    for _ in range(3):
        answer = ctl("back")
        if answer.startswith("error"):
            fail(f"back: {answer}")
        end = time.time() + 6
        while time.time() < end:
            if windows(ctl)[:2] == (0, 0):
                print(f"  {what}: no window, no buffer")
                return
            time.sleep(0.25)
    fail(f"{what}: the window and its buffers were not freed: {windows(ctl)}")


def page_window(ctl, what):
    """The page's native window: one, a SurfaceView's, that has had frames."""
    _, _, lines = until(ctl, f"{what}: no native window with frames",
                        lambda n, b, l: n == 1 and l and "frames=0" not in l[0], seconds=30)
    if "kind=SurfaceView" not in lines[0]:
        fail(f"{what}: the window is not a SurfaceView's: {lines}")
    print(f"  {what}: window {lines[0]}")


def closed_port():
    """A port of 127.0.0.1 nothing listens on: a load of it is refused at once."""
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def check_data_page(ctl, log, shots):
    """A kept loadDataWithBaseURL page that moved within its document, then failed to leave it, comes back from its data."""
    print("a page loaded with loadDataWithBaseURL that moved to a fragment of its own, then failed to leave it, is made "
          "again from its data:")
    gone = f"http://127.0.0.1:{closed_port()}/gone"
    seen = len(messages(log))
    answer = ctl(f"open apksim://webview?retain=4&fail={gone}")
    if answer.startswith("error"):
        fail(f"open: {answer}")
    wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
    screen = Screen(ctl, log, shots, seen)
    page_window(ctl, "the page to leave by a link")
    screen.expect("nav", {"red block": (*screen.at(360, 260), RED)})
    before = len(messages(log))
    screen.tap(40, 255)
    wait_message(log, before, lambda m: m == "visited " + PAGE_URL + "#moved", "the link to the page's #moved")
    wait_message(log, before, lambda m: m == "finished " + PAGE_URL + "#moved", "onPageFinished for the fragment")
    wait_message(log, before, lambda m: m.startswith(f"error {gone} "), "the navigation that fails")
    leave(ctl, "the page that moved to its fragment")
    wait_pages(ctl, 0, "the page was not freed with its activity")
    wait_message(log, before, lambda m: m == "detached loadUrl", "the app's calls on the detached WebView")
    seen = len(messages(log))
    answer = ctl("open apksim://webview?retain=4")
    if answer.startswith("error"):
        fail(f"open: {answer}")
    wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "the page made again from its data")
    screen = Screen(ctl, log, shots, seen)
    page_window(ctl, "the page made again")
    # Made again from the base URL, which has no server, the page is an error and not the red block.
    screen.expect("nav-again", {"red block": (*screen.at(360, 260), RED)})
    if any(m.startswith("error ") for m in messages(log)[seen:]):
        fail(f"the base URL was requested instead of the data: {messages(log)[seen:]}")
    leave(ctl, "the page made again")
    wait_pages(ctl, 0, "the page made again was not freed with its activity")


def check_failed_load(ctl, log):
    """A kept page whose first load failed, freed and attached again, tries the same URL again (not about:blank)."""
    print("a page whose load failed is made again with the same load:")
    url = f"http://127.0.0.1:{closed_port()}/first"
    for when in ("first", "attached again"):
        seen = len(messages(log))
        answer = ctl(f"open apksim://webview?retain=5&url={url}")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "started " + url, f"onPageStarted for {url}, {when}")
        wait_message(log, seen, lambda m: m.startswith(f"error {url} "), f"onReceivedError for {url}, {when}")
        wait_message(log, seen, lambda m: m == "finished " + url, f"onPageFinished for {url}, {when}")
        print(f"  {when}: {url} tried, and refused")
        leave(ctl, "the page that failed")
        wait_pages(ctl, 0, "the page that failed was not freed with its activity")
        wait_message(log, seen, lambda m: m == "detached loadUrl", "the app's calls on the detached WebView")


def check_late_load(ctl, log, shots):
    """A commit of an earlier load, heard after the app asked for another, is not taken for that load's."""
    print("a load asked for while an earlier one commits is what the kept page is made again from:")

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = b"<html><title>early</title><body style='margin:0;background:#ff00ff'></body></html>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    early = f"http://127.0.0.1:{server.server_address[1]}/early"
    try:
        for when, query in (("first", f"retain=7&late={early}"), ("attached again", "retain=7")):
            seen = len(messages(log))
            answer = ctl(f"open apksim://webview?{query}")
            if answer.startswith("error"):
                fail(f"open: {answer}")
            wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, f"onPageFinished for {PAGE_URL}, {when}")
            screen = Screen(ctl, log, shots, seen)
            page_window(ctl, f"the page of the later load, {when}")
            screen.expect("late", {"red block": (*screen.at(360, 260), RED)})
            if any(m.startswith("error ") for m in messages(log)[seen:]):
                fail(f"{when}: the base URL was requested instead of the data: {messages(log)[seen:]}")
            leave(ctl, "the page of the later load")
            wait_pages(ctl, 0, "the page was not freed with its activity")
            wait_message(log, seen, lambda m: m == "detached loadUrl", "the app's calls on the detached WebView")
    finally:
        server.shutdown()
        server.server_close()


def surface_points(screen, corner, page, over):
    """The points of ?layout=surface: the big SurfaceView around the WebView, the page's place and the small one's."""
    mid = screen.x + screen.w // 2
    x, y, w, h = corner
    return {
        "surface above the page": (mid, screen.y - 100, YELLOW),
        "surface below the page": (mid, screen.y + screen.h + 60, YELLOW),
        "the page's place": (*screen.at(360, 150), page),
        "the small surface's place": (x + w // 2, y + h // 2, over),
    }


def window_picture(ctl, shots, shot, name, picture, points, seconds=20):
    """The points of `shot` in another picture of the window (`wshot`, a recording's frame), once they have their colors.
    It may be at another scale, have the title bar on top and be colour matched to the Mac's display."""
    sw, sh = shot
    end = time.time() + seconds
    while True:
        picture()
        w, h, rows, bpp = read_png(shots / name)
        scale = w / sw
        top = h - round(sh * scale)
        bad = {}
        for label, (x, y, want) in points.items():
            got = pixel(rows, bpp, int(x * scale), top + int(y * scale))
            if not close(got, want, 80):
                bad[label] = (got, want)
        if not bad:
            print(f"  {name}: " + ", ".join(f"{label} {color}" for label, (_, _, color) in points.items()))
            return
        if time.time() >= end:
            fail(f"{name}: pixels (got, wanted) {bad} after {seconds} s")
        time.sleep(0.5)


def check_surface_layers(ctl, log, shots, window):
    """A WebView between two SurfaceViews: the layers are stacked as the views are drawn, not as their surfaces were made."""
    print("a WebView over a SurfaceView and under another, in a FrameLayout:")

    def painted(since):
        for what in ("surface", "corner"):
            wait_message(log, since, lambda m: m == f"painted {what} ok", f"painted {what} ok")

    def three_layers(what):
        until(ctl, f"{what}: not three native windows with frames",
              lambda n, b, l: n == 3 and all("frames=0" not in line and "placed below" in line for line in l))

    def look(name, page, over):
        points = surface_points(screen, corner, page, over)
        screen.expect(name, points)
        if window:
            def wshot():
                answer = ctl(f"wshot {shots / (name + '.ppm')}")
                if answer != "ok":
                    fail(f"wshot: {answer}")
            window_picture(ctl, shots, shot_size(ctl, shots, name), f"{name}.ppm", wshot, points)

    def tap_marker(front):
        before = len(messages(log))
        answer = ctl(f"tap {marker[0] + marker[2] // 2} {marker[1] + marker[3] // 2}")
        if answer.startswith("error"):
            fail(f"tap: {answer}")
        wait_message(log, before, lambda m: m == f"front {front}", f"front {front}")

    seen = len(messages(log))
    answer = ctl("open apksim://webview?layout=surface")
    if answer.startswith("error"):
        fail(f"open: {answer}")
    wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
    painted(seen)
    corner = tuple(int(v) for v in wait_message(log, seen, lambda m: m.startswith("corner "), "with the small surface's place")[1].split()[1:5])
    marker = tuple(int(v) for v in wait_message(log, seen, lambda m: m.startswith("marker "), "with the blue square's place")[1].split()[1:5])
    hider = tuple(int(v) for v in wait_message(log, seen, lambda m: m.startswith("hider "), "with the magenta square's place")[1].split()[1:5])
    screen = Screen(ctl, log, shots, seen)
    three_layers("the first screen")
    look("surface", RED, CYAN)
    before = len(messages(log))
    for command in ("home", "resume"):
        answer = ctl(command)
        if answer.startswith("error"):
            fail(f"{command}: {answer}")
        ctl("settle")
        time.sleep(1)
    painted(before)
    three_layers("after home and resume")
    look("surface-resumed", RED, CYAN)
    tap_marker("surface")
    # The big SurfaceView is drawn last, so its layer is over the page's and the small one's: the tree's order. A device
    # would keep the small one's surface over the big one's (made later, same sublayer) and show cyan there.
    look("surface-front", YELLOW, YELLOW)
    tap_marker("page")
    look("surface-page-front", RED, RED)

    def tap_hider(what):
        before = len(messages(log))
        answer = ctl(f"tap {hider[0] + hider[2] // 2} {hider[1] + hider[3] // 2}")
        if answer.startswith("error"):
            fail(f"tap: {answer}")
        wait_message(log, before, lambda m: m == f"page {what}", f"page {what}")

    # A WebView made GONE leaves the SurfaceView behind it to be seen, not its last page.
    tap_hider("gone")
    # The tree is now small, big, page: with the page gone the big SurfaceView is over the small one here (a device would
    # still show the small one's cyan, as above).
    look("surface-page-gone", YELLOW, YELLOW)
    tap_hider("shown")
    look("surface-page-shown", RED, RED)
    if window:
        if shutil.which("ffmpeg"):
            movie, last = shots / "window.mov", shots / "record.png"
            answer = ctl(f"record start {movie}")
            if answer.startswith("error"):
                fail(f"record start: {answer}")
            tap_marker("surface")
            time.sleep(0.5)
            tap_marker("page")
            time.sleep(1)
            answer = ctl("record stop")
            if answer.startswith("error"):
                fail(f"record stop: {answer}")

            def last_frame():
                subprocess.run(["ffmpeg", "-v", "error", "-y", "-sseof", "-1", "-i", str(movie), "-update", "1", str(last)], check=True)
            window_picture(ctl, shots, shot_size(ctl, shots, "record-shot"), last.name, last_frame,
                           surface_points(screen, corner, RED, RED), seconds=0)
        else:
            print("  no ffmpeg: the window recording is not checked")
    leave(ctl, "the screen with the surfaces")


def check_redirected_load(ctl, log, shots):
    """A kept page whose loadUrl, with a header, was redirected is made again at the redirect's end, with the header."""
    print("a redirected load with a header is made again at the redirect's end, with the header:")
    requests = []

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            requests.append((self.path, self.headers.get("X-Fixture")))
            if self.path == "/start":
                self.send_response(302)
                self.send_header("Location", "/end")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            body = b"<html><title>end</title><body style='margin:0;background:#00ffff'></body></html>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        for when, wanted in (("first", ["/start", "/end"]), ("attached again", ["/end"])):
            del requests[:]
            seen = len(messages(log))
            answer = ctl(f"open apksim://webview?retain=6&header=1&url={base}/start")
            if answer.startswith("error"):
                fail(f"open: {answer}")
            wait_message(log, seen, lambda m: m == f"finished {base}/end", f"onPageFinished for {base}/end, {when}")
            screen = Screen(ctl, log, shots, seen)
            page_window(ctl, f"the redirected page, {when}")
            screen.expect("redirect", {"the page's centre": (screen.x + screen.w // 2, screen.y + screen.h // 2, CYAN)})
            got = [r for r in requests if r[0] != "/favicon.ico"]
            if got != [(path, "1") for path in wanted]:
                fail(f"{when}: the server was asked (path, X-Fixture) {got}, wanted {[(path, '1') for path in wanted]}")
            print(f"  {when}: {', '.join(wanted)} with X-Fixture: 1")
            leave(ctl, "the redirected page")
            wait_pages(ctl, 0, "the redirected page was not freed with its activity")
            wait_message(log, seen, lambda m: m == "detached loadUrl", "the app's calls on the detached WebView")
    finally:
        server.shutdown()
        server.server_close()


def main():
    if sys.platform != "darwin" or platform.machine() != "arm64":
        print("webview check skipped: WKWebView is on a Mac only (Linux keeps Robolectric's WebView)")
        return
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=7450)
    ap.add_argument("--apk", default=str(ROOT / "testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk"))
    ap.add_argument("--window", action="store_true", help="only the SurfaceViews' screen, in a background window")
    ap.add_argument("--keep-shots")
    args = ap.parse_args()
    if not Path(args.apk).exists():
        fail(f"{args.apk} is not built (cd testapks/composeapp && ./gradlew :app:assembleDebug)")
    shots = Path(args.keep_shots) if args.keep_shots else Path(tempfile.mkdtemp(prefix="webview-check-"))
    shots.mkdir(parents=True, exist_ok=True)
    log = shots / "instance.log"
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
    with open(log, "w") as out:
        # No idle trim and no idle collection: a page freed only by a collection of its Java object is a leak this must see.
        mode = ["--window", "background"] if args.window else ["--headless"]
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", *mode, "--control", str(args.port), "--fresh",
                                 "--jvm", "-Dapksim.idleTrimMs=0", "--jvm", "-Dapksim.idleGcMB=1000000", args.apk],
                                stdout=out, stderr=subprocess.STDOUT, env=env)
    ctl = None
    try:
        ctl = Control(args.port, proc)
        # From the app's home, so that leaving the page returns there instead of ending the app.
        for _ in range(120):
            if "first-frame" in log.read_text():
                break
            time.sleep(0.25)
        if args.window:
            check_surface_layers(ctl, log, shots, True)
            print("webview check ok (--window)")
            remove(shots, args)
            return
        answer = ctl("open apksim://webview")
        if answer.startswith("error"):
            fail(f"open: {answer}")

        print("the callbacks:")
        i_finished, _ = wait_message(log, 0, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        wait_message(log, i_finished, lambda m: m.startswith("cookies "), "with the cookies (500 ms after the load)")
        got = messages(log)
        order = ["started " + PAGE_URL, "progress 10", "title Fixture", "progress 100", "finished " + PAGE_URL]
        previous = -1
        for want in order:
            if want not in got:
                fail(f"the app never logged {want!r}: {got}")
            i = got.index(want)
            if i < previous:
                fail(f"{want!r} came before the one preceding it in {order}: {got}")
            previous = i
        print("  " + " < ".join(order))
        errors = [m for m in got if m.startswith("error ")]
        if errors:
            fail(f"onReceivedError was called for a page that loads: {errors}")

        print("JavaScript, both ways:")
        for want in ("page echo java:hi", "page add 5", "page hidden undefined", "console console ok"):
            if want not in got:
                fail(f"the page's call did not reach the app, or got the wrong answer: {want!r} is not in {got}")
            print(f"  {want}")
        evaluated = [m for m in got if m.startswith("evaluate ")]
        if evaluated != ['evaluate "Fixture|42"']:
            fail(f'evaluateJavascript answered {evaluated}, wanted ["evaluate \\"Fixture|42\\""] (JSON, a string quoted)')
        print(f"  {evaluated[0]}")

        print("the cookies:")
        page_cookie = next((m for m in got if m.startswith("page cookie ")), "")
        java_cookie = next((m for m in got if m.startswith("cookies ")), "")
        if "fromjava=1" not in page_cookie or "fromjs=2" not in page_cookie:
            fail(f"document.cookie did not hold both the app's cookie and the page's: {page_cookie!r}")
        if "fromjava=1" not in java_cookie or "fromjs=2" not in java_cookie:
            fail(f"CookieManager did not hold both the app's cookie and the page's: {java_cookie!r}")
        print(f"  {page_cookie}; {java_cookie}")

        print("the page's pixels:")
        screen = Screen(ctl, log, shots, 0)
        page_window(ctl, "the page")
        w, h = screen.w, screen.h
        red_point = screen.at(360, 260)  # right of the field and the button, in the red block
        _, marker = wait_message(log, 0, lambda m: m.startswith("marker ") and not m.endswith(" 0 0"), "with the blue square's place")
        mx, my, mw, mh = (int(v) for v in marker.split()[1:5])
        right, bottom = mx + mw // 2, my + mh // 2
        screen.expect("first", {
            "white header": (screen.x + w // 2, screen.y - 10, WHITE),
            "red block": (*red_point, RED),
            "green below": (*screen.at(200, 500), GREEN),
            "blue square over the page": (right, bottom, BLUE),
        })
        before = len(messages(log))

        print("a tap on the text field and type:")
        screen.tap(100, 45)
        time.sleep(1)
        answer = ctl("type hello")
        if answer.startswith("error"):
            fail(f"type: {answer}")
        wait_message(log, before, lambda m: m == "page input hello", "page input hello: the typed text did not reach the field")
        print("  page input hello")

        print("a tap on the button:")
        screen.tap(170, 125)
        wait_message(log, before, lambda m: m == "page clicked", "page clicked: the tap did not reach the button")
        print("  page clicked")

        print("a tap on the link, which shouldOverrideUrlLoading keeps:")
        screen.tap(40, 195)
        wait_message(log, before, lambda m: m == "override apksim-fixture://next", "override apksim-fixture://next")
        time.sleep(1)
        if any(m.startswith("started apksim-fixture") for m in messages(log)):
            fail("the page navigated to the link that shouldOverrideUrlLoading returned true for")
        print("  override apksim-fixture://next, and the page stayed")

        print("a swipe scrolls the page:")
        screen = Screen(ctl, log, shots, 0)  # a keyboard may have changed the view's height
        x = screen.x + screen.w // 2
        answer = ctl(f"swipe {x} {screen.y + screen.h * 4 // 5} {x} {screen.y + screen.h // 5} 400")
        if answer.startswith("error"):
            fail(f"swipe: {answer}")
        _, scrolled = wait_message(log, before, lambda m: m.startswith("page scroll ") and int(m.split()[-1]) >= 100,
                                   "page scroll N, N at least 100: the swipe did not scroll the page")
        print(f"  {scrolled}")
        screen.expect("scrolled", {"the point that was red": (*red_point, GREEN)})

        print("after leaving the page:")
        leave(ctl, "the page")

        print("loadData, a solid magenta page:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?load=data")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the data page")
        screen.expect("data", {"the page's centre": (screen.x + screen.w // 2, screen.y + screen.h // 2, MAGENTA)})
        leave(ctl, "the data page")

        print("wrap_content in a ScrollView, as tall as the page (300 + 2000 CSS pixels):")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?layout=scroll")
        if answer.startswith("error"):
            fail(f"open: {answer}")

        def tall(m):
            parts = m.split()
            return m.startswith("at ") and len(parts) >= 7 and int(parts[4]) >= round(2300 * float(parts[6]))

        at, line = wait_message(log, seen, tall, "with the WebView as tall as its page: wrap_content measured it short")
        print(f"  {line}")
        screen = Screen(ctl, log, shots, at)
        page_window(ctl, "the tall page")
        screen.expect("tall", {"red block": (*screen.at(360, 260), RED)})
        leave(ctl, "the tall page")

        print("a WebView kept across a restart of its activity (?retain=1):")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?retain=1")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the kept page")
        screen.expect("kept", {"red block": (*screen.at(360, 260), RED)})
        # Rotated, recreated, rotated back: the activity is destroyed each time, and the page is not loaded again, still
        # shows, and still answers (a tap on its button reaches the page).
        for command in ("rotate", "recreate", "rotate"):
            seen = len(messages(log))
            answer = ctl(command)
            if answer.startswith("error"):
                fail(f"{command}: {answer}")
            ctl("settle")
            time.sleep(1)
            screen = Screen(ctl, log, shots, 0)
            page_window(ctl, f"after {command}")
            screen.expect(f"kept-{command}", {"red block": (*screen.at(360, 260), RED)})
            before = len(messages(log))
            screen.tap(170, 125)
            wait_message(log, before, lambda m: m == "page clicked", f"page clicked after {command}: the kept page does not answer")
            print("  page clicked")
            if any(m.startswith("started ") for m in messages(log)[seen:]):
                fail(f"{command}: the kept page was loaded again: {messages(log)[seen:]}")
        leave(ctl, "the kept page")

        print("wrap_content in a box that caps it (measured AT_MOST), shorter than the page:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?layout=capped")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        wait_message(log, seen, lambda m: m.startswith("at ") and int(m.split()[4]) > 0, "with the WebView laid out")
        time.sleep(1.5)  # the page's height arrives, and the view is measured again
        screen = Screen(ctl, log, shots, seen)
        if screen.h >= 3000:
            fail(f"the capped WebView is {screen.h} px high: the cap did not hold")
        page_window(ctl, "the capped page")
        screen.expect("capped", {"red block": (*screen.at(360, 260), RED)})
        before = len(messages(log))
        x = screen.x + screen.w // 2
        answer = ctl(f"swipe {x} {screen.y + screen.h * 4 // 5} {x} {screen.y + screen.h // 5} 400")
        if answer.startswith("error"):
            fail(f"swipe: {answer}")
        # Without the fix the page's viewport was as tall as its document, and nothing scrolled.
        _, scrolled = wait_message(log, before, lambda m: m.startswith("page scroll ") and int(m.split()[-1]) >= 100,
                                   "page scroll N, N at least 100: a page the cap made shorter than itself does not scroll")
        print(f"  {scrolled}")
        leave(ctl, "the capped page")

        print("a WebView below the screen, scrolled in by its ScrollView:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?layout=below")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        time.sleep(1)
        screen = Screen(ctl, log, shots, seen)
        width, height = shot_size(ctl, shots, "below-before")
        if screen.y < height:
            fail(f"the WebView is at y={screen.y} of a {height} px screen: it should start below it")
        bad = screen.look("below-first", {"the View above it": (width // 2, height // 2, (68, 68, 68))})
        if bad:
            fail(f"the first shot should show the dark View and no page: {bad}")
        print("  the first shot has the View above and no page")
        for i in range(6):
            x = width // 2
            answer = ctl(f"swipe {x} {height * 85 // 100} {x} {height * 15 // 100} 300")
            if answer.startswith("error"):
                fail(f"swipe: {answer}")
            time.sleep(0.8)
            places = at_lines(log, seen)
            if places and places[-1][1] + 700 < height:
                break
        else:
            fail(f"the ScrollView never brought the WebView on screen: {at_lines(log, seen)[-3:]}")
        screen = Screen(ctl, log, shots, seen)
        # A scroll does not redraw the WebView: its window must come from the scroll itself.
        page_window(ctl, "the page scrolled in")
        screen.expect("below", {"red block": (*screen.at(360, 260), RED)})
        leave(ctl, "the page below the screen")

        print("a WebView left without destroy() is freed with its activity:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?leak=1")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        wait_pages(ctl, 1, "the page")
        leave(ctl, "the leaking page")
        wait_pages(ctl, 0, "the WebView the app left without destroy() was not freed with its activity")
        print("  no page left after back")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?leak=1")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        for command in ("rotate", "rotate"):
            seen = len(messages(log))
            answer = ctl(command)
            if answer.startswith("error"):
                fail(f"{command}: {answer}")
            # The new activity makes a page of its own and loads it; the old activity's is freed once the new one is up.
            wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, f"onPageFinished after {command}")
            wait_pages(ctl, 1, f"after {command}: the old activity's page was not freed")
            print(f"  after {command}: one page")
        leave(ctl, "the leaking page")
        wait_pages(ctl, 0, "the last page was not freed")

        print("a kept WebView, freed while detached, and called then:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?retain=2")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the page to keep")
        screen.expect("kept2", {"red block": (*screen.at(360, 260), RED)})
        leave(ctl, "the kept page")
        wait_pages(ctl, 0, "the kept page was not freed when its activity ended")
        wait_message(log, seen, lambda m: m == "detached loadUrl", "the app's calls on the detached WebView")
        time.sleep(1.5)
        # A call that is not a load made a page of its own, which nothing loads and nothing frees (a javascript: URL and no
        # URL went through the load that makes one, which also left nothing of the kept page to show).
        if pages(ctl) != 0:
            fail(f"evaluateJavascript, loadUrl(\"javascript:...\") or loadUrl(null) on a freed, detached WebView made a page: {pages(ctl)} page(s)")
        print("  the calls made no page")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?retain=2")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "the kept page's load made again when it was attached")
        time.sleep(1)
        screen = Screen(ctl, log, shots, 0)
        page_window(ctl, "the kept page, attached again")
        screen.expect("kept2-again", {"red block": (*screen.at(360, 260), RED)})
        leave(ctl, "the kept page again")
        # The page made again was registered with the activity it is in: it goes with it.
        wait_pages(ctl, 0, "the kept page, attached again, was not freed with its activity: it was not registered with it")
        print("  no page left")

        print("a kept WebView under another activity, restarted by a configuration change there:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?retain=1")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + PAGE_URL, "onPageFinished for " + PAGE_URL)
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the page to cover")
        screen.expect("covered", {"red block": (*screen.at(360, 260), RED)})
        before = len(messages(log))
        screen.tap(100, 45)
        time.sleep(1)
        answer = ctl("type abc")
        if answer.startswith("error"):
            fail(f"type: {answer}")
        wait_message(log, before, lambda m: m == "page input abc", "page input abc")
        answer = ctl("open apksim://timer")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        time.sleep(1)
        seen = len(messages(log))
        answer = ctl("rotate")
        if answer.startswith("error"):
            fail(f"rotate: {answer}")
        ctl("settle")
        # Long enough for the restarted activity to resume, take its page in and, if it was going to, free it.
        time.sleep(3)
        back = len(messages(log))
        answer = ctl("back")
        if answer.startswith("error"):
            fail(f"back: {answer}")
        ctl("settle")
        wait_message(log, back, lambda m: m == 'field "abc"',
                     "the typed text in the kept page after the restart: the page was freed and loaded again")
        time.sleep(2)
        later = messages(log)[seen:]
        if any(m.startswith("started ") for m in later) or 'field ""' in later:
            fail(f"the kept page was freed while the activity was covered and loaded again: {later}")
        print('  the page was not loaded again, the field holds "abc"')
        screen = Screen(ctl, log, shots, back)
        page_window(ctl, "the kept page, uncovered")
        screen.expect("uncovered", {"red block": (*screen.at(360, 260), RED)})
        before = len(messages(log))
        screen.tap(170, 125)
        wait_message(log, before, lambda m: m == "page clicked", "page clicked: the kept page does not answer")
        answer = ctl("rotate")
        if answer.startswith("error"):
            fail(f"rotate: {answer}")
        ctl("settle")
        time.sleep(1)
        screen = Screen(ctl, log, shots, 0)
        page_window(ctl, "after rotating back")
        screen.expect("uncovered-back", {"red block": (*screen.at(360, 260), RED)})
        leave(ctl, "the uncovered page")
        wait_pages(ctl, 0, "the page was not freed when its activity ended")

        print("a page that moved with pushState is made again at its URL (a file: page):")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?file=push&retain=3")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        _, line = wait_message(log, seen, lambda m: m.startswith("file path "), "the app's file path")
        path = line[len("file path "):]
        if not path.startswith("/storage/emulated/0/"):
            fail(f"getExternalFilesDir is not a device path: {path}")
        file_url = "file://" + path
        wait_message(log, seen, lambda m: m == "finished " + file_url,
                     f"onPageFinished with the device path {file_url} (a host path in the URL is the mapping missing)")
        wait_message(log, seen, lambda m: m == "console pushed", "the page's history.pushState")
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the file page")
        screen.expect("file", {"the page's centre": (screen.x + screen.w // 2, screen.y + screen.h // 2, CYAN)})
        print(f"  finished {file_url}")
        leave(ctl, "the file page")
        wait_pages(ctl, 0, "the kept file page was not freed with its activity")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?file=push&retain=3")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, seen, lambda m: m == "finished " + file_url + "?detail=1",
                     "the page made again at the URL pushState gave it, not the one it was loaded at")
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the file page, attached again")
        screen.expect("file-again", {"the page's centre": (screen.x + screen.w // 2, screen.y + screen.h // 2, CYAN)})
        print(f"  finished {file_url}?detail=1")
        leave(ctl, "the file page again")
        wait_pages(ctl, 0, "the file page, attached again, was not freed with its activity")

        check_data_page(ctl, log, shots)

        print("a file: URL names a device path:")
        seen = len(messages(log))
        answer = ctl("open apksim://webview?file=1")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        _, line = wait_message(log, seen, lambda m: m.startswith("file path "), "the app's file path")
        file_url = "file://" + line[len("file path "):]
        wait_message(log, seen, lambda m: m == "finished " + file_url, f"onPageFinished with {file_url}")
        screen = Screen(ctl, log, shots, seen)
        page_window(ctl, "the file page")
        screen.expect("file-plain", {"the page's centre": (screen.x + screen.w // 2, screen.y + screen.h // 2, CYAN)})
        leave(ctl, "the file page")
        wait_pages(ctl, 0, "the file page was not freed")
        check_failed_load(ctl, log)
        check_redirected_load(ctl, log, shots)
        check_late_load(ctl, log, shots)
        check_surface_layers(ctl, log, shots, False)
    finally:
        try:
            if ctl:
                ctl("quit")
        except Exception:
            pass
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.terminate()
    for lost in ("1", "all"):
        check_lost_cookie_answer(args, shots, env, lost)
    print("webview check ok")
    remove(shots, args)


def check_lost_cookie_answer(args, shots, env, lost):
    """The store never answers (webview.md): the load and onPageFinished go on after the limit."""
    what = "no cookie answer at all" if lost == "all" else "a lost answer to the page's setCookie"
    print(f"{what} does not hold the load for good:")
    log = shots / f"lost-cookie-{lost}.log"
    with open(log, "w") as out:
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--control", str(args.port), "--fresh",
                                 args.apk], stdout=out, stderr=subprocess.STDOUT,
                                env=dict(env, APKSIM_TEST_DROP_COOKIE_ANSWER=lost))
    ctl = None
    try:
        ctl = Control(args.port, proc)
        answer = ctl("open apksim://webview")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        wait_message(log, 0, lambda m: m == "finished " + PAGE_URL, f"onPageFinished after {what}", 40)
        if "the cookie store did not answer" not in log.read_text():
            fail("no answer was lost: the hook did not run")
        print("  the page finished once the operation was given up")
    finally:
        try:
            if ctl:
                ctl("quit")
        except Exception:
            pass
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.terminate()


def remove(shots, args):
    """The shots and the log of a run that passed, unless they were asked for."""
    if not args.keep_shots:
        shutil.rmtree(shots)


main()
