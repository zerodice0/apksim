#!/usr/bin/env python3
"""Native code drawing into a SurfaceView through ANativeWindow reaches the screen (issue 899).

On the test app's apksim://nativewindow page (NativeWindowActivity: one SurfaceView that libnativewindowfixture.so draws
into with ANativeWindow_lock, its top half red and its bottom half green, and a blue square of ordinary Views above it)
this starts a headless instance of its own and checks, in `shot`:
  - the view's top half is red and its bottom half green, and the blue square is over them (the app's frame is composed
    over the surface's frames, which fill the hole the view punched);
  - again after `recreate` and after `rotate`, which give the view a new surface (and the native code a new window): the
    `video` report's native window lines say the old window's buffers were freed (one window, as many buffers as one
    window has, never more than three);
  - after the page is left, no window and no buffer is left;
  - the same page with `?view=texture`, a TextureView drawn into through its SurfaceTexture's Surface: the same pixels
    (its frames reach the view as pictures, drawn with the app's frame), and again no window left.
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
RED, GREEN, BLUE = (255, 0, 0), (0, 255, 0), (0, 0, 255)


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


def check_shot(ctl, path, when, marker):
    answer = ctl(f"shot {path}")
    if answer != "ok":
        fail(f"{when}: shot: {answer}")
    w, h, rows, bpp = read_png(path)
    at = lambda fx, fy: pixel(rows, bpp, int(w * fx), int(h * fy))
    got = {"top": at(0.5, 0.25), "bottom": at(0.5, 0.75)}
    if marker:
        got["marker"] = at(0.03, 0.02)
    want = {"top": RED, "bottom": GREEN, "marker": BLUE}
    bad = {k: (v, want[k]) for k, v in got.items() if v != want[k]}
    if bad:
        fail(f"{when}: pixels (got, wanted) {bad} in {path} ({w}x{h})")
    print(f"  {when}: {w}x{h}: top {got['top']}, bottom {got['bottom']}" + (f", marker {got['marker']}" if marker else ""))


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
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--control", str(args.port), "--fresh", args.apk],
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


main()
