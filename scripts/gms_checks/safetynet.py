"""SafetyNet on the fixture's safetynet screen: attest and reCAPTCHA fail as after Google turned them down, Verify Apps
answers as a device with it on (and as `gms safetynet` sets it), Safe Browsing's lookup fails for a missing key, for a
missing initSafeBrowsing and else as unavailable; with the
simulation off, every call fails without Play services and no dev.apksim.gms class loads."""
import re

from gms_checks.integrity import command, press

API = "failure com.google.android.gms.common.api.ApiException code="
# Button, the line's item, and what it logs with the simulation on, pressed in this order.
CALLS = [
    ("Attest", "safetynet.attest", API + "7:"),
    ("Recaptcha", "safetynet.recaptcha", API + "7:"),
    ("Verify apps", "safetynet.verifyapps", "ok enabled=true"),
    ("Enable verify", "safetynet.enable", "ok enabled=true"),
    ("Harmful apps", "safetynet.harmful", "ok scanned=true hours=-1 apps=[]"),
    ("Lookup URI", "safetynet.browsing.lookup", API + "12009:"),  # before initSafeBrowsing
    ("Browsing init", "safetynet.browsing.init", "ok"),
    ("Lookup URI", "safetynet.browsing.lookup", API + "12002:"),
    ("Lookup no key", "safetynet.browsing.nokey", API + "12001:"),
]
# The last button. The library (18.1.0) never completes shutdownSafeBrowsing's Task once the call is sent, on a device
# either; without Play services it fails like the rest.
STOP = ("Browsing stop", "safetynet.browsing.stop")


def open_screen(ctx, options):
    app = ctx.launch(options)
    app.open("gmsfixture://safetynet")
    app.command("wait 1000")
    return app


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


def off(ctx):
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = open_screen(ctx, ["--no-network", *extra])
    for button, item in [(button, item) for button, item, _ in CALLS] + [STOP]:
        press(ctx, app, button, item, API + "17:")
    command(ctx, app, "gms safetynet", "error: Play services simulation is off")
    if ctx.cold:
        loaded = [line for line in app.output if re.search(r"\] dev\.apksim\.gms\.", line)]
        ctx.expect(not loaded, "no dev.apksim.gms class loaded " + "".join("\n       " + line for line in loaded[:5]))


def sim(ctx):
    app = open_screen(ctx, ["--no-network"])
    for button, item, want in CALLS:
        line = press(ctx, app, button, item)
        ctx.expect(line is not None and line.startswith(f"{item} {want}"), f"{button}: {want}")
    answer = app.command("tap-text " + STOP[0])
    ctx.expect(not answer.startswith("not found"), "tapped " + STOP[0])
    app.command("wait 1000")
    answer = app.command("gms safetynet")
    ctx.expect("verify apps on; harmful apps: none; last request: shutdownSafeBrowsing -> ok" in answer,
               "`gms safetynet` shows the shutdown: " + answer)
    press(ctx, app, "Lookup URI", "safetynet.browsing.lookup", API + "12009:")  # the session is shut down
    answer = app.command("gms")
    ctx.expect("safetynet x" in answer and "unknown codes: none" in answer, "`gms` lists the service: " + answer)

    command(ctx, app, "gms safetynet harmful add com.example.bad 11")
    press(ctx, app, "Harmful apps", "safetynet.harmful", "ok scanned=true hours=0 apps=[com.example.bad:11:32]")
    command(ctx, app, "gms safetynet harmful clear")
    press(ctx, app, "Harmful apps", "safetynet.harmful", "apps=[]")
    command(ctx, app, "gms safetynet harmful add com.example.bad 22", "error: usage")

    command(ctx, app, "gms safetynet verifyapps off")
    press(ctx, app, "Verify apps", "safetynet.verifyapps", "ok enabled=false")
    press(ctx, app, "Enable verify", "safetynet.enable", "ok enabled=false")
    press(ctx, app, "Harmful apps", "safetynet.harmful", API + "12005:")
    answer = app.command("gms safetynet")
    ctx.expect("verify apps off" in answer and "last request: listHarmfulApps -> error 12005" in answer,
               "`gms safetynet` shows the request: " + answer)
