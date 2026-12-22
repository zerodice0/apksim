#!/usr/bin/env python3
"""Native code drawing into a SurfaceView through ANativeWindow reaches the screen (issue 899), and Java EGL into a
TextureView (issue 900), and what native code queues into an ImageReader's Surface is its next Image.

On the test app's apksim://nativewindow page (NativeWindowActivity: one SurfaceView that libnativewindowfixture.so draws
into with ANativeWindow_lock, its top half red and its bottom half green, and a blue square of ordinary Views above it)
this starts a headless instance of its own and checks, in `shot`:
  - the view's top half is red and its bottom half green, and the blue square is over them (the app's frame is composed
    over the surface's frames, which fill the hole the view punched);
  - again after `recreate` and after `rotate`, which give the view a new surface (and the native code a new window): the
    `video` report's native window lines say the old window's buffers were freed (one window, as many buffers as one
    window has, never more than three);
  - after the page is left, no window and no buffer is left;
  - `?parent=invisible`, the SurfaceView inside an INVISIBLE parent: its surface comes all the same (surfaceChanged in the
    log, a frame queued), and the two halves show once the parent does (a tap on the blue square);
  - `?ontop=1`, the SurfaceView above the window (setZOrderOnTop): red where the blue square is, which it covers; a
    Dialog it shows then (a tap there) is over the surface, which its dim dims, and still covers the blue square; once
    the Dialog is gone the view is above the window again. `?ontop=popup`: the same with a PopupWindow, which dims nothing;
    `?ontop=hide`, over a second SurfaceView below the window (yellow): once its parent is hidden (GONE) the second view
    shows through its hole, with the blue square over it, and none of the hidden view's halves; shown again, it is on top;
  - `?toggle=1` and `?toggle=order`: setZOrderOnTop, and setCompositionOrder(0), on and off while the surface is up: the
    surface covers the blue square and uncovers it at once;
  - the same page with `?view=texture`, a TextureView drawn into through its SurfaceTexture's Surface: the same pixels
    (its frames reach the view as pictures, drawn with the app's frame), and again no window left;
  - with `--gles on` (the instance here has it), apksim://gltexture (GltextureActivity: a thread of the app's own draws
    into a TextureView with EGL14, clears to green and swaps): the view is green in `shot` and the app's getBitmap() centre
    pixel, 60 frames in, is #ff00cc00 in the log; `?view=surface`, a GLSurfaceView drawn the same way (EGL10 underneath):
    green in `shot`; no window left after either page;
  - `?view=imagereader` on the nativewindow page: native code draws into an ImageReader's Surface (a window with no
    view), and the log says what Java got: the first Image's RGBA pixels (red over green), the last of three solid frames as
    the latest Image with every frame heard by the listener, five posts into a reader whose two Images the app holds that do
    not wait, the Image's HardwareBuffer read by native code, an AHardwareBuffer native code filled wrapped into a Bitmap;
    and the closed reader leaves no window and no buffer.
The instance is quit at the end (its own control port only).

  scripts/nativewindow-check.py [--port 7420] [--apk APK] [--keep-shots DIR]

APK defaults to the test app's debug build (cd testapks/composeapp && ./gradlew :app:assembleDebug). Exits non-zero with
the reason on the first failure.
"""
import argparse
import os
import re
import socket
import struct
import subprocess
import sys
import tempfile
import time
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RED, GREEN, BLUE, YELLOW = (255, 0, 0), (0, 255, 0), (0, 0, 255), (255, 255, 0)


def fail(why):
    print(f"nativewindow check FAILED: {why}", file=sys.stderr)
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
    """(width, height, rows of RGBA bytes) of a PNG with 8-bit RGB or RGBA pixels, not interlaced."""
    d = Path(path).read_bytes()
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


