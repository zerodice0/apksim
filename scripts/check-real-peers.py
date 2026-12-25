#!/usr/bin/env python3
"""--play-services real treats a peer named like Play services as a device has it: seen by an app with no <queries> for
it, a system app, with the splits beside its base APK (SystemLink.visible, RealGms.systemApp). Without real mode the
same peer is hidden. The peer is a manifest-only APK made here with aapt2; no Google APK is needed.

Usage: check-real-peers.py APP_APK   (testapks/composeapp's debug APK; skipped without an Android SDK)"""
import os, pathlib, re, shutil, socket, subprocess, sys, tempfile, threading, time

ROOT = pathlib.Path(__file__).resolve().parent.parent
GMS = "com.google.android.gms"


def sdk_tools():
    homes = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"), "~/Library/Android/sdk", "~/Android/Sdk"]
    for home in filter(None, homes):
        home = pathlib.Path(home).expanduser()
        aapt2 = sorted(home.glob("build-tools/*/aapt2"))
        jar = sorted(home.glob("platforms/*/android.jar"))
        if aapt2 and jar:
            return aapt2[-1], jar[-1]
    return None


def peer(folder, aapt2, jar):
    for name, split in (("base.apk", ""), ("split_feature.apk", ' split="feature"')):
        manifest = folder / (name + ".xml")
        manifest.write_text(f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{GMS}"'
                            f'{split} android:versionCode="1"><uses-sdk android:targetSdkVersion="35"/>'
                            '<application android:hasCode="false"/></manifest>')
        subprocess.run([aapt2, "link", "-o", folder / name, "--manifest", manifest, "-I", jar], check=True)
    return folder / "base.apk"


def run(app, apk, mode, work):
    """The peer's `system peer` answer and what the app logged of it."""
    (work / mode).mkdir()
    log = []
    proc = subprocess.Popen([str(ROOT / "apksim"), "--no-defaults", "--headless", "--control", "auto", "--play-services",
                             mode, "--fresh", "--peer", str(apk), app],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, stdin=subprocess.DEVNULL,
                            # real mode keeps its data under HOME (a checkout's), where a signed-in account may be: not there.
                            env=dict(os.environ, HOME=str(work / mode), APKSIM_LOGCAT="1", APKSIM_STANDBY="0"))
    threading.Thread(target=lambda: log.extend(line.rstrip("\n") for line in proc.stdout), daemon=True).start()

    def wait(pattern, seconds=120):
        end = time.time() + seconds
        while time.time() < end:
            for line in log:
                found = re.search(pattern, line)
                if found:
                    return found
            if proc.poll() is not None:
                break
            time.sleep(0.1)
        sys.exit("check-real-peers: no " + pattern + " in:\n" + "\n".join(log[-20:]))

    try:
        port = int(wait(r"\[apksim\] control port (\d+)")[1])
        with socket.create_connection(("127.0.0.1", port), timeout=60) as s:
            f = s.makefile("rw")

            def ctl(cmd):
                f.write(cmd + "\n")
                f.flush()
                return f.readline().strip()

            answer = ctl(f"system peer {apk}")
            ctl("open apksim://crossapp")
            seen = wait(r"Play services: (.*)")[1]
            ctl("quit")
        return answer, seen
    finally:
        try:
            proc.wait(timeout=20)
        except subprocess.TimeoutExpired:
            proc.kill()


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    tools = sdk_tools()
    if not tools:
        print("check-real-peers: skipped: no Android SDK")
        return 0
    (ROOT / "work" / "tmp").mkdir(parents=True, exist_ok=True)
    work = pathlib.Path(tempfile.mkdtemp(prefix="real-peers-", dir=ROOT / "work" / "tmp"))
    try:
        apk = peer(work, *tools)
        want = {"real": (f"ok {GMS} visible", "system true, splits 1"), "off": (f"ok {GMS} hidden", "not installed")}
        bad = []
        for mode, expected in want.items():
            got = run(sys.argv[1], apk, mode, work)
            if got != expected:
                bad.append(f"--play-services {mode}: {got}, not {expected}")
        for line in bad:
            print("check-real-peers: " + line, file=sys.stderr)
        if not bad:
            print("check-real-peers: a Play services peer is a visible system app with its splits in real mode, hidden without")
        return 1 if bad else 0
    finally:
        shutil.rmtree(work, ignore_errors=True)


sys.exit(main())
