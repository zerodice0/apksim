"""Location (gms/location, docs/internals/play-services.md "Location") on the fixture's location screen: a known fix, no
fix and then fixes set by `location`, the settings check, a denied permission, and that nothing stays subscribed after
removeLocationUpdates or a screen that closed. With the switch off, availability.py's baseline covers the screen."""
import time

OPTIONS = ["--no-network", "--permissions", "grant"]
STOPPED = "gms: location: framework updates stopped"


def fix(lat, lng):
    return f"ok lat={lat:.6f} lng={lng:.6f} provider=fused"


def line(ctx, app, want, timeout=30):
    """Expects the fixture line `want`, the first of its item since the last open()."""
    item = " ".join(want.split()[:2 if want.startswith("location.update ") else 1]) + " "
    got = app.wait_line(item, timeout)
    ctx.expect(got is not None and got.startswith(want), f"{want!r}: {got!r}")


def settings_satisfied(ctx, app):
    app.mark()
    answer = app.command("tap-text check settings")
    ctx.expect(not answer.startswith("not found"), "tapped check settings")
    line(ctx, app, "location.settings ok location=true network=true")


def logged(app, text, since=0, timeout=30):
    """Whether a line with `text` is in the output from line `since` on, waiting for it."""
    end = time.time() + timeout
    while not any(text in each for each in app.output[since:]):
        if time.time() > end:
            return False
        time.sleep(0.1)
    return True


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


def run(ctx):
    if ctx.mode != "sim":
        return
    known_fix(ctx)
    no_fix_then_changes(ctx)
    screen_closed(ctx)
    denied(ctx)
