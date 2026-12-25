"""Location (gms/location, docs/internals/play-services.md "Location") on the fixture's location screen: a known fix, no
fix and then fixes set by `location`, the settings check, a denied permission, that nothing stays subscribed after
removeLocationUpdates or a screen that closed, the LocationListener form with a moving route, availability, flush, the
limits of a request, a PendingIntent's updates in the background after the client unbound, geofences (ENTER, DWELL,
EXIT, the initial trigger, expiry, removal, the background permission), activity recognition and its transitions, mock
mode, coarse coordinates, a geofence across process-death, the Sleep API, the fused orientation from apksim's sensors,
the location setting off (nulls, availability, the settings dialog, a PendingIntent's availability), Google Location
Accuracy off (network provider, balanced requests, the settings check), geofences ended by either switch, DWELL for a
geofence added inside, a fix's accuracy and the responsiveness, the framework's LocationManager without the fine
location (coarse, 10 minutes apart), and two instrumentation tests that share the client libraries' connection. Then fixtures with location libraries from before 21.1 (build.sh builds them too): their reads,
updates, a geofence and mock mode. With the switch off, availability.py's baseline covers the screen."""
import re
import subprocess
import tempfile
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
        line(ctx, app, item + " failure java.lang.SecurityException: uid ")
        got = app.wait_line(item + " ")
        ctx.expect(got.endswith(" does not have any of [android.permission.ACCESS_FINE_LOCATION, "
                                "android.permission.ACCESS_COARSE_LOCATION]."), f"a device's message: {got!r}")
    app.command("wait 2500")
    ctx.expect(not any(each.startswith("location.update ") for each in app.lines()), "denied: no update")
    for button, item in (("geofence", "location.geofence"), ("activity updates", "activity.updates"),
                         ("activity transitions", "activity.transitions"), ("sleep on", "sleep.updates"),
                         ("flush", "location.flush")):
        app.mark()
        tap(ctx, app, button)
        line(ctx, app, item + " failure java.lang.SecurityException: ")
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
    ctx.expect("location.intentAvailability true" in app.lines(), "and the availability with it")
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


def said(ctx, app, want, timeout=30):
    """Expects some fixture line since the mark that starts with `want`."""
    got = app.wait_line(want, timeout)
    ctx.expect(got is not None, f"a line {want!r} (got {app.lines()[-5:]})")


def refused(ctx, app, item, code):
    """A failure with this ApiException status; R8 renames the class in a release build's line."""
    got = app.wait_line(item + " failure ", 30)
    ctx.expect(got is not None and f" code={code}" in got, f"{item} failure with code {code}: {got!r}")


def fence_lines(app):
    return [each for each in app.lines() if each.startswith("location.fence ")]


