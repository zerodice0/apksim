"""Instrumented tests (--instrument) with the Play services screens: PlayScreensTest (the fixture's androidTest, built by
its build.sh) signs in with the old GoogleSignIn and buys, each succeeding and cancelled, uses the account and consent
screens, keeps a CredentialManager over a test boundary, comes back from the pages an error resolves to, accepts a Play
Store dialog and cancels a subscription in the one an app links to, and ends one test with a sign-in under way, after
which no activity is left. IntentStubsTest holds Espresso Intents' stubs to what a device does with them. AcrossTestsTest
ends tests with requests under way, each of which still comes to an end; then AdIdTwiceTest reads the advertising ID in
two tests with the same clients; WearTest uses the Wearable Data Layer with `gms wear`'s watch, and finds nothing of it
in its next test. Sim mode only."""
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]
TESTS = ",".join("dev.apksim.gmsfixture." + name for name in ("PlayScreensTest", "IntentStubsTest", "AcrossTestsTest",
                                                             "AdIdTwiceTest", "WearTest"))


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
    ctx.expect(out.returncode == 0 and "OK (24 tests)" in text,
               "sign-in, purchase, resolution and dialog results reach the tests, a test that ends during one leaves"
               f" nothing, requests left under way end, and the advertising ID answers in a later test ({log})")
