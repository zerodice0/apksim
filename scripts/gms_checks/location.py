"""Location (gms/location, docs/internals/play-services.md "Location") on the fixture's location screen: a known fix, no
fix and then fixes set by `location`, the settings check, a denied permission, that nothing stays subscribed after
removeLocationUpdates or a screen that closed, the LocationListener form with a moving route, availability, flush, the
limits of a request, a PendingIntent's updates in the background after the client unbound, and two instrumentation tests
that share the client libraries' connection. With the switch off, availability.py's baseline covers the screen."""
import re
import subprocess
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

OPTIONS = ["--no-network", "--permissions", "grant"]
STOPPED = "gms: location: framework updates stopped"


def fix(lat, lng):
    return f"ok lat={lat:.6f} lng={lng:.6f} provider=fused"


def line(ctx, app, want, timeout=30):
    """Expects the fixture line `want`, the first of its item since the last open()."""
    item = " ".join(want.split()[:2 if want.startswith("location.update ") else 1]) + " "
    got = app.wait_line(item, timeout)
    ctx.expect(got is not None and got.startswith(want), f"{want!r}: {got!r}")


def tap(ctx, app, button):
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)


def settings_satisfied(ctx, app):
    app.mark()
    tap(ctx, app, "check settings")
    line(ctx, app, "location.settings ok location=true network=true")


def of(app, item):
    """The "ITEM N t=MILLIS ok lat=... lng=..." lines of one item since the mark: (millis, "lat=... lng=...")."""
    found = (re.match(re.escape(item) + r" \d+ t=(\d+) ok (lat=\S+ lng=\S+)", each) for each in app.lines())
    return [(int(m.group(1)), m.group(2)) for m in found if m]


def until(ready, timeout=30):
    """Whether ready() becomes true within timeout seconds."""
    end = time.time() + timeout
    while not ready():
        if time.time() > end:
            return False
        time.sleep(0.1)
    return True


def logged(app, text, since=0, timeout=30):
    """Whether a line with `text` is in the output from line `since` on, waiting for it."""
    return until(lambda: any(text in each for each in app.output[since:]), timeout)


def known_fix(ctx):
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")  # at once: --location's fix is there from the start
    here = fix(51.5007, -0.1246)
    for want in ("location.permission granted", "location.last " + here, "location.current " + here,
                 "location.updates requested", "location.update 1 " + here, "location.update 2 " + here):
        line(ctx, app, want)
    # The fixture removes its callback after the second update.
    ctx.expect(logged(app, STOPPED), "no framework subscription after removeLocationUpdates")
    app.command("wait 2500")
    updates = [each for each in app.lines() if each.startswith("location.update ")]
    ctx.expect(len(updates) == 2, f"two updates and no more: {updates}")
    # Fixes keep coming; the location setting does not change with each (Robolectric logs a broadcast nothing hears).
    changes = sum("android.location.MODE_CHANGED" in each for each in app.output)
    ctx.expect(changes <= 1, f"MODE_CHANGED broadcast only when the setting changes: {changes}")
    app.command("location none")
    app.mark()
    app.command("tap-text run location")
    line(ctx, app, "location.last null")
    line(ctx, app, "location.updates requested")
    app.command("wait 2500")
    ctx.expect(not any(each.startswith("location.update ") for each in app.lines()), "`location none`: no update")
    settings_satisfied(ctx, app)  # with no fix too: the switch is never off
    app.quit()


def no_fix_then_changes(ctx):
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://location")
    line(ctx, app, "location.last null")
    line(ctx, app, "location.updates requested")
    started = time.time()
    line(ctx, app, "location.current null", timeout=45)
    ctx.expect(time.time() - started > 20, "getCurrentLocation waited its 30 s for a fix")
    ctx.expect(not any(each.startswith("location.update ") for each in app.lines()), "no fix: no update")
    app.command("location 37.5665 126.9780")
    line(ctx, app, "location.update 1 " + fix(37.5665, 126.9780))
    app.command("location 35.1796 129.0756")
    line(ctx, app, "location.update 2 " + fix(35.1796, 129.0756))
    ctx.expect(logged(app, STOPPED), "no framework subscription after removeLocationUpdates")
    app.quit()


def screen_closed(ctx):
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    since = len(app.output)
    app.open("gmsfixture://availability")  # the location screen cancels its request and removes its callback
    # Well under getCurrentLocation's 30 s: the cancel reached the service, and no timeout did the job.
    ctx.expect(logged(app, STOPPED, since, timeout=10), "no framework subscription after the screen closed")
    app.command("location 37.5665 126.9780")
    app.command("wait 2500")
    late = [each for each in app.lines() if each.startswith(("location.update ", "location.current ok"))]
    ctx.expect(not late, f"no callback after the screen closed: {late}")
    ctx.expect(app.process.poll() is None, "the app is still running")
    app.quit()


