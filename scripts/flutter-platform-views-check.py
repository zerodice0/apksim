#!/usr/bin/env python3
"""Flutter's platform views show, take touches and do not hang, in the three ways Flutter composes them.

The Flutter fixture (testapks/flutterapp, docs/internals/flutter.md) has three screens with the same Android view in
Flutter's tree, between two lines of Flutter text: its top half red, its bottom half green, logging each touch it gets
(`fixture: native touch DOWN x,y`, in its own pixels):
  - `/hybrid`: Hybrid Composition (`initExpensiveAndroidView`): the Android view itself in the window, Flutter's frames
    in FlutterImageViews (ImageReaders native code fills) above and below it;
  - `/texture`: Texture Layer composition (`AndroidView`): Flutter's PlatformViewWrapper draws the view into an
    ImageReader's Surface with lockHardwareCanvas, and the engine draws the reader's Images as a texture;
  - `/virtual`: the same AndroidView around a view with a SurfaceView in it, which Flutter puts on a virtual display: a
    Presentation on that display draws into the reader's Surface, and touches go to it through the engine.
For each this starts from the home screen of one headless instance (port 7440, --anr-timeout 5, so a main thread that
stops answering ends the run) and checks, in `shot`:
  - a red band over a green band of the same height, across the screen, below the app bar and the first text line (not
    at the top of the screen, where a virtual display's window would be if it were shown as a window of the screen);
  - a tap in each half reaches the view at its own coordinates (the log line), and the instance still answers;
  - with --window, the same pixels in `wshot`, the window's own picture.
The diagnostic profile build (Skia's software rasterizer, no texture import) draws only `/hybrid`: there the other two
are checked for touches and for not hanging, the taps going where `/hybrid` showed the view.
The instance is quit at the end (its own control port only).

  scripts/flutter-platform-views-check.py [--apk APK] [--port 7440] [--window] [--keep-shots DIR]

APK defaults to the fixture's arm64 release build (FLUTTER=path/to/flutter testapks/flutterapp/build.sh); the profile
build is the other one to run. Mac only. Exits non-zero with the reason on the first failure.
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
ROUTES = ("hybrid", "texture", "virtual")


def fail(why):
    print(f"flutter platform views check FAILED: {why}", file=sys.stderr)
    sys.exit(1)


class Control:
    def __init__(self, port, proc):
        self.proc = proc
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
        try:
            self.f.write(cmd + "\n")
            self.f.flush()
            answer = self.f.readline()
        except OSError:
            answer = ""
        if not answer:
            time.sleep(1)
            fail(f"{cmd}: no answer (instance exit code {self.proc.poll()})")
        return answer.strip()


def read_png(path):
    """(width, height, rows of bytes, bytes per pixel) of a PNG with 8-bit RGB or RGBA pixels, not interlaced, or of a
    binary PPM (what `wshot` writes)."""
    d = Path(path).read_bytes()
    if d[:2] == b"P6":
        fields, pos = [], 2
        while len(fields) < 3:
            m = re.compile(rb"\s*(#[^\n]*\n\s*)*(\d+)").match(d, pos)
            fields.append(int(m[2]))
            pos = m.end()
        w, h = fields[0], fields[1]
        pixels = d[pos + 1:]
        return w, h, [pixels[y * w * 3:(y + 1) * w * 3] for y in range(h)], 3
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


def bands(path):
    """((red top, red end), (green top, green end), width, height) down three columns that agree, or a reason they do not."""
    w, h, rows, bpp = read_png(path)
    found = []
    for x in (w // 10, w // 2, w - w // 10):
        runs, prev = [], "start"
        for y in range(h):
            p = tuple(rows[y][x * bpp:x * bpp + 3])
            # Near, not equal: the window's picture is colour-matched to the Mac's display.
            colour = "red" if p[0] > 200 and p[1] < 60 and p[2] < 60 else "green" if p[1] > 200 and p[0] < 60 and p[2] < 60 else None
            if colour != prev:
                runs.append([colour, y, y + 1])
                prev = colour
            else:
                runs[-1][2] = y + 1
        coloured = [r for r in runs if r[0]]
        if [r[0] for r in coloured] != ["red", "green"]:
            return f"column {x}: coloured bands {[(r[0], r[1], r[2]) for r in coloured]}, wanted one red over one green"
        found.append(((coloured[0][1], coloured[0][2]), (coloured[1][1], coloured[1][2])))
    if len(set(found)) != 1:
        return f"the columns differ: {found}"
    return found[0][0], found[0][1], w, h


def until_bands(ctl, path, when, command="shot", seconds=15):
    """The bands once two captures half a second apart agree (the route's transition has ended)."""
    end, last = time.time() + seconds, None
    while True:
        answer = ctl(f"{command} {path}")
        if answer != "ok":
            fail(f"{when}: {command}: {answer}")
        got = bands(path)
        if not isinstance(got, str):
            (rt, re_), (gt, ge), w, h = got
            if re_ != gt:
                got = f"red {rt}-{re_} and green {gt}-{ge} do not meet"
            elif abs((re_ - rt) - (ge - gt)) > 2:
                got = f"red {rt}-{re_} and green {gt}-{ge} differ in height"
            elif rt < h // 10:
                got = f"the view starts at y={rt}, over the app bar"
            elif got == last:
                return got
        last = got
        if time.time() >= end:
            fail(f"{when}: {got} in {path}")
        time.sleep(0.5)


def log_lines(log, needle):
    return [line for line in log.read_text(errors="replace").splitlines() if needle in line]


def log_line(log, needle, seconds=30, after=0):
    end = time.time() + seconds
    while time.time() < end:
        lines = log_lines(log, needle)
        if len(lines) > after:
            return lines[after]
        time.sleep(0.25)
    fail(f"no log line with {needle!r} after {seconds} s")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=7440)
    ap.add_argument("--apk", default=str(ROOT / "testapks/flutterapp/build/app/outputs/flutter-apk/app-arm64-v8a-release.apk"))
    ap.add_argument("--window", action="store_true", help="run in a background window and check wshot as well")
    ap.add_argument("--keep-shots")
    args = ap.parse_args()
    if not Path(args.apk).exists():
        fail(f"{args.apk} is not built (FLUTTER=path/to/flutter testapks/flutterapp/build.sh)")
    shots = Path(args.keep_shots) if args.keep_shots else Path(tempfile.mkdtemp(prefix="flutter-platform-views-check-"))
    shots.mkdir(parents=True, exist_ok=True)
    log = shots / "instance.log"
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
    mode = ["--window", "background"] if args.window else ["--headless"]
    with open(log, "w") as out:
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", *mode, "--anr-timeout", "5", "--control", str(args.port),
                                 "--fresh", args.apk], stdout=out, stderr=subprocess.STDOUT, env=env)
    ctl = None
    try:
        ctl = Control(args.port, proc)
        log_line(log, "fixture: frame 1", 60)
        # The diagnostic profile build draws with Skia's software rasterizer, which cannot draw a texture (the engine
        # borrows a GL texture of the Image for it): its Texture Layer and virtual display views take touches, unseen.
        software = bool(log_lines(log, "software rendering asked for by the manifest"))
        for n, route in enumerate(ROUTES):
            touches = len(log_lines(log, "fixture: native touch DOWN"))
            print(ctl(f"open flutterfixture://open/{route}"))
            log_line(log, f"platform view {n} created: {{mode={route}}}")
            if software and route != "hybrid":
                time.sleep(2)
                print(f"  {route}: not drawn (software rendering); the hybrid view's place for the taps")
            else:
                (rt, re_), (gt, ge), w, h = until_bands(ctl, shots / f"{route}.png", route)
                print(f"  {route}: red {rt}-{re_}, green {gt}-{ge} ({w}x{h})")
                if args.window:
                    until_bands(ctl, shots / f"{route}-window.ppm", f"{route} (window)", "wshot")
                    print(f"  {route}: the same in wshot")
            for i, y in enumerate(((rt + re_) // 2, (gt + ge) // 2)):
                answer = ctl(f"tap {w // 2} {y}")
                if answer != "ok":
                    fail(f"{route}: tap: {answer}")
                line = log_line(log, "fixture: native touch DOWN", 10, touches + i)
                x0, y0 = map(int, re.search(r"DOWN (-?\d+),(-?\d+)", line).groups())
                if abs(x0 - w // 2) > 2 or abs(y0 - (y - rt)) > 2:
                    fail(f"{route}: a tap at {w // 2},{y} reached the view at {x0},{y0}, wanted {w // 2},{y - rt}")
                print(f"  {route}: tap at {w // 2},{y} -> the view's {x0},{y0}")
            time.sleep(3)
            if ctl("ping") == "" or proc.poll() is not None:
                fail(f"{route}: the instance stopped (exit {proc.poll()})")
            print(ctl("back"))
            time.sleep(1)
        print(f"flutter platform views check passed ({', '.join(ROUTES)}); shots in {shots}")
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
