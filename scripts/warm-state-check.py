#!/usr/bin/env python3
"""A warm launch (taken by a standby) has what a cold one has of what an app's first service lookups set up: the host's
networks (the active one is Wi-Fi with INTERNET and VALIDATED) and alarms that fire. The standby's warm-up looks the same
services up before it waits, so whatever hung on the process's first lookup was gone at the app's (docs/internals/launch.md
"Warm launches"). On the Mac, also: the standby loaded Conscrypt's library from work/runtime, not from a temp copy
(docs/internals/launch.md "Conscrypt's library").
  scripts/warm-state-check.py STATE APK [APKSIM]
STATE: the state folder the launch uses (APKSIM_HOME: its standby is its own, so this never touches another folder's).
APK: the test app (testapks/composeapp)."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

STATE = Path(sys.argv[1]).resolve()
APK = Path(sys.argv[2]).resolve()
LAUNCHER = Path(shutil.which(sys.argv[3] if len(sys.argv) > 3 else "apksim") or sys.argv[3]).resolve()
ROOT = LAUNCHER.parent
MAC = sys.platform == "darwin"
STATE.mkdir(parents=True, exist_ok=True)
env = dict(os.environ, APKSIM_HOME=str(STATE), APKSIM_NO_PIN="1")
env["APKSIM_STANDBY"] = "1"  # opt-in on Linux
for key in ("APKSIM_OWNER", "APKSIM_WINDOW", "APKSIM_STANDBYS"):
    env.pop(key, None)
LOG = STATE / f"warm-state.{os.getpid()}.log"


def run(*args):
    return subprocess.run(args, env=env, capture_output=True, text=True, timeout=120)


def fail(message):
    if LOG.exists():
        print("\n".join(LOG.read_text(errors="replace").splitlines()[-30:]), file=sys.stderr)
    sys.exit("warm-state-check: " + message)


def wait_for(what, ready, timeout):
    deadline = time.monotonic() + timeout
    while not (value := ready()):
        if time.monotonic() > deadline:
            fail(f"no {what} within {timeout} s")
        time.sleep(0.2)
    return value


def drive(*commands):
    r = subprocess.run([sys.executable, str(ROOT / "scripts/drive.py"), str(port), *commands], env=env,
                       capture_output=True, text=True, timeout=120)
    if r.returncode:
        fail(f"drive {commands}: {r.stderr.strip()}")
    return r.stdout


def expect(text, why):
    """Waits for a node with that text (the check's own failure message names what the app showed instead)."""
    answer = drive(f"wait until text={text} timeout=20000").split("-> ", 1)[1]
    if not answer.startswith("ok"):
        seen = re.findall(r'text="([a-z ]+: [^"]*)"', drive("nodes"))
        fail(f"{why}: no \"{text}\" on the screen, which shows {seen}")
    print(f"ok   {text}")


key = str(ROOT) if STATE == ROOT / "work" else f"{ROOT}:{STATE}"
instance = None
port = None
run(str(LAUNCHER), "--stop-standbys")
try:
    sock = run(str(ROOT / "work/runtime/apksim-client"), "sock", key, "", "1").stdout.strip()
    run(str(LAUNCHER), "--spawn-standby", "", "1")
    wait_for("standby", lambda: os.path.exists(sock), 240)
    with LOG.open("w") as stream:
        # --fresh: the test app keeps what ran in SharedPreferences, which an earlier run's STATE would still show.
        instance = subprocess.Popen([str(LAUNCHER), "--headless", "--fresh", "--control", "auto", str(APK)], env=env,
                                    stdout=stream, stderr=stream)

    def started():
        text = LOG.read_text(errors="replace")
        if instance.poll() is not None:
            fail(f"the launch exited with {instance.returncode}")
        found = re.search(r"\[apksim\] control port (\d+)", text)
        return found if found and "[apksim] first-frame" in text else None

    port = int(wait_for("first frame", started, 240).group(1))
    if not re.search(r"\] handoff ", LOG.read_text(errors="replace")):
        fail("the launch was cold: no standby took it")

    if MAC:
        pid = run("lsof", "-nP", "-t", f"-iTCP:{port}", "-sTCP:LISTEN").stdout.split()
        if not pid:
            fail(f"no process listens on the control port {port}")
        mapped = sorted({line[1:] for line in run("lsof", "-p", pid[0], "-Fn").stdout.splitlines()
                         if line.startswith("n") and "conscrypt_openjdk_jni" in line})
        if len(mapped) != 1 or Path(mapped[0]).parent != ROOT / "work/runtime":
            fail(f"Conscrypt's library should be {ROOT}/work/runtime's alone, the instance maps {mapped or 'none'}")
        print(f"ok   Conscrypt's library is {mapped[0]}")

    drive("open apksim://system-sources")
    # The callback Application.onCreate registered for INTERNET, the default network's capabilities and a Wi-Fi
    # request: all silent on Robolectric's stand-in (mobile, no INTERNET, not validated).
    expect("startup callback: available", "the host's networks are not installed")
    expect("default network: validated true", "the active network is not validated")
    expect("wifi callback: available", "the host's interface is not there as Wi-Fi")

    # A display tall enough for the whole Settings tab: tap-text finds what shows.
    drive("back", "wait 500", "size 500x2000", "open apksim://composeapp/settings")
    idle = "background: job -, alarm -, service -"
    expect(idle, "the Settings tab does not show with nothing run yet")
    # The button sets an exact alarm 1.5 s ahead, schedules a job and starts a service. A tap during the tab's first
    # composition can be lost, so it is retried while nothing has run: the service starts at once on a tap that landed,
    # so a dropped alarm or job is never tapped again.
    for _ in range(3):
        tapped = drive("settle", "tap-text Background")
        if "-> tapped" not in tapped:
            fail(f"cannot tap Background: {tapped.strip()}")
        if "-> ok" in drive(f"wait until text={idle} absent timeout=5000"):
            break
    expect("background: job ran, alarm ran, service ran", "a warm launch dropped background work")
    print(f"warm-state-check: ok ({next(l for l in LOG.read_text().splitlines() if 'first-frame' in l).split(']', 1)[1].strip()})")
finally:
    if instance is not None:
        if port is not None and instance.poll() is None:
            subprocess.run([sys.executable, str(ROOT / "scripts/drive.py"), str(port), "quit"], env=env,
                           capture_output=True, timeout=30)
        try:
            instance.wait(timeout=30)
        except subprocess.TimeoutExpired:
            instance.kill()
    run(str(LAUNCHER), "--stop-standbys")
LOG.unlink(missing_ok=True)
