#!/usr/bin/env python3
"""A frame asked for by a message waits for its vsync, however the loop finds the message, on the test app's
apksim://frames page (FrameRequestActivity), in headless instances of its own:

  - a thread of the app's asks for every next frame 0.5 or 3 ms after the last one, on a screen where nothing else
    moves, so the loop sleeps in between: at most 135 frames a second come at 120 Hz. Run inside the step that moves the
    clock, each request's frame came at once, over 200 a second;
  - the same with the idle sleep off (-Dapksim.idleSleep=false), where each request is found at the start of a turn;
  - under `--max-fps 10`, `?key=1`: the frame a message posted by a key asks for comes within 40 ms, as input's frames
    do under a cap, not at the cap's next line, up to 100 ms later;
  - on a Mac, in a window (`--window background`), `?every=1`, a screen a thread updates every 42 to 54 ms: the clock
    stays with real time (`stats` clockAheadMs). The frame after each idle sleep waits for the display's vsync, and a
    sleep plus that wait over the loop's stall cap lost the excess, 1 to 3% of the time.
Each instance is quit at the end (its own control port only).

  scripts/frame-request-check.py [--port 7420] [--apk APK] [--image IMAGE] [--logs DIR]

APK defaults to the test app's debug build (cd testapks/composeapp && ./gradlew :app:assembleDebug). With --image each
instance is a container of the Linux image (ci-smoke.sh's app part), which has no window, and a key's frame may take
60 ms there: a CI runner is slower, and the cap's next line is still further than that. Exits non-zero with the reason
on the first failure.
"""
import argparse
import contextlib
import os
import re
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def fail(why):
    print(f"frame request check FAILED: {why}", file=sys.stderr)
    sys.exit(1)


def connect(port, proc, log):
    """The control channel once it answers: Docker's port proxy accepts before the app listens."""
    for _ in range(480):
        try:
            f = socket.create_connection(("127.0.0.1", port), timeout=60).makefile("rw")
            f.write("ping\n")
            f.flush()
            if "pong" in f.readline():
                return f
        except OSError:
            pass
        if proc.poll() is not None:
            fail(f"the instance exited with {proc.returncode} before its control port answered ({log})")
        time.sleep(0.25)
    fail(f"no answer on the control port within 120 s ({log})")


@contextlib.contextmanager
def instance(port, apk, log, image, *options, display=("--headless",)):
    """An instance of `apk`, headless unless `display` says otherwise (a container of `image` when there is one), and a
    function that sends it one control command."""
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
    name = f"apksim-frame-request-{os.getpid()}"
    if image:
        arch = subprocess.check_output(["docker", "image", "inspect", "-f", "{{.Architecture}}", image], text=True).strip()
        apk = Path(apk).resolve()
        command = ["docker", "run", "--rm", "--name", name, "--platform", f"linux/{arch}", "-e", "APKSIM_LOGCAT=1",
                   "-p", f"127.0.0.1:{port}:{port}", "-v", f"{apk.parent}:/work", image, *options,
                   "--control", str(port), "--control-bind", "0.0.0.0", apk.name]
    else:
        command = [str(ROOT / "apksim"), "--no-defaults", *display, *options, "--control", str(port), "--fresh", apk]
    with open(log, "w") as out:
        proc = subprocess.Popen(command, stdout=out, stderr=subprocess.STDOUT, env=env)
    f = None
    try:
        f = connect(port, proc, log)

        def ctl(command):
            f.write(command + "\n")
            f.flush()
            answer = f.readline().strip()
            if answer.startswith("error"):
                fail(f"{command}: {answer}")
            return answer

        for _ in range(120):
            if "first-frame" in log.read_text(errors="replace"):
                break
            time.sleep(0.25)
        yield ctl
    finally:
        if f:
            try:
                f.write("quit\n")
                f.flush()
            except OSError:
                pass
        try:
            proc.wait(timeout=30)
        except subprocess.TimeoutExpired:
            if image:
                subprocess.run(["docker", "rm", "-f", name], capture_output=True)
            proc.kill()


def logged(log, pattern, count, seconds=30):
    """The numbers of the first `count` log lines that match `pattern`, once there are that many."""
    end = time.time() + seconds
    while True:
        found = [int(n) for n in re.findall(pattern, log.read_text(errors="replace"))]
        if len(found) >= count:
            return found[:count]
        if time.time() > end:
            fail(f"{len(found)} of {count} log lines like {pattern!r} after {seconds} s ({log})")
        time.sleep(0.1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=7420)
    ap.add_argument("--apk", default=str(ROOT / "testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk"))
    ap.add_argument("--image")
    ap.add_argument("--logs")
    args = ap.parse_args()
    if not Path(args.apk).exists():
        fail(f"{args.apk} is not built (cd testapks/composeapp && ./gradlew :app:assembleDebug)")
    logs = Path(args.logs) if args.logs else Path(tempfile.mkdtemp(prefix="frame-request-check-"))
    logs.mkdir(parents=True, exist_ok=True)

    for name, options in (("idle sleep", ()), ("no idle sleep", ("--jvm", "-Dapksim.idleSleep=false"))):
        log = logs / f"{name.replace(' ', '-')}.log"
        with instance(args.port, args.apk, log, args.image, *options) as ctl:
            ctl("open apksim://frames")
            # The first second or two have the page's opening in them.
            rates = logged(log, r"frames\s*(?:\(\s*\d+\))?: (\d+) a second", 5)[2:]
            print(f"frames asked for by a thread, {name}: {rates} a second")
            # A lower bound only so that a page that stopped asking does not pass.
            if not all(30 <= r <= 135 for r in rates):
                fail(f"{name}: {rates} frames a second at 120 Hz, wanted at most 135 (one a vsync) and at least 30 ({log})")

    log = logs / "max-fps.log"
    with instance(args.port, args.apk, log, args.image, "--max-fps", "10") as ctl:
        ctl("open apksim://frames?key=1")
        ctl("settle")
        delays = []
        for i in range(1, 8):
            time.sleep(1.2)  # the frames the last key drew are done, at 10 a second
            ctl("key A")
            delays = logged(log, r"frames\s*(?:\(\s*\d+\))?: key answered after (\d+) ms", i)
        # Not the first key, which also leaves touch mode: that asks for a frame of its own while the key is dispatched.
        delays = delays[1:]
        print(f"a key's frame under --max-fps 10: after {delays} ms")
        bound = 60 if args.image else 40
        if max(delays) > bound:
            fail(f"a key's frame came after {max(delays)} ms under --max-fps 10, wanted at most {bound} ({log})")

    if sys.platform == "darwin" and not args.image:
        log = logs / "window.log"
        with instance(args.port, args.apk, log, None, display=("--window", "background")) as ctl:
            ctl("open apksim://frames?every=1")
            time.sleep(3)

            def clock():
                stats = ctl("stats")
                return tuple(int(re.search(rf"{name}=(-?\d+)", stats)[1]) for name in ("clockAheadMs", "frames"))

            vsync = ctl("frames")  # (and starts the counts below)
            ahead, frames = clock()
            time.sleep(20)
            later, drawn = clock()
            vsync = ctl("frames")
            print(f"a screen updated every 42-54 ms, in a window, 20 s: {drawn - frames} frames, clockAheadMs {ahead} -> {later}")
            print(f"  {vsync}")
            if drawn - frames < 200:
                fail(f"only {drawn - frames} frames in 20 s: the page did not update ({log})")
            if ahead - later > 100:
                fail(f"the clock fell {ahead - later} ms behind real time in 20 s ({log})")
    print("frame request check passed")


if __name__ == "__main__":
    main()