def check_shot(ctl, path, when, marker, covered=False):
    answer = ctl(f"shot {path}")
    if answer != "ok":
        fail(f"{when}: shot: {answer}")
    w, h, rows, bpp = read_png(path)
    at = lambda fx, fy: pixel(rows, bpp, int(w * fx), int(h * fy))
    got = {"top": at(0.5, 0.25), "bottom": at(0.5, 0.75)}
    if marker:
        got["marker"] = at(0.03, 0.02)
    want = {"top": RED, "bottom": GREEN, "marker": RED if covered else BLUE}
    bad = {k: (v, want[k]) for k, v in got.items() if v != want[k]}
    if bad:
        fail(f"{when}: pixels (got, wanted) {bad} in {path} ({w}x{h})")
    print(f"  {when}: {w}x{h}: top {got['top']}, bottom {got['bottom']}" + (f", marker {got['marker']}" if marker else ""))


def check_covered_by_window(ctl, path, when, dim):
    """A window of 400x400 yellow over an on-top SurfaceView: it shows, and around it the surface still covers its own
    window's blue square. `dim`: the window dims what is under it (a Dialog: 0.6)."""
    answer = ctl(f"shot {path}")
    if answer != "ok":
        fail(f"{when}: shot: {answer}")
    w, h, rows, bpp = read_png(path)
    at = lambda fx, fy: pixel(rows, bpp, int(w * fx), int(h * fy))
    got = {"window": at(0.5, 0.5), "top": at(0.5, 0.25), "bottom": at(0.5, 0.75), "marker": at(0.03, 0.02)}
    level = 102 if dim else 255
    near = lambda v, want: all(abs(a - b) <= 2 for a, b in zip(v, want))
    want = {"window": (255, 255, 0), "top": (level, 0, 0), "bottom": (0, level, 0), "marker": (level, 0, 0)}
    bad = {k: (v, want[k]) for k, v in got.items() if not near(v, want[k])}
    if bad:
        fail(f"{when}: pixels (got, wanted) {bad} in {path} ({w}x{h})")
    print(f"  {when}: {w}x{h}: " + ", ".join(f"{k} {v}" for k, v in got.items()))


def check_green(ctl, path, when):
    """The view fills the screen with (0, 204, 0): what a thread clearing to (0, 0.8, 0) shows."""
    answer = ctl(f"shot {path}")
    if answer != "ok":
        fail(f"{when}: shot: {answer}")
    w, h, rows, bpp = read_png(path)
    got = {name: pixel(rows, bpp, int(w * fx), int(h * fy)) for name, (fx, fy) in
           {"center": (0.5, 0.5), "top left": (0.1, 0.1), "bottom right": (0.9, 0.9)}.items()}
    bad = {k: v for k, v in got.items() if v != (0, 204, 0)}
    if bad:
        fail(f"{when}: pixels {bad}, wanted (0, 204, 0), in {path} ({w}x{h})")
    print(f"  {when}: {w}x{h}: {got['center']} at the centre and the corners")


def log_line(log, needle, seconds=30):
    """The first line of the instance's log with `needle`, once it is there."""
    end = time.time() + seconds
    while time.time() < end:
        for line in log.read_text(errors="replace").splitlines():
            if needle in line:
                return line
        time.sleep(0.25)
    fail(f"no log line with {needle!r} after {seconds} s")


def canvas_line(log, needle):
    """The log line of a Java canvas draw: a full-window canvas, the dirty rectangle widened to it, a second lock refused."""
    line = log_line(log, "nativewindow: " + needle).split("nativewindow: ", 1)[1]
    m = re.search(r"canvas \S+ (\d+)x(\d+) dirty=(\S+) density=(\d+) second=(\S+)", line)
    if not m:
        fail(f"a canvas draw the check cannot read: {line!r}")
    w, h = m[1], m[2]
    if m[3] != f"[0,0][{w},{h}]" or m[5] != "IllegalArgumentException":
        fail(f"wanted the dirty rectangle widened to {w}x{h} and a second lock refused: {line!r}")
    if m[4] != "0":
        fail(f"a Surface's Canvas has no density (a Canvas over a Bitmap takes the Bitmap's): {line!r}")
    print(f"  {line}")
    return line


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


