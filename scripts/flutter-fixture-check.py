#!/usr/bin/env python3
"""Checks that a Flutter app's release build draws its first screen (testapks/flutterapp, built by its build.sh; the APKs
are not committed). Each APK is launched headless with a control port, one at a time:

  1. the engine picks Impeller on OpenGL ES ("Using the Impeller rendering backend (OpenGLES)"), and the Dart side logs
     `fixture: main() mode=release`, `fixture: route /` and `fixture: frame 1`;
  2. the engine's SurfaceView window has a frame queued and a place in the screen (`video`'s `nativewindows` line);
  3. `shot` of the home screen is the Scaffold Impeller drew: most of it the surface colour of the fixture's teal colour
     scheme (#f4fbf8), not the white launch theme the window shows before Flutter's first frame.

Prints each APK's seconds to `fixture: frame 1` and to the screen shot. Exits non-zero with the reason on the first failure.

  scripts/flutter-fixture-check.py APK... [--out DIR]                         this Mac (a built checkout)
  scripts/flutter-fixture-check.py APK... --out DIR --image IMAGE [--port N]  the Linux image (DIR under the home folder)
docs/internals/flutter.md "D. The Linux image, headless".
"""
import argparse
import importlib.util
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SURFACE = (244, 251, 248)  # ColorScheme.fromSeed(Colors.teal).surface, as Impeller draws it here (and on a device)


def sibling(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), ROOT / f"scripts/{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


nw = sibling("nativewindow-check")


def fail(why):
    print(f"flutter fixture check FAILED: {why}", file=sys.stderr)
    sys.exit(1)


def launch(a, apk, log):
    """apksim on this Mac or in the image, headless with a control port; returns (Popen, port, container or None)."""
    if not a.image:
        p = subprocess.Popen([str(ROOT / "apksim"), "--headless", "--no-defaults", "--fresh", "--control", "auto", str(apk)],
                             stdout=open(log, "w"), stderr=subprocess.STDOUT, cwd=a.out,
                             env=dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1"))
        for _ in range(1200):
            m = re.search(r"\[apksim\] control port (\d+)", log.read_text(errors="replace"))
            if m:
                return p, int(m.group(1)), None
            if p.poll() is not None:
                break
            time.sleep(0.1)
        if p.poll() is None:
            p.kill()
        fail(f"{apk.name}: no control port: {log.read_text(errors='replace')[-3000:]}")
    name = f"flutter-fixture-check-{os.getpid()}"
    subprocess.run(["docker", "rm", "-f", name], capture_output=True)
    platform = "linux/" + subprocess.run(["docker", "image", "inspect", "-f", "{{.Architecture}}", a.image],
                                         capture_output=True, text=True, check=True).stdout.strip()
    shutil.copy(apk, Path(a.out) / apk.name)
    cmd = ["docker", "run", "--rm", "--name", name, "--platform", platform, "-p", f"127.0.0.1:{a.port}:{a.port}",
           "-e", "APKSIM_LOGCAT=1", "-v", f"{a.out}:/work", a.image,
           "--control", str(a.port), "--control-bind", "0.0.0.0", apk.name]
    p = subprocess.Popen(cmd, stdout=open(log, "w"), stderr=subprocess.STDOUT)
    return p, a.port, name


def wait_log(p, log, pattern, seconds, what):
    end = time.time() + seconds
    while time.time() < end:
        text = log.read_text(errors="replace")
        if re.search(pattern, text):
            return
        if p.poll() is not None:
            fail(f"{what}: the instance exited with {p.returncode}:\n{text[-4000:]}")
        time.sleep(0.2)
    fail(f"{what}: not within {seconds} s:\n{log.read_text(errors='replace')[-4000:]}")


def check(a, apk):
    log = Path(a.out) / f"{apk.stem}.log"
    start = time.time()
    p, port, container = launch(a, apk, log)
    try:
        wait_log(p, log, r"fixture: frame 1\b", a.timeout, f"{apk.name}: fixture: frame 1")
        first = time.time() - start
        # The engine's backend line can come after frame 1 (the raster thread logs it), so each is waited for.
        for want in ("Using the Impeller rendering backend (OpenGLES)", "fixture: main() mode=release", "fixture: route /"):
            wait_log(p, log, re.escape(want), 15, f"{apk.name}: '{want}'")
        ctl = nw.Control(port, p)
        # Dart logs frame 1 when it has built it; the raster thread queues it into the window a little later.
        report = ""
        for _ in range(100):
            report = ctl("video")
            if re.search(r"kind=SurfaceView \d+x\d+ format=\d+ buffers=\d+ refs=\d+ frames=[1-9]\d* placed", report):
                break
            time.sleep(0.2)
        else:
            fail(f"{apk.name}: the engine's SurfaceView window has no frame in place: {report}")
        shot = Path(a.out) / f"{apk.stem}-home.png"
        # The Mac's sandbox lets the instance write only under its state folder (work/) and temp, so a --out elsewhere
        # gets the shot moved there; the image writes /work, its mount of --out.
        taken = shot if a.image else ROOT / "work" / f".flutter-fixture-check-{os.getpid()}-{shot.name}"
        answer = ctl(f"shot {'/work/' + shot.name if a.image else taken}")
        if answer != "ok":
            fail(f"{apk.name}: shot: {answer}")
        if taken != shot:
            shutil.move(taken, shot)
        shot_at = time.time() - start
        w, h, rows, bpp = nw.read_png(shot)
        near = lambda px: all(abs(x - y) <= 6 for x, y in zip(px, SURFACE))
        sample = [nw.pixel(rows, bpp, int(w * fx / 10), int(h * fy / 10)) for fx in range(1, 10) for fy in range(2, 9)]
        surface = sum(near(px) for px in sample)
        if surface < len(sample) * 3 // 4:
            fail(f"{apk.name}: {shot} is not the home screen's Scaffold: {surface} of {len(sample)} points are the "
                 f"surface colour {SURFACE}; some were {sorted(set(sample))[:6]}")
        print(f"{apk.name}: frame 1 after {first:.1f} s, home screen shot after {shot_at:.1f} s ({shot})")
        ctl("quit")
        try:
            p.wait(timeout=30)
        except subprocess.TimeoutExpired:
            pass
    finally:
        if p.poll() is None:
            p.kill()
        if container:
            subprocess.run(["docker", "rm", "-f", container], capture_output=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("apks", nargs="+", type=Path)
    ap.add_argument("--out", default=str(ROOT / "work/flutter-fixture-check"))
    ap.add_argument("--image", help="run each APK in this Linux image")
    ap.add_argument("--port", type=int, default=7466, help="the image's control port (this Mac picks a free one)")
    ap.add_argument("--timeout", type=int, default=120, help="seconds for each APK to reach fixture: frame 1")
    a = ap.parse_args()
    a.out = os.path.abspath(a.out)
    os.makedirs(a.out, exist_ok=True)
    for apk in a.apks:
        if not apk.is_file():
            fail(f"no {apk}: FLUTTER=path/to/flutter testapks/flutterapp/build.sh builds the fixture")
        check(a, apk.resolve())
    print(f"flutter fixture check passed ({len(a.apks)} APK{'s' if len(a.apks) > 1 else ''})")


if __name__ == "__main__":
    main()