def denied(ctx):
    app = ctx.launch(["--no-network", "--permissions", "deny", "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.permission denied")
    for item in ("location.last", "location.current", "location.updates"):
        line(ctx, app, item + " failure java.lang.SecurityException: Client must have ACCESS_COARSE_LOCATION")
    app.command("wait 2500")
    ctx.expect(not any(each.startswith("location.update ") for each in app.lines()), "denied: no update")
    settings_satisfied(ctx, app)  # needs no permission
    ctx.expect(app.process.poll() is None, "the app is still running")
    app.quit()


def other_forms(ctx):
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")  # the screen's own callback is done

    app.mark()
    tap(ctx, app, "availability")
    line(ctx, app, "location.availability true")
    app.command("location none")
    app.mark()
    tap(ctx, app, "availability")
    line(ctx, app, "location.availability false")
    app.command("location 51.5007 -0.1246")
    app.mark()
    tap(ctx, app, "flush")
    line(ctx, app, "location.flush ok")

    app.command("location run")
    app.mark()
    tap(ctx, app, "listen")
    ctx.expect(until(lambda: len({at for _, at in of(app, "location.listener")}) >= 3),
               f"a LocationListener follows a moving route: {of(app, 'location.listener')[:3]}")

    since = len(app.output)
    app.mark()
    tap(ctx, app, "limited")
    ctx.expect(logged(app, "gms: location: updates complete", since), "two updates end the request of at most two")
    ctx.expect(logged(app, "gms: location: updates expired", since), "the request of 4.5 s expires")
    ctx.expect(until(lambda: len(of(app, "location.interval")) >= 3), "the 3 s request gets updates")
    app.command("wait 500")
    ctx.expect(len(of(app, "location.max")) == 2, f"two updates and no more: {of(app, 'location.max')}")
    # The duration counts from the request; the fix it got at once is up to a second older than that.
    timed = [t for t, _ in of(app, "location.duration")]
    app.command("wait 2500")
    ctx.expect(len(timed) >= 2 and timed[-1] - timed[0] <= 5500 and len(of(app, "location.duration")) == len(timed),
               f"no update past the 4.5 s duration: {timed}")
    slow = [t for t, _ in of(app, "location.interval")]
    ctx.expect(all(b - a >= 3000 for a, b in zip(slow, slow[1:])), f"updates at least 3 s apart: {slow}")
    ctx.expect(len(of(app, "location.listener")) > len(slow), "while the 1 s listener gets more")
    app.open("gmsfixture://availability")  # the screen removes its listeners
    ctx.expect(logged(app, STOPPED, since, timeout=10), "no framework subscription after the screen closed")
    app.quit()


def pending_intent_in_background(ctx):
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    app.mark()
    tap(ctx, app, "pending intent")
    line(ctx, app, "location.pending requested")
    here = "lat=51.500700 lng=-0.124600"
    ctx.expect(until(lambda: of(app, "location.intent")) and of(app, "location.intent")[0][1] == here,
               "a PendingIntent gets the fix")
    since = len(app.output)
    app.command("home")
    # In the background the idle client disconnects after 10 s and unbinds 5 s later.
    ctx.expect(logged(app, "gms: location: client unbound (1 subscribed)", since, timeout=60),
               "the client unbound and the request stays")
    before = len(of(app, "location.intent"))
    ctx.expect(until(lambda: len(of(app, "location.intent")) >= before + 3, timeout=15),
               f"updates go on after the unbind: {before} then {len(of(app, 'location.intent'))}")
    app.command("resume")
    app.command("wait 1000")
    since = len(app.output)
    app.mark()
    tap(ctx, app, "remove pending")
    line(ctx, app, "location.pending removed")
    ctx.expect(logged(app, STOPPED, since), "removeLocationUpdates on a new connection ends them")
    ended = len(of(app, "location.intent"))
    app.command("wait 2500")
    ctx.expect(len(of(app, "location.intent")) == ended, "no update after it")
    app.quit()


def two_tests(ctx):
    """LocationTwiceTest (the fixture's androidTest, built by its build.sh): the second test's calls are answered by the
    new test's simulation, and nothing of the first test's request stays."""
    test_apk = ctx.apk.parents[1] / "androidTest/debug/gms-fixture-debug-androidTest.apk"
    if not ctx.expect(test_apk.is_file(), f"the test APK is built: {test_apk}"):
        return
    command = [str(ROOT / "apksim"), "--play-services", "sim", "--no-network", "--permissions", "grant",
               "--instrument", str(test_apk), "-e", "class", "dev.apksim.gmsfixture.LocationTwiceTest", str(ctx.apk)]
    out = subprocess.run(command, cwd=ROOT, stdin=subprocess.DEVNULL, capture_output=True, text=True, errors="replace",
                         timeout=300)
    text = out.stdout + out.stderr
    log = ROOT / "work/gms-check/location-instrument.log"
    log.write_text(text)
    ctx.expect(out.returncode == 0 and "OK (2 tests)" in text, f"both tests' location calls are answered ({log})")
    # Each test leaves a PendingIntent's request registered.
    ctx.expect(STOPPED in text and "gms: location: updates requested (2 subscribed)" not in text,
               "the second test does not inherit the first one's request")


def run(ctx):
    if ctx.mode != "sim":
        return
    known_fix(ctx)
    no_fix_then_changes(ctx)
    screen_closed(ctx)
    denied(ctx)
    other_forms(ctx)
    pending_intent_in_background(ctx)
    if ctx.cold:  # a test run boots its own JVM either way
        two_tests(ctx)