def window_id(lines):
    return int(re.search(r"id=(\d+)", lines[0])[1])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=7420)
    ap.add_argument("--apk", default=str(ROOT / "testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk"))
    ap.add_argument("--keep-shots")
    args = ap.parse_args()
    if not Path(args.apk).exists():
        fail(f"{args.apk} is not built (cd testapks/composeapp && ./gradlew :app:assembleDebug)")
    shots = Path(args.keep_shots) if args.keep_shots else Path(tempfile.mkdtemp(prefix="nativewindow-check-"))
    shots.mkdir(parents=True, exist_ok=True)
    log = shots / "instance.log"
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
    with open(log, "w") as out:
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--gles", "on", "--control", str(args.port), "--fresh", args.apk],
                                stdout=out, stderr=subprocess.STDOUT, env=env)
    ctl = None
    try:
        ctl = Control(args.port, proc)
        # From the app's home, so that leaving the page returns there instead of ending the app.
        for _ in range(120):
            if "first-frame" in log.read_text():
                break
            time.sleep(0.25)
        answer = ctl("open apksim://nativewindow")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        print("one window, a SurfaceView:")
        _, buffers, lines = until(ctl, "no native window after the page opened", lambda n, b, l: n == 1 and b >= 1)
        if "kind=SurfaceView" not in lines[0]:
            fail(f"the window is not the SurfaceView's: {lines}")
        until(ctl, "no frame queued", lambda n, b, l: n == 1 and "frames=0" not in l[0])
        ctl("settle")
        check_shot(ctl, str(shots / "first.png"), "first surface", marker=True)
        first = window_id(windows(ctl)[2])

        for command in ("recreate", "rotate"):
            print(f"after {command}:")
            answer = ctl(command)
            if answer.startswith("error"):
                fail(f"{command}: {answer}")
            _, _, lines = until(ctl, f"{command}: the new window is not the only one",
                                lambda n, b, l: n == 1 and l and window_id(l) != first and "frames=0" not in l[0])
            first = window_id(lines)
            ctl("settle")
            check_shot(ctl, str(shots / f"{command}.png"), command, marker=True)
            n, buffers, _ = windows(ctl)
            if buffers > 3:
                fail(f"{command}: {buffers} buffers held for one window: the old window's were not freed")

        print("after leaving the page:")
        answer = ctl("back")
        if answer.startswith("error"):
            fail(f"back: {answer}")
        until(ctl, "the window and its buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("a SurfaceView inside an INVISIBLE parent:")
        answer = ctl("open apksim://nativewindow?parent=invisible")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        until(ctl, "no frame queued into the hidden SurfaceView's window", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
        answer = ctl("tap 60 60")
        if answer.startswith("error"):
            fail(f"tap: {answer}")
        ctl("settle")
        check_shot(ctl, str(shots / "parent-shown.png"), "parent shown", marker=True)
        ctl("back")
        until(ctl, "the window and its buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("a SurfaceView on top of the window (setZOrderOnTop):")
        answer = ctl("open apksim://nativewindow?ontop=1")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        until(ctl, "no frame queued into the on-top SurfaceView's window", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
        ctl("settle")
        check_shot(ctl, str(shots / "on-top.png"), "on top", marker=True, covered=True)
        for page, name, dim in (("1", "a Dialog", True), ("popup", "a PopupWindow", False)):
            if page != "1":
                ctl("back")
                until(ctl, "the window and its buffers were not freed", lambda n, b, l: n == 0 and b == 0)
                ctl(f"open apksim://nativewindow?ontop={page}")
                until(ctl, "no frame queued into the on-top SurfaceView's window", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
                ctl("settle")
            ctl("tap 60 60")
            ctl("settle")
            check_covered_by_window(ctl, str(shots / f"on-top-{page}.png"), f"{name} over it", dim)
            ctl("back")
            until(ctl, f"the view is not above its window again once {name} is gone",
                  lambda n, b, l: n == 1 and l and "placed above" in l[0])
            ctl("settle")
            check_shot(ctl, str(shots / f"on-top-{page}-gone.png"), f"{name} gone", marker=True, covered=True)
        ctl("back")
        until(ctl, "the window and its buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        ctl("open apksim://nativewindow?ontop=hide")
        until(ctl, "no frame queued into the two SurfaceViews' windows", lambda n, b, l: n == 2 and not any("frames=0" in x for x in l))
        ctl("settle")
        check_shot(ctl, str(shots / "on-top-hide.png"), "on top, parent shown", marker=True, covered=True)
        ctl("tap 60 60")
        until(ctl, "the hidden view's layer is still above its window", lambda n, b, l: n == 2 and not any("placed above" in x for x in l))
        ctl("settle")
        path = str(shots / "on-top-hidden.png")
        answer = ctl(f"shot {path}")
        if answer != "ok":
            fail(f"parent hidden: shot: {answer}")
        w, h, rows, bpp = read_png(path)
        got = {k: pixel(rows, bpp, int(w * fx), int(h * fy)) for k, fx, fy in (("top", 0.5, 0.25), ("bottom", 0.5, 0.75), ("marker", 0.03, 0.02))}
        if got["marker"] != BLUE or got["top"] != YELLOW or got["bottom"] != YELLOW:
            fail(f"parent hidden: pixels {got} in {path}, wanted the blue square over the second view's yellow")
        print(f"  parent hidden: {got}")
        ctl("tap 60 60")
        until(ctl, "the view shown again is not above its window", lambda n, b, l: n == 2 and any("placed above" in x for x in l))
        ctl("settle")
        check_shot(ctl, str(shots / "on-top-shown-again.png"), "parent shown again", marker=True, covered=True)
        ctl("back")
        until(ctl, "the window and its buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        for page, name in (("1", "setZOrderOnTop"), ("order", "setCompositionOrder")):
            print(f"{name} while the surface is up:")
            answer = ctl(f"open apksim://nativewindow?toggle={page}")
            if answer.startswith("error"):
                fail(f"open: {answer}")
            until(ctl, "no frame queued into the SurfaceView's window", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
            ctl("settle")
            check_shot(ctl, str(shots / f"toggle-{page}.png"), "below", marker=True)
            for above in (True, False):
                ctl("tap 60 60")
                ctl("settle")
                check_shot(ctl, str(shots / f"toggle-{page}-{above}.png"), "switched above" if above else "switched back",
                           marker=True, covered=above)
            ctl("back")
            until(ctl, "the window and its buffers were not freed", lambda n, b, l: n == 0 and b == 0)
            print("  no window, no buffer")

        print("a TextureView:")
        answer = ctl("open apksim://nativewindow?view=texture")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        _, _, lines = until(ctl, "no native window after the TextureView page opened",
                            lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
        if "kind=TextureView" not in lines[0]:
            fail(f"the window is not the TextureView's: {lines}")
        ctl("settle")
        check_shot(ctl, str(shots / "texture.png"), "texture view", marker=True)
        ctl("back")
        until(ctl, "the TextureView's window and buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("a TextureView drawn into by the app's own EGL14 thread:")
        answer = ctl("open apksim://gltexture")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        center = log_line(log, "gltexture: center")
        if not center.endswith("center #ff00cc00"):
            fail(f"getBitmap's centre pixel is not #ff00cc00: {center}")
        print(f"  {center.split('I/')[-1]}")
        _, _, lines = until(ctl, "no native window for the GL TextureView", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
        if "kind=TextureView" not in lines[0]:
            fail(f"the window is not the TextureView's: {lines}")
        check_green(ctl, str(shots / "gltexture.png"), "texture view")
        ctl("back")
        until(ctl, "the GL TextureView's window and buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("a GLSurfaceView:")
        answer = ctl("open apksim://gltexture?view=surface")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        log_line(log, "gltexture: surface 60 frames drawn")
        _, _, lines = until(ctl, "no native window for the GLSurfaceView", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
        if "kind=SurfaceView" not in lines[0]:
            fail(f"the window is not the SurfaceView's: {lines}")
        check_green(ctl, str(shots / "glsurface.png"), "surface view")
        ctl("back")
        until(ctl, "the GLSurfaceView's window and buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("a SurfaceView drawn into with a Java Canvas (SurfaceHolder.lockCanvas):")
        answer = ctl("open apksim://nativewindow?draw=canvas")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        line = canvas_line(log, "canvas surfaceChanged")
        _, _, lines = until(ctl, "no native window for the canvas SurfaceView", lambda n, b, l: n == 1 and l and "frames=0" not in l[0])
        if "kind=SurfaceView" not in lines[0]:
            fail(f"the window is not the SurfaceView's: {lines}")
        ctl("settle")
        check_shot(ctl, str(shots / "canvas-surface.png"), "canvas surface view", marker=True)
        ctl("back")
        until(ctl, "the canvas SurfaceView's window and buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("a TextureView drawn into with a Java Canvas (Surface.lockCanvas):")
        answer = ctl("open apksim://nativewindow?view=texture&draw=canvas")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        canvas_line(log, "canvas textureAvailable")
        ctl("settle")
        # The frame is the view's picture (CanvasFrames), not a native window's: no window exists for it.
        check_shot(ctl, str(shots / "canvas-texture.png"), "canvas texture view", marker=True)
        n, b, lines = windows(ctl)
        if n != 0 or b != 0:
            fail(f"a TextureView drawn with a Canvas has no native window: {lines}")
        ctl("back")
        print("  no window, no buffer")

        print("an ImageReader drawn into with a Java Canvas:")
        answer = ctl("open apksim://nativewindow?view=imagereader&draw=canvas")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        log_line(log, "nativewindow: canvas imagereader done")
        line = log_line(log, "nativewindow: canvas imagereader 64x48").split("nativewindow: ", 1)[1]
        if "density=0 second=IllegalArgumentException top=255,0,0,255 bottom=0,255,0,255" not in line:
            fail(f"the reader's Image after a canvas: {line!r}")
        print(f"  {line}")
        until(ctl, "the closed ImageReader's window and buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")

        print("an ImageReader drawn into with a hardware Canvas (Surface.lockHardwareCanvas, as Flutter's platform views do):")
        answer = ctl("open apksim://nativewindow?view=imagereader&draw=hardware")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        line = log_line(log, "nativewindow: hardware imagereader").split("nativewindow: ", 1)[1]
        if line != "hardware imagereader drew listener=1":
            fail(f"a hardware canvas into an ImageReader: {line!r}")
        print(f"  {line}")

        print("an ImageReader:")
        answer = ctl("open apksim://nativewindow?view=imagereader")
        if answer.startswith("error"):
            fail(f"open: {answer}")
        log_line(log, "nativewindow: imagereader done")
        lines = log.read_text(errors="replace").splitlines()
        wanted = {
            "halves": ("imagereader halves", "64x48 format 1 planes 1 rowStride 256 pixelStride 4 top=255,0,0,255 bottom=0,255,0,255"),
            "latest": ("imagereader latest", "0,255,0,255 listener=4 again=null"),
            "held": ("imagereader held", "1,1,1,255 2,2,2,255: 5 of 5 posts ok"),
            "hardware buffer": ("imagereader hardwarebuffer", "64x48 image=1,2,3,255 native=#ff030201"),
            "wrapped": ("hardwarebuffer wrap", "8x4 pixel=#ff0a141e"),
        }
        for name, (what, rest) in wanted.items():
            line = next((l.split("nativewindow: ", 1)[1] for l in lines if "nativewindow: " + what in l), None)
            if line is None or rest not in line:
                fail(f"{name}: wanted {what} {rest!r}, the log has {line!r}")
            print(f"  {name}: {line}")
        waited = int(re.search(r" in (\d+) ms", next(l for l in lines if "imagereader held" in l))[1])
        if waited > 1000:
            fail(f"five posts into a reader whose Images the app holds took {waited} ms: the producer waited for the app")
        until(ctl, "the closed ImageReader's window and buffers were not freed", lambda n, b, l: n == 0 and b == 0)
        print("  no window, no buffer")
        print("nativewindow check ok")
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
    if not args.keep_shots:
        for p in shots.glob("*"):
            p.unlink()
        shots.rmdir()


if __name__ == "__main__":
    main()
