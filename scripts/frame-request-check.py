#!/usr/bin/env python3
"""A frame asked for by a message waits for its vsync, however the loop finds the message, on the test app's
apksim://frames page (FrameRequestActivity), in headless instances of its own:

  - a thread of the app's asks for every next frame 0.5 or 3 ms after the last one, on a screen where nothing else
    moves, so the loop sleeps in between: at most 135 frames a second come at 120 Hz. Run inside the step that moves the
    clock, each request's frame came at once, over 200 a second;
  - the same with the idle sleep off (-Dapksim.idleSleep=false), where each request is found at the start of a turn;
  - under `--max-fps 10`, `?key=1`: the frame a message posted by a key asks for comes within 40 ms, as input's frames
    do under a cap, not at the cap's next line, up to 100 ms later.
Each instance is quit at the end (its own control port only).

  scripts/frame-request-check.py [--port 7420] [--apk APK]

APK defaults to the test app's debug build (cd testapks/composeapp && ./gradlew :app:assembleDebug). Exits non-zero with
the reason on the first failure.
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


@contextlib.contextmanager
def instance(port, apk, log, *options):
    """A headless instance of `apk`, and a function that sends it one control command."""
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
    with open(log, "w") as out:
        proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", *options, "--control", str(port), "--fresh", apk],
                                stdout=out, stderr=subprocess.STDOUT, env=env)
    f = None
    try:
        for _ in range(240):
            try:
                sock = socket.create_connection(("127.0.0.1", port), timeout=60)
                break
            except OSError:
                if proc.poll() is not None:
                    fail(f"the instance exited with {proc.returncode} before its control port came up ({log})")
                time.sleep(0.25)
        else:
            fail("no control port within 60 s")
        f = sock.makefile("rw")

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
    args = ap.parse_args()
    if not Path(args.apk).exists():
        fail(f"{args.apk} is not built (cd testapks/composeapp && ./gradlew :app:assembleDebug)")
    logs = Path(tempfile.mkdtemp(prefix="frame-request-check-"))

    for name, options in (("idle sleep", ()), ("no idle sleep", ("--jvm", "-Dapksim.idleSleep=false"))):
        log = logs / f"{name.replace(' ', '-')}.log"
        with instance(args.port, args.apk, log, *options) as ctl:
            ctl("open apksim://frames")
            # The first second or two have the page's opening in them.
            rates = logged(log, r"frames\s*(?:\(\s*\d+\))?: (\d+) a second", 5)[2:]
            print(f"frames asked for by a thread, {name}: {rates} a second")
            # A lower bound only so that a page that stopped asking does not pass.
            if not all(30 <= r <= 135 for r in rates):
                fail(f"{name}: {rates} frames a second at 120 Hz, wanted at most 135 (one a vsync) and at least 30 ({log})")

    log = logs / "max-fps.log"
    with instance(args.port, args.apk, log, "--max-fps", "10") as ctl:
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
        if max(delays) > 40:
            fail(f"a key's frame came after {max(delays)} ms under --max-fps 10, wanted at most 40 ({log})")
    print("frame request check passed")


if __name__ == "__main__":
    main()
