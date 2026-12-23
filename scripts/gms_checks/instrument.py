"""Instrumented tests (--instrument) with the Play services screens: PlayScreensTest (the fixture's androidTest, built by
its build.sh) signs in with the old GoogleSignIn and buys, each succeeding and cancelled, and ends one test with a
sign-in under way, after which no activity is left; then AdIdTwiceTest reads the advertising ID in two tests with the same
clients. Sim mode only."""
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]
TESTS = "dev.apksim.gmsfixture.PlayScreensTest,dev.apksim.gmsfixture.AdIdTwiceTest"


def run(ctx):
    if ctx.mode != "sim" or not ctx.cold:  # a test run boots its own JVM either way
        return
    test_apk = ctx.apk.parents[1] / "androidTest/debug/gms-fixture-debug-androidTest.apk"
    if not ctx.expect(test_apk.is_file(), f"the test APK is built: {test_apk}"):
        return
    command = [str(ROOT / "apksim"), "--play-services", "sim", "--no-network", "--permissions", "grant",
               "--instrument", str(test_apk), "-e", "class", TESTS, str(ctx.apk)]
    out = subprocess.run(command, cwd=ROOT, stdin=subprocess.DEVNULL, capture_output=True, text=True, errors="replace",
                         timeout=300)
    text = out.stdout + out.stderr
    log = ROOT / "work/gms-check/instrument.log"
    log.write_text(text)
    ctx.expect(out.returncode == 0 and "OK (8 tests)" in text,
               "sign-in and purchase results reach the tests, a test that ends during one leaves nothing, and the"
               f" advertising ID answers in a later test ({log})")