def geofences(ctx):
    inside, outside = "location 37.5665 126.9780", "location 35.1796 129.0756"
    here = "ok lat=37.566500 lng=126.978000"
    app = ctx.launch([*OPTIONS, "--location", "35.1796,129.0756"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    app.mark()
    tap(ctx, app, "geofence")
    said(ctx, app, "location.geofence added")
    app.command("wait 2500")  # "brief" expires after 1.5 s
    ctx.expect(not fence_lines(app), f"outside, with the enter trigger alone: no event: {fence_lines(app)}")
    app.mark()
    app.command(inside)
    said(ctx, app, "location.fence ENTER home " + here)  # not "home,brief"
    said(ctx, app, "location.fence DWELL home " + here)
    app.command(outside)
    said(ctx, app, "location.fence EXIT home ok lat=35.179600 lng=129.075600")
    ctx.expect(len(fence_lines(app)) == 3, f"each transition once: {fence_lines(app)}")

    app.mark()
    app.command(inside)
    said(ctx, app, "location.fence ENTER home " + here)
    app.mark()
    tap(ctx, app, "remove fences")
    said(ctx, app, "location.geofence removed")
    app.command(outside)
    app.command("wait 3000")
    ctx.expect(not fence_lines(app), f"removed by PendingIntent: no event: {fence_lines(app)}")
    app.command(inside)
    app.command("wait 1500")
    app.mark()
    tap(ctx, app, "geofence")  # inside: the initial trigger
    said(ctx, app, "location.fence ENTER home,brief " + here)
    app.command("wait 3000")  # past "home"'s loitering delay: ENTER was the only initial trigger
    ctx.expect(len(fence_lines(app)) == 1, f"added inside with the enter trigger: no DWELL: {fence_lines(app)}")
    app.mark()
    tap(ctx, app, "remove fence ids")  # "home"
    said(ctx, app, "location.geofence removed")
    app.command(outside)
    app.command("wait 2500")
    ctx.expect(not fence_lines(app), f"removed by ID: no event: {fence_lines(app)}")

    app.command("permission revoke android.permission.ACCESS_BACKGROUND_LOCATION")
    app.mark()
    tap(ctx, app, "geofence")
    refused(ctx, app, "location.geofence", 1004)
    app.quit()


def activity(ctx):
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    app.mark()
    tap(ctx, app, "activity transitions")
    said(ctx, app, "activity.transitions requested")
    tap(ctx, app, "activity updates")
    said(ctx, app, "activity.updates requested")
    ctx.expect(until(lambda: app.lines().count("activity.update STILL 100") >= 2),
               "STILL at once and then every interval")
    ctx.expect(app.command("gms activity WALKING 80") == "ok", "gms activity WALKING 80")
    said(ctx, app, "activity.update WALKING 80")
    said(ctx, app, "activity.transition STILL:EXIT WALKING:ENTER")
    app.mark()
    app.command("gms activity TILTING")
    said(ctx, app, "activity.update TILTING 100")
    app.command("gms activity IN_VEHICLE")
    said(ctx, app, "activity.transition WALKING:EXIT IN_VEHICLE:ENTER")
    moves = [each for each in app.lines() if each.startswith("activity.transition ")]
    ctx.expect(len(moves) == 1, f"TILTING is no transition: {moves}")
    ctx.expect(app.command("gms activity").startswith("activity IN_VEHICLE 100; 1 update"), "gms activity reports it")
    ctx.expect(app.command("gms activity SWIMMING").startswith("error:"), "an unknown activity is refused")
    app.mark()
    tap(ctx, app, "remove activity")
    said(ctx, app, "activity.removed updates")
    said(ctx, app, "activity.removed transitions")
    app.mark()
    app.command("gms activity STILL")
    app.command("wait 2500")
    ctx.expect(not any(each.startswith(("activity.update ", "activity.transition ")) for each in app.lines()),
               f"nothing after removal: {app.lines()}")
    app.quit()


def mock_mode(ctx):
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    tap(ctx, app, "listen")
    app.mark()
    tap(ctx, app, "mock")
    said(ctx, app, "location.mock on")
    said(ctx, app, "location.mocked ok lat=48.858400 lng=2.294500 provider=mock mock=true")
    said(ctx, app, "location.framework ok lat=51.500700 lng=-0.124600")  # LocationManager is not mocked
    there = "lat=48.858400 lng=2.294500"
    ctx.expect(until(lambda: any(at == there for _, at in of(app, "location.listener"))),
               f"a listener gets the mock location: {of(app, 'location.listener')}")
    app.mark()
    app.command("wait 2500")
    ctx.expect(all(at == there for _, at in of(app, "location.listener")),
               f"no real fix in mock mode: {of(app, 'location.listener')}")
    app.mark()
    tap(ctx, app, "mock off")
    said(ctx, app, "location.mock off")
    refused(ctx, app, "location.mockAfter", 10)
    ctx.expect(until(lambda: any(at == "lat=51.500700 lng=-0.124600" for _, at in of(app, "location.listener"))),
               f"real fixes again: {of(app, 'location.listener')}")
    app.quit()


def coordinates(line_):
    """(lat, lng) of a fixture line with "lat=... lng=...", or None."""
    found = re.search(r"lat=(\S+) lng=(\S+)", line_ or "")
    return (float(found[1]), float(found[2])) if found else None


def coarse(ctx):
    exact = (37.5665, 126.978)
    options = ["--no-network", "--location", "37.5665,126.9780", "--clock", "2026-01-01T00:00:00Z"]

    def is_coarse(at):
        # About 2 km of grid and a random offset of 500 m a standard deviation.
        return at is not None and at != exact and abs(at[0] - exact[0]) < 0.05 and abs(at[1] - exact[1]) < 0.05

    seen = []
    for _ in range(2):
        app = ctx.launch([*options, "--permissions", "deny"])
        app.command("permission grant android.permission.ACCESS_COARSE_LOCATION")
        app.open("gmsfixture://location")
        last = app.wait_line("location.last ")
        current = app.wait_line("location.current ")
        update = app.wait_line("location.update 1 ")
        ctx.expect(is_coarse(coordinates(last)), f"coarse permission: a coarse last location: {last!r}")
        ctx.expect(coordinates(current) == coordinates(last) == coordinates(update),
                   f"and the same one for current and updates: {current!r} {update!r}")
        seen.append(coordinates(last))
        app.mark()
        tap(ctx, app, "granularity")
        for name in ("level", "coarse"):
            got = app.wait_line(f"location.granularity.{name} ")
            ctx.expect(coordinates(got) == coordinates(last) and got.endswith(" accuracy=2000"),
                       f"granularity {name}: {got!r}")
        said(ctx, app, "location.granularity.fine failure java.lang.SecurityException")
        app.quit()
    ctx.expect(seen[0] == seen[1], f"the same slot and clock give the same offset: {seen}")

    app = ctx.launch([*options, "--permissions", "grant"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.last " + fix(*exact))
    app.mark()
    tap(ctx, app, "granularity")
    for name in ("level", "fine"):
        said(ctx, app, f"location.granularity.{name} " + fix(*exact))
    got = app.wait_line("location.granularity.coarse ")
    ctx.expect(coordinates(got) == seen[0], f"fine permission, coarse granularity: {got!r}")
    app.quit()


def old_library(ctx, apk):
    """testapks/gms-fixture/legacy with one of its location libraries: the reads, updates, a geofence and mock mode."""
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"], apk=apk)
    here = fix(51.5007, -0.1246)
    for want in ("legacy.last " + here, "legacy.current " + here, "legacy.availability true",
                 "legacy.callbackRequested ok", "legacy.callback 2 " + here, "legacy.callbackRemoved ok",
                 "legacy.intentRequested ok", "legacy.intent " + here, "legacy.intentAvailability true",
                 "legacy.api.last " + here,
                 "legacy.api.requested true", "legacy.api.update 2 " + here):
        said(ctx, app, want)
    app.command("location 37.5665 126.9780")
    app.mark()
    said(ctx, app, "legacy.intent " + fix(37.5665, 126.9780))
    app.command("location 35.1796 129.0756")
    app.mark()
    tap(ctx, app, "geofence")
    said(ctx, app, "legacy.geofence added")
    app.command("location 37.5665 126.9780")
    said(ctx, app, "legacy.fence ENTER home")
    app.command("location 35.1796 129.0756")
    said(ctx, app, "legacy.fence EXIT home")
    app.mark()
    tap(ctx, app, "remove geofence")
    said(ctx, app, "legacy.geofence removed")
    app.mark()
    tap(ctx, app, "mock")
    said(ctx, app, "legacy.mock on")
    mocked = "ok lat=48.858400 lng=2.294500 provider=mock"
    said(ctx, app, "legacy.mocked " + mocked)
    said(ctx, app, "legacy.intent " + mocked)
    app.quit()


def old_libraries(ctx):
    """Location 19.0.1, 20.0.0 and 21.0.1, built by the fixture's build.sh; its --release builds them with R8, and those
    are checked when they are there."""
    folder = ctx.apk.parents[1] / "legacy"
    for version in ("19", "20", "21"):
        apk = folder / f"gms-fixture-legacy-{version}.apk"
        if ctx.expect(apk.is_file(), f"the old library's APK is built: {apk}"):
            old_library(ctx, apk)
        release = folder / f"gms-fixture-legacy-{version}-release.apk"
        if release.is_file():
            old_library(ctx, release)
        else:
            print(f"     location: no R8 build to check ({release.name}: testapks/gms-fixture/build.sh --release)")


def lasting_geofence(ctx):
    """A registration outlives the activities' death and rebuilding (process-death keeps the Application)."""
    app = ctx.launch([*OPTIONS, "--location", "35.1796,129.0756"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    app.mark()
    tap(ctx, app, "lasting geofence")
    said(ctx, app, "location.lasting added")
    answer = app.command("process-death")
    ctx.expect(answer.startswith("ok"), f"process-death: {answer}")
    app.command("wait 1000")
    app.mark()
    app.command("location 37.5665 126.9780")
    said(ctx, app, "location.lasting ENTER lasting")
    app.quit()


def state(ctx, app, on):
    """What LocationManager and Play services say of the location setting."""
    app.mark()
    tap(ctx, app, "location state")
    word = "true" if on else "false"
    said(ctx, app, f"location.state enabled={word} gps={word} network={word} fused={word} last={'set' if on else 'null'}")
    said(ctx, app, f"location.accuracy {word}")
    app.mark()
    tap(ctx, app, "availability")
    said(ctx, app, f"location.availability {word}")


def switched_off(ctx):
    """The location setting off (`location off`): no location anywhere, and back with `location on`."""
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    state(ctx, app, True)
    ctx.expect(app.command("location off") == "ok", "location off")
    ctx.expect(app.command("location") == "off", "location reports it")
    ctx.expect(app.command("gms location") == "location off, accuracy on; next settings dialog ok",
               "gms location reports it")
    state(ctx, app, False)
    app.mark()
    tap(ctx, app, "run location")
    started = time.time()
    for want in ("location.last null", "location.current null", "location.updates requested"):
        said(ctx, app, want)
    ctx.expect(time.time() - started < 15, "getCurrentLocation does not wait for a fix with the setting off")
    app.command("location 37.5665 126.9780")  # where the device is, not the setting
    app.command("wait 2500")
    ctx.expect(any("the location setting is off" in each for each in app.output), "a position given while off says so")
    ctx.expect(not any(each.startswith(("location.update ", "location.callbackAvailability "))
                       for each in app.lines()), f"off: no update, and no availability: {app.lines()}")
    app.mark()
    tap(ctx, app, "check settings")
    said(ctx, app, "location.settings resolvable code=6")
    app.mark()
    ctx.expect(app.command("location on") == "ok", "location on")
    said(ctx, app, "location.callbackAvailability true")
    said(ctx, app, "location.update 1 " + fix(37.5665, 126.9780))
    state(ctx, app, True)

    app.mark()
    tap(ctx, app, "pending intent")
    said(ctx, app, "location.intentAvailability true")
    ctx.expect(until(lambda: of(app, "location.intent")), "a PendingIntent gets the fix")
    app.mark()
    app.command("location off")
    said(ctx, app, "location.intentAvailability false")
    app.mark()
    app.command("wait 2500")
    ctx.expect(not of(app, "location.intent"), f"off: no location for a PendingIntent: {app.lines()}")
    app.command("location on")
    said(ctx, app, "location.intentAvailability true")
    ctx.expect(until(lambda: of(app, "location.intent")), "and the fixes again with the setting on")

    # Mock mode does not override the switch.
    app.mark()
    tap(ctx, app, "mock sharp")
    said(ctx, app, "location.mockSet ok")
    app.command("location off")
    app.mark()
    tap(ctx, app, "availability")
    said(ctx, app, "location.availability false")
    app.mark()
    tap(ctx, app, "run location")
    for want in ("location.last null", "location.current null", "location.updates requested"):
        said(ctx, app, want)
    app.command("wait 1500")
    ctx.expect(not any(each.startswith("location.update ") for each in app.lines()),
               f"off: no mock location either: {app.lines()}")
    app.quit()


def settings_dialog(ctx):
    """The dialog a settings check offers with location off: cancelled once, then turning location on. Launched with the
    setting off, as `--setting` gives it."""
    app = ctx.launch([*OPTIONS, "--setting", "secure:location_mode=0", "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.last null")
    state(ctx, app, False)
    ctx.expect(app.command("gms location next cancel") == "ok", "gms location next cancel")
    app.mark()
    tap(ctx, app, "resolve settings")
    said(ctx, app, "location.resolve required code=6")
    said(ctx, app, "location.resolved canceled location=false gps=false network=false present=true")
    state(ctx, app, False)
    app.mark()
    tap(ctx, app, "resolve settings")  # the next dialog answers OK again
    said(ctx, app, "location.resolved ok location=true gps=true network=true present=true")
    state(ctx, app, True)
    app.mark()
    tap(ctx, app, "run location")
    said(ctx, app, "location.last " + fix(51.5007, -0.1246))
    app.mark()
    tap(ctx, app, "resolve settings")
    said(ctx, app, "location.resolve not needed")

    # An app that restarts its process finds the switches and the next dialog's answer as they were.
    for command in ("location off", "location accuracy off", "gms location next cancel", "restart"):
        ctx.expect(app.command(command).startswith("ok"), command)
    app.open("gmsfixture://location")
    line(ctx, app, "location.last null")
    want = "location off, accuracy off; next settings dialog cancel"
    got = app.command("gms location")
    ctx.expect(got == want, f"after a restart: {got}")
    app.quit()


def accuracy(ctx):
    """Google Location Accuracy off: no network location, so no network provider and nothing for balanced requests but
    what GPS finds for another; the settings check wants it for more than passive requests, and its dialog turns it on."""
    app = ctx.launch([*OPTIONS, "--location", "51.5007,-0.1246"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    ctx.expect(app.command("location accuracy") == "on", "accuracy is on at first")
    ctx.expect(app.command("location accuracy off") == "ok", "location accuracy off")
    ctx.expect(app.command("location accuracy") == "off", "location accuracy reports it")
    ctx.expect(app.command("gms location") == "location on, accuracy off; next settings dialog ok",
               "gms location reports it")
    app.mark()
    tap(ctx, app, "location state")
    said(ctx, app, "location.state enabled=true gps=true network=false fused=true last=set")
    said(ctx, app, "location.accuracy false")
    app.mark()
    tap(ctx, app, "check settings")
    said(ctx, app, "location.settings resolvable code=6")
    app.mark()
    tap(ctx, app, "check passive")
    said(ctx, app, "location.passive ok location=true network=false")

    app.mark()
    tap(ctx, app, "balanced")
    said(ctx, app, "location.balancedCurrent null")
    app.command("wait 1500")
    ctx.expect(not of(app, "location.balanced"), f"balanced alone: no fix without GPS: {app.lines()}")
    tap(ctx, app, "listen")  # high accuracy: GPS is on, and balanced sees its fixes
    ctx.expect(until(lambda: of(app, "location.balanced")), "balanced gets what GPS finds for another request")
    app.open("gmsfixture://availability")
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    app.command("wait 500")
    app.mark()
    tap(ctx, app, "balanced")
    said(ctx, app, "location.balancedCurrent null")
    ctx.expect(not of(app, "location.balanced"), f"again nothing without GPS: {app.lines()}")
    app.command("location accuracy on")
    ctx.expect(until(lambda: of(app, "location.balanced")), "and fixes with accuracy back on")

    app.command("location accuracy off")
    ctx.expect(app.command("gms location next cancel") == "ok", "gms location next cancel")
    app.mark()
    tap(ctx, app, "resolve settings")
    said(ctx, app, "location.resolve required code=6")
    said(ctx, app, "location.resolved canceled location=true gps=true network=false present=true")
    app.mark()
    tap(ctx, app, "resolve settings")
    said(ctx, app, "location.resolved ok location=true gps=true network=true present=true")
    ctx.expect(app.command("location accuracy") == "on", "the dialog turned accuracy on")
    app.quit()

    app = ctx.launch([*OPTIONS, "--setting", "secure:apksim_location_accuracy=0"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    app.mark()
    tap(ctx, app, "location state")
    said(ctx, app, "location.state enabled=true gps=true network=false")
    said(ctx, app, "location.accuracy false")
    app.quit()


def geofences_unavailable(ctx):
    """Turning location or its accuracy off ends the geofences with an error event, and adding one then fails."""
    inside = "location 37.5665 126.9780"
    app = ctx.launch([*OPTIONS, "--location", "35.1796,129.0756"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    for off, on in (("location off", "location on"), ("location accuracy off", "location accuracy on")):
        app.command("location 35.1796 129.0756")
        app.mark()
        tap(ctx, app, "geofence")
        said(ctx, app, "location.geofence added")
        app.command("wait 2000")  # "brief" expires
        app.mark()
        app.command(off)
        said(ctx, app, "location.fence error 1000")
        app.command("wait 500")
        ctx.expect(len(fence_lines(app)) == 1, f"one error event: {fence_lines(app)}")
        app.mark()
        tap(ctx, app, "geofence")
        refused(ctx, app, "location.geofence", 1000)
        app.mark()
        app.command(on)
        app.command(inside)
        app.command("wait 2500")
        ctx.expect(not fence_lines(app), f"{off}: the geofence is gone after {on}: {fence_lines(app)}")
        app.mark()
        tap(ctx, app, "geofence")  # added again, inside: the initial trigger
        said(ctx, app, "location.fence ENTER home,brief")
        app.mark()
        tap(ctx, app, "remove fences")
        said(ctx, app, "location.geofence removed")
    app.quit()


def fence_reports(ctx):
    """A geofence added inside with the DWELL trigger, the responsiveness, and a fix whose accuracy exceeds the
    radius."""
    inside, outside = "location 37.5665 126.9780", "location 35.1796 129.0756"
    app = ctx.launch([*OPTIONS, "--location", "37.5665,126.9780"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    app.mark()
    started = time.time()
    tap(ctx, app, "dwell geofence")
    said(ctx, app, "location.fence DWELL dwell ")
    took = time.time() - started
    ctx.expect(took >= 5.9, f"added inside: DWELL 4.6 s after its loitering delay of 1.5 s: {took:.1f}")
    ctx.expect(len(fence_lines(app)) == 1, f"and no ENTER: the trigger is DWELL alone: {fence_lines(app)}")
    app.mark()
    tap(ctx, app, "remove fences")
    said(ctx, app, "location.geofence removed")

    app.command(outside)
    app.command("wait 1500")
    app.mark()
    tap(ctx, app, "slow geofence")
    said(ctx, app, "location.slow added")
    app.command("wait 1500")
    for command, transition in ((inside, "ENTER"), (outside, "EXIT")):
        app.mark()
        started = time.time()
        app.command(command)
        said(ctx, app, f"location.fence {transition} slow ")
        took = time.time() - started
        ctx.expect(took >= 2.9, f"{transition} no sooner than the responsiveness of 3 s: {took:.1f}")
    app.mark()
    app.command(inside)
    app.command("wait 1200")
    app.command(outside)  # back before the report was due
    app.command("wait 4000")
    ctx.expect(not fence_lines(app), f"crossed back within the responsiveness: no event: {fence_lines(app)}")
    app.mark()
    tap(ctx, app, "remove fences")
    said(ctx, app, "location.geofence removed")

    tap(ctx, app, "geofence")
    said(ctx, app, "location.geofence added")
    app.command("wait 2000")  # "brief" expires
    app.mark()
    tap(ctx, app, "mock sharp")  # 150 m from the centre, 3 m accurate
    said(ctx, app, "location.fence ENTER home ok ")
    said(ctx, app, "location.mockSet ok")
    # 100 m accurate, around the edge of the 200 m: out once all of the circle is, in once all of it is.
    for metres, want in ((230, None), (320, "EXIT"), (150, None), (90, "ENTER")):
        app.mark()
        tap(ctx, app, f"mock {metres}m")
        said(ctx, app, "location.mockSet ok")
        if want:
            said(ctx, app, f"location.fence {want} home ")
        else:
            app.command("wait 1500")
            ctx.expect(not fence_lines(app), f"{metres} m, 100 m accurate: the fix cannot tell: {fence_lines(app)}")
    app.quit()


def framework_coarse(ctx):
    """The framework's LocationManager without the fine location: coarse fixes, updates and the last location 10 minutes
    apart at least, and `location` still says the exact position; without either permission, a SecurityException."""
    exact = (37.5665, 126.978)
    options = ["--no-network", "--location", "37.5665,126.9780", "--clock", "2026-01-01T00:00:00Z"]

    def is_coarse(at):
        return at is not None and at != exact and abs(at[0] - exact[0]) < 0.05 and abs(at[1] - exact[1]) < 0.05

    app = ctx.launch([*options, "--permissions", "deny"])
    app.command("permission grant android.permission.ACCESS_COARSE_LOCATION")
    app.open("gmsfixture://location")
    fused = coordinates(app.wait_line("location.last "))
    app.command("wait 2500")
    app.mark()
    tap(ctx, app, "framework")
    last = app.wait_line("framework.last ")
    first = app.wait_line("framework.update 1 ")
    ctx.expect(is_coarse(coordinates(last)) and coordinates(last) == fused,
               f"a coarse last location, the fused one: {last!r} {fused}")
    ctx.expect(coordinates(first) == fused, f"and coarse updates: {first!r}")
    tap(ctx, app, "listen")
    ctx.expect(until(lambda: of(app, "location.listener")), "a fused listener gets its first fix")
    app.mark()
    app.command("location 35.1796 129.0756")
    app.command("wait 3000")
    later = [each for each in app.lines() if each.startswith(("framework.update ", "location.listener "))]
    ctx.expect(not later, f"no further update within 10 minutes: {later}")
    tap(ctx, app, "framework")
    again = app.wait_line("framework.last ")
    ctx.expect(coordinates(again) == fused, f"the coarse last location is held as long: {again!r}")
    ctx.expect(app.command("location") == "35.179600, 129.075600", "`location` says the exact position")

    # A disabled provider forgets its last location, and availability comes back with the next fix, not in 10 minutes.
    app.mark()
    ctx.expect(app.command("location none") == "ok", "location none")
    said(ctx, app, "location.callbackAvailability false")
    app.mark()
    app.command("location 48.8584 2.2945")
    said(ctx, app, "location.callbackAvailability true")
    app.mark()
    tap(ctx, app, "framework")
    moved = coordinates(app.wait_line("framework.last "))
    ctx.expect(moved is not None and abs(moved[0] - 48.8584) < 0.05, f"not the position from before: {moved}")
    app.command("location off")
    app.command("location -33.8568 151.2153")
    app.command("location on")
    app.command("wait 1500")
    app.mark()
    tap(ctx, app, "framework")
    moved = coordinates(app.wait_line("framework.last "))
    ctx.expect(moved is not None and abs(moved[0] + 33.8568) < 0.05, f"nor from before the setting was off: {moved}")
    ctx.expect(app.command("location -33.8568 151.2153") == "ok", "location")
    app.command("permission grant android.permission.ACCESS_FINE_LOCATION")
    app.mark()
    tap(ctx, app, "framework")
    said(ctx, app, "framework.last ok lat=-33.856800 lng=151.215300")
    app.quit()

    # With neither permission LocationManager refuses, as AOSP does.
    app = ctx.launch([*options, "--permissions", "deny"])
    app.open("gmsfixture://location")
    line(ctx, app, "location.permission denied")
    app.command("wait 1000")  # the line comes before the buttons are laid out
    app.mark()
    tap(ctx, app, "framework")
    for item in ("framework.last", "framework.current", "framework.update"):
        got = app.wait_line(item + " ")
        ctx.expect(got is not None and got.startswith(item + " failure java.lang.SecurityException: uid ")
                   and got.endswith(" does not have android.permission.ACCESS_COARSE_LOCATION or "
                                    "android.permission.ACCESS_FINE_LOCATION."), f"no permission: {got!r}")
    ctx.expect(app.command("location") == "37.566500, 126.978000", "`location` needs no permission of the app's")
    ctx.expect(app.process.poll() is None, "the app is still running")
    app.quit()


def sleep_events(ctx):
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    app.mark()
    tap(ctx, app, "sleep on")
    said(ctx, app, "sleep.updates requested")
    ctx.expect(app.command("gms sleep") == "sleep 1 requests", "gms sleep reports the request")
    ctx.expect(app.command("gms sleep classify 80 2 3") == "ok", "gms sleep classify")
    said(ctx, app, "sleep.classify confidence=80 motion=2 light=3 recent=true")
    ctx.expect(app.command("gms sleep segment 420") == "ok", "gms sleep segment")
    said(ctx, app, "sleep.segment minutes=420 status=0 recent=true")
    app.mark()
    app.command("gms sleep segment 30 MISSING_DATA")
    said(ctx, app, "sleep.segment minutes=30 status=1 recent=true")
    ctx.expect(app.command("gms sleep classify 101").startswith("error:"), "a confidence over 100 is refused")
    app.mark()
    tap(ctx, app, "classify only")  # the same PendingIntent: this request replaces the first
    said(ctx, app, "sleep.updates requested")
    app.command("gms sleep segment 60")
    app.command("gms sleep classify 10")
    said(ctx, app, "sleep.classify confidence=10 motion=1 light=1 recent=true")
    ctx.expect(not any(each.startswith("sleep.segment ") for each in app.lines()), "classifications alone")
    app.mark()
    tap(ctx, app, "sleep off")
    said(ctx, app, "sleep.removed ok")
    app.mark()
    app.command("gms sleep classify 90")
    app.command("wait 1500")
    ctx.expect(not any(each.startswith(("sleep.classify ", "sleep.segment ")) for each in app.lines()),
               f"nothing after removal: {app.lines()}")
    app.quit()


def orientation(ctx):
    """The fused orientation is apksim's sensors' pose: upright portrait at rest, then as `sensor` and `rotate` say."""
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    app.mark()
    tap(ctx, app, "orientation on")
    said(ctx, app, "orientation.updates requested")
    said(ctx, app, "orientation.value heading=0 attitude=0.71,0.00,0.00,0.71 error=5")
    said(ctx, app, "orientation.stream 5")
    answer = app.command("settle")
    ctx.expect(answer.startswith("ok") or answer.startswith("settled"), f"the app settles while it listens: {answer}")
    app.mark()
    app.command("sensor tilt 0 0")  # flat, its top to the north
    said(ctx, app, "orientation.value heading=0 attitude=0.00,0.00,0.00,1.00 error=5")
    app.mark()
    app.command("sensor accel 9.81 0 0")  # held upright on its side
    said(ctx, app, "orientation.value heading=0 attitude=0.50,-0.50,0.50,0.50 error=5")
    app.mark()
    tap(ctx, app, "orientation off")
    said(ctx, app, "orientation.removed ok")
    app.mark()
    app.command("sensor tilt 0 0")
    app.command("wait 1500")
    ctx.expect(not any(each.startswith("orientation.value ") for each in app.lines()), "nothing after removal")
    ctx.expect("listeners: 0," in app.command("sensor list"), "and no sensor listener left")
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
    # Each test leaves a PendingIntent's request and a geofence registered.
    ctx.expect(STOPPED in text and "gms: location: updates requested (2 subscribed)" not in text,
               "the second test does not inherit the first one's request")
    ctx.expect("gms: location: geofences added (1 geofences)" in text and "(2 geofences)" not in text,
               "nor its geofence")


def registrations_outlive_the_process(ctx):
    """Geofences, PendingIntent updates, activity and sleep requests are Play services' on a device: they are there at
    the app's next launch, wake its process with no activity, and are gone once another APK is installed."""
    place, away = "37.5665,126.9780", "35.1796,129.0756"
    slot = [*OPTIONS, "--data-slots", "gmsregistrations"]
    app = ctx.launch([*slot, "--location", away])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    for button, want in (("lasting geofence", "location.lasting added"), ("slow updates", "location.slow update"),
                         ("activity updates", "activity.updates requested"),
                         ("activity transitions", "activity.transitions requested"), ("sleep on", "sleep.updates requested"),
                         ("pending intent", "location.pending requested")):
        app.mark()
        tap(ctx, app, button)
        ctx.expect(app.wait_line(want) is not None, f"{button}: {app.lines()[-4:]}")
    app.command("wait 1000")
    app.quit()

    def held(app, what):
        activity, sleep = app.command("gms activity"), app.command("gms sleep")
        ctx.expect(activity.endswith("1 update requests, 1 transition requests"), f"{what}: {activity}")
        ctx.expect(sleep == "sleep 1 requests", f"{what}: {sleep}")

    app = ctx.launch([*slot, "--location", away, "--no-activity"], fresh=False)
    held(app, "at the next launch")
    ctx.expect(logged(app, "gms: location: geofence restored (1 geofences)"), "the geofence is restored")
    ctx.expect(logged(app, "gms: location: updates restored (2 subscribed)"), "and both PendingIntents' updates")
    app.mark()
    app.command("location " + place.replace(",", " "))
    ctx.expect(app.wait_line("location.lasting ENTER lasting") is not None,
               f"entering it starts the app's receiver with no activity: {app.lines()}")
    app.command("wait 1000")
    app.quit()

    app = ctx.launch([*slot, "--location", place, "--no-activity"], fresh=False)
    held(app, "and at the one after")
    app.command("wait 2000")
    ctx.expect("location.lasting ENTER lasting" not in app.lines(), f"still inside: no second ENTER: {app.lines()}")
    app.quit()

    other = ctx.apk.parent.parent / "noAdId" / "gms-fixture-noAdId.apk"
    for apk, what in ((other, "another APK of the app (an update)"), (ctx.apk, "and back again")):
        app = ctx.launch([*slot, "--location", away, "--no-activity"], fresh=False, apk=apk)
        activity = app.command("gms activity")
        ctx.expect(activity.endswith("0 update requests, 0 transition requests"), f"{what}: {activity}")
        app.mark()
        app.command("location " + place.replace(",", " "))
        app.command("wait 1500")
        ctx.expect(not app.lines(), f"{what}: no geofence: {app.lines()}")
        app.quit()


def gms_folder(app):
    """The running app's gms folder in its data slot."""
    return Path(re.search(r" data=(.*?) clockAheadMs=", app.command("stats")).group(1) + ".device") / "gms"


def kept_as_the_app_left_them(ctx):
    """What is kept follows what the app did after it registered: a cancelled PendingIntent's registration is gone, new
    extras are the ones sent, nothing is written while nothing changes, and a failed write is tried again."""
    place, away = "37.5665 126.9780", "35.1796,129.0756"
    slot = [*OPTIONS, "--data-slots", "gmskept"]
    app = ctx.launch(slot)  # no location: nothing else is written
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    kept = gms_folder(app) / "registrations"
    tap(ctx, app, "later cancelled geofence")
    said(ctx, app, "location.later cancelled")
    ctx.expect(until(lambda: not kept.exists(), 5), "a cancelled PendingIntent's geofence is not kept")
    blocked = kept.with_name("registrations.tmp")  # a folder where the new file is written first
    blocked.mkdir(parents=True)
    app.mark()
    since = len(app.output)
    tap(ctx, app, "changed extras")
    said(ctx, app, "location.changed updated")
    ctx.expect(logged(app, "gms: state: registrations not saved", since, 10), "a write that fails is said")
    blocked.rmdir()
    ctx.expect(until(kept.exists, 5), "and tried again")
    app.command("wait 1000")
    app.quit()

    app = ctx.launch([*slot, "--location", away, "--no-activity"], fresh=False)
    app.command("wait 1500")
    written = kept.stat().st_mtime_ns
    app.command("wait 3000")
    ctx.expect(kept.stat().st_mtime_ns == written, "nothing changes, nothing is written")
    app.mark()
    app.command("location " + place)
    ctx.expect(app.wait_line("location.lasting ENTER changed note=second") is not None,
               f"the extras of the last getBroadcast: {app.lines()}")
    app.command("wait 1000")
    ctx.expect(not any("later" in each for each in app.lines()), f"the cancelled one stays gone: {app.lines()}")
    app.quit()


def registrations_need_the_permission(ctx):
    """What was kept sends nothing to an app without the permission its request needed, and does once it has it again."""
    place, away = "37.5665 126.9780", "35.1796,129.0756"
    slot = ["--no-network", "--data-slots", "gmsdenied"]
    app = ctx.launch([*slot, "--permissions", "grant", "--location", away])
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    for button, want in (("lasting geofence", "location.lasting added"), ("slow updates", "location.slow update"),
                         ("receiver activity", "activity.receiver sleep")):
        app.mark()
        tap(ctx, app, button)
        said(ctx, app, want)
    app.command("wait 1000")
    app.quit()

    app = ctx.launch([*slot, "--permissions", "deny", "--location", away, "--no-activity"], fresh=False)
    app.mark()
    for command in ("location " + place, "gms activity RUNNING", "gms sleep classify 80"):
        app.command(command)
    app.command("wait 3000")
    ctx.expect(not app.lines(), f"no event without the permissions: {app.lines()}")
    ctx.expect(logged(app, "held back until the app has"), "and apksim says why")
    ctx.expect(app.command("gms sleep") == "sleep 1 requests", "the registrations are still there")
    for name in ("ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION", "ACTIVITY_RECOGNITION"):
        app.command("permission grant " + name)
    app.mark()
    app.command("location 37.5666 126.9781")
    app.command("gms sleep classify 80")
    for want in ("location.lasting ENTER lasting", "sleep.slow event"):
        said(ctx, app, want, 10)
    app.quit()


def activity_updates_keep_their_time(ctx):
    """An activity request's next update is when it was due, not at once, when more than a period has gone by."""
    slot = [*OPTIONS, "--data-slots", "gmsperiod"]
    app = ctx.launch(slot)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    app.mark()
    tap(ctx, app, "receiver activity")
    said(ctx, app, "activity.slow update")  # the one at once
    kept = gms_folder(app) / "registrations"
    app.command("wait 1000")
    app.quit()
    written = int(kept.read_text().splitlines()[2])

    # A period and a half later on the app's clock: the next one is half a minute off.
    app = ctx.launch([*slot, "--no-activity", "--clock", str(written + 90_000)], fresh=False)
    app.command("wait 3000")
    ctx.expect("activity.slow update" not in app.lines(), f"none at once: {app.lines()}")
    ctx.expect(app.command("gms activity").endswith("1 update requests, 1 transition requests"), app.command("gms activity"))
    app.quit()


def unreadable_registrations(ctx):
    """A damaged file, and geofences that expired meanwhile."""
    slot = [*OPTIONS, "--data-slots", "gmsdamaged"]
    app = ctx.launch(slot)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    kept = gms_folder(app) / "registrations"
    app.quit()
    kept.parent.mkdir(parents=True, exist_ok=True)
    kept.write_text("garbage\n")
    app = ctx.launch([*slot, "--no-activity"], fresh=False)
    ctx.expect(logged(app, "gms: state: registrations not restored: the file is damaged"), "said as damage")
    app.quit()


def mock_location_app(ctx):
    """`gms location mock-app none`: mock mode asks for the app to be the developer options' mock location app, as a
    device does; kept in the data slot."""
    slot = [*OPTIONS, "--data-slots", "gmsmockapp", "--location", "51.5007,-0.1246"]
    app = ctx.launch(slot)
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    ctx.expect(app.command("gms location mock-app none") == "ok", "gms location mock-app none")
    app.mark()
    tap(ctx, app, "mock")
    got = app.wait_line("location.mock ") or ""
    ctx.expect(got.startswith("location.mock failure java.lang.SecurityException") and got.endswith(
        "Caller must be selected as the mock location app in developer settings."), f"a device's refusal: {got!r}")
    ctx.expect(app.command("gms location").endswith("; mock location app none"), app.command("gms location"))
    ctx.expect(app.command("gms location mock-app nobody").startswith("error:"), "an unknown value is refused")
    app.quit()

    app = ctx.launch(slot, fresh=False)
    ctx.expect(app.command("gms location").endswith("; mock location app none"), "kept in the data slot")
    app.open("gmsfixture://location")
    line(ctx, app, "location.update 2 ")
    app.command("gms location mock-app selected")
    app.mark()
    tap(ctx, app, "mock")
    said(ctx, app, "location.mocked ok lat=48.858400 lng=2.294500 provider=mock mock=true")
    app.quit()


def routes_set_the_activity(ctx):
    """`gms activity routes on`: the built-in location routes are recognised as running, cycling and driving."""
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://location")
    line(ctx, app, "location.updates requested")
    app.mark()
    tap(ctx, app, "activity updates")
    said(ctx, app, "activity.updates requested")
    with tempfile.TemporaryDirectory() as folder:
        gpx = Path(folder) / "walk.gpx"
        gpx.write_text('<gpx><trk><trkseg><trkpt lat="51.5007" lon="-0.1246"></trkpt>'
                       '<trkpt lat="51.5017" lon="-0.1246"></trkpt></trkseg></trk></gpx>')
        app.command("location run")
        answer = app.command(f"location gpx {gpx}")
        ctx.expect(answer.startswith("moving: "), "the GPX route started: " + answer)
        app.command("gms activity routes on")
        ctx.expect(app.command("gms activity").startswith("activity STILL 100;"),
                   "a GPX route ends what was remembered of the built-in one: " + app.command("gms activity"))
        app.command("gms activity routes off")
    app.mark()
    app.command("location run")
    app.command("wait 1500")
    ctx.expect("activity.update RUNNING 100" not in app.lines(), "off: a route leaves the activity alone")
    app.mark()
    ctx.expect(app.command("gms activity routes on") == "ok", "gms activity routes on")
    said(ctx, app, "activity.update RUNNING 100")  # the route it is on already
    for route, activity_ in (("bike", "ON_BICYCLE"), ("drive", "IN_VEHICLE"), ("51.5007 -0.1246", "STILL"),
                             ("run", "RUNNING"), ("none", "STILL")):
        app.mark()
        app.command("location " + route)
        said(ctx, app, f"activity.update {activity_} 100")
    answer = app.command("gms activity")
    ctx.expect(answer.startswith("activity STILL 100; ") and answer.endswith("; routes set the activity"), answer)
    app.command("gms activity WALKING")
    app.command("location 51.5007 -0.1246")  # no route was on: what was said stays
    ctx.expect(app.command("gms activity").startswith("activity WALKING 100;"), app.command("gms activity"))
    app.quit()


def run(ctx):
    if ctx.mode != "sim":
        return
    known_fix(ctx)
    no_fix_then_changes(ctx)
    screen_closed(ctx)
    denied(ctx)
    other_forms(ctx)
    pending_intent_in_background(ctx)
    geofences(ctx)
    activity(ctx)
    mock_mode(ctx)
    mock_location_app(ctx)
    routes_set_the_activity(ctx)
    coarse(ctx)
    lasting_geofence(ctx)
    registrations_outlive_the_process(ctx)
    kept_as_the_app_left_them(ctx)
    registrations_need_the_permission(ctx)
    activity_updates_keep_their_time(ctx)
    unreadable_registrations(ctx)
    sleep_events(ctx)
    orientation(ctx)
    switched_off(ctx)
    settings_dialog(ctx)
    accuracy(ctx)
    geofences_unavailable(ctx)
    fence_reports(ctx)
    framework_coarse(ctx)
    old_libraries(ctx)
    # A test run boots its own JVM either way; the test APK is built against the debug app.
    if ctx.cold and not ctx.apk.name.endswith("-release.apk"):
        two_tests(ctx)
