#!/usr/bin/env python3
"""Checks what --play-services real keeps from an app that is not Google's (dev.apksim.RealGmsAccounts, RealGms), with no
Google APK: testapks/gms-fixture's accounts screen beside accounts this script writes, in a data root of its own.

    scripts/real-accounts-check.py [FIXTURE_APK]   (testapks/gms-fixture/build.sh builds it)

- the app manages an account of its own type: added, read, removed;
- com.google's account and another app's type are listed or not, but their passwords, user data and tokens are refused
  (SecurityException), and the store keeps them as they were;
- a call nothing answers (renameAccount), and a token with no Play services to ask, end with an error, not never;
- --play-services real with --instrument is refused;
- a Google app's instance (a manifest-only APK named com.google.android.gsf) is not recorded: --rec and --network record
  stop its launch and the `rec` command is refused. Needs the Android SDK's aapt2; skipped without it.

Exit 0 when it passes, 1 otherwise.
"""
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APK = ROOT / "testapks/gms-fixture/build/outputs/apk/debug/gms-fixture-debug.apk"
LINE = re.compile(r"gms-fixture: accounts\.(\S+) (.*)$")
SEEDED = [
    {"name": "fake@example.com", "type": "com.google", "password": "fake-password",
     "data": {"key": "fake-data"}, "tokens": {"scope": "fake-token"}},
    {"name": "other", "type": "other.type", "owner": "other.app", "password": "other-password"},
]
REFUSED = "failure SecurityException"
WANTED = {
    "own.add": "ok true", "own.password": "ok own-password", "own.userdata": "ok own-data",
    "google.list": "ok 1", "google.password": REFUSED, "google.userdata": REFUSED, "google.token": REFUSED,
    "google.setpassword": REFUSED, "google.add": REFUSED, "google.remove": REFUSED,
    "other.password": REFUSED, "other.add": REFUSED,
    "rename": "failure AuthenticatorException", "own.remove": "ok true",
    "authtoken": "failure AuthenticatorException", "authtoken.again": "failure AuthenticatorException",
}


def send(port, commands, answers):
    with socket.create_connection(("127.0.0.1", port), timeout=120) as s, s.makefile("r") as replies:
        for command in commands:  # it listens before the app starts, and answers once it has
            s.sendall((command + "\n").encode())
            answers[command] = replies.readline().rstrip("\n")


def google_stand_in(folder):
    """An APK of a manifest alone, under the Services Framework's name; None without an Android SDK."""
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
    tools, platforms = sorted(sdk.glob("build-tools/*/aapt2")), sorted(sdk.glob("platforms/android-*/android.jar"))
    if not tools or not platforms:
        return None
    manifest, out = Path(folder, "AndroidManifest.xml"), Path(folder, "gsf.apk")
    manifest.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                        'package="com.google.android.gsf"><uses-sdk android:minSdkVersion="26" '
                        'android:targetSdkVersion="36"/><application android:label="stand-in"/></manifest>')
    subprocess.run([tools[-1], "link", "--manifest", manifest, "-I", platforms[-1], "-o", out], check=True)
    return out


def recording(launcher, env, folder, check):
    gsf = google_stand_in(folder)
    if gsf is None:
        print("real-accounts-check: skipped the recording checks: no Android SDK (aapt2)")
        return
    for options in (["--rec", "all"], ["--network", "record", str(Path(folder, "net.har"))]):
        r = subprocess.run([*launcher, "--no-activity", "--timeout", "60", *options, str(gsf)], env=env,
                           capture_output=True, text=True, timeout=300)
        check(f"{options[0]} stops a Google app's launch", r.returncode != 0 and "is not recorded" in r.stderr,
              (r.returncode, r.stderr[-300:]))
    answers = {}
    for line in run_app([*launcher, "--no-activity", "--control", "auto", "--timeout", "120", str(gsf)], env,
                        ["rec on all", "rec checkpoint now", "rec save", "rec status", "quit"], answers):
        pass
    for command in ("rec on all", "rec checkpoint now", "rec save"):
        check(f"`{command}` is refused", "is not recorded" in answers.get(command, ""), answers.get(command))
    check("nothing was recorded", not list(Path(folder).rglob("*.apkrec")), list(Path(folder).rglob("*.apkrec")))


def run_app(command, env, commands, answers):
    """The lines an instance prints; COMMANDS are sent once its control port listens, their answers into ANSWERS."""
    proc = subprocess.Popen(command, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace")
    killer = threading.Timer(300, proc.kill)
    killer.start()
    sender = None
    try:
        for line in proc.stdout:
            yield line
            port = re.search(r"\[apksim\] control port (\d+)", line)
            if port and sender is None:
                sender = threading.Thread(target=send, args=(int(port.group(1)), commands, answers), daemon=True)
                sender.start()
    finally:
        killer.cancel()
        proc.kill()
        proc.wait()
        if sender:
            sender.join(10)


def main():
    apk = Path(sys.argv[1]) if len(sys.argv) > 1 else APK
    if not apk.is_file():
        sys.exit(f"real-accounts-check: no fixture APK at {apk}: build it with testapks/gms-fixture/build.sh")
    failures = []

    def check(what, ok, got=""):
        print(f"real-accounts-check: {'ok' if ok else 'FAIL'} {what}" + ("" if ok else f": {got}"))
        if not ok:
            failures.append(what)

    with tempfile.TemporaryDirectory() as state:
        # APKSIM_HOME moves the data root real mode uses, away from the user's own accounts.
        env = dict(os.environ, APKSIM_HOME=state, APKSIM_STANDBY="0", APKSIM_LOGCAT="1")
        store = Path(state, "cache", "real-accounts.json")
        store.parent.mkdir()
        store.write_text(json.dumps({"accounts": SEEDED}))
        store.chmod(0o600)

        launcher = [str(ROOT / "apksim"), "--play-services", "real", "--headless"]
        r = subprocess.run([*launcher, "--instrument", str(apk), str(apk)], env=env, capture_output=True, text=True,
                           timeout=300)
        check("--instrument is refused", r.returncode == 2 and "not --instrument" in r.stderr, (r.returncode, r.stderr[-300:]))

        got, log = {}, []
        lines = run_app([*launcher, "--control", "auto", "--timeout", "120", str(apk)], env,
                        ["open gmsfixture://accounts"], {})
        for line in lines:
            log.append(line)
            m = LINE.search(line.rstrip("\n"))
            if m:
                got[m.group(1)] = m.group(2)
                if m.group(1) == "done":
                    break
        lines.close()
        for item, wanted in WANTED.items():
            check(item, got.get(item) == wanted, f"{got.get(item)!r}, wanted {wanted!r}")
        if "done" not in got:
            print("".join(log[-40:]))
        kept = json.loads(store.read_text())["accounts"]
        check("the seeded accounts are as they were", kept == SEEDED, kept)
        recording(launcher, env, state, check)
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
