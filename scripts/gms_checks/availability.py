"""The switch and the common base: the fixture's lines with the simulation off are those of a runtime without it
(baseline-off.txt), nothing of dev.apksim.gms loads or runs then, and with it on Play services is available until
`gms availability` says otherwise."""
from pathlib import Path
import re

BASELINE = Path(__file__).with_name("baseline-off.txt")
# No network: a fake Firebase project's token request would otherwise answer from Google's servers.
OPTIONS = ["--no-network", "--permissions", "grant"]
# Each screen: the lines it must log before the rest are read, and the buttons that start what needs a press.
SCREENS = [
    ("availability", ["availability "], []),
    ("location", ["location.permission ", "location.last ", "location.current ", "location.updates "], []),
    ("fcm", ["fcm.token "], []),
    # (Without Play services, androidx.credentials never answers the Credential Manager request.)
    ("signin", ["signin.legacy "], ["Credential Manager", "GoogleSignIn"]),
    ("billing", ["billing.connect "], []),
    ("adsid", ["adsid.info ", "adsid.androidx "], []),
    ("safetynet", ["safetynet.attest ", "safetynet.recaptcha ", "safetynet.verifyapps ", "safetynet.enable ",
                   "safetynet.harmful ", "safetynet.browsing.init ", "safetynet.browsing.lookup ",
                   "safetynet.browsing.stop "],
     ["Attest", "Recaptcha", "Verify apps", "Enable verify", "Harmful apps", "Browsing init", "Lookup URI",
      "Browsing stop"]),
]


def screen_lines(ctx, app, screen, wanted, buttons):
    app.open("gmsfixture://" + screen)
    app.command("wait 1000")
    for button in buttons:
        answer = app.command("tap-text " + button)
        ctx.expect(not answer.startswith("not found"), f"{screen}: tapped {button}")
        app.command("wait 1000")
    for prefix in wanted:
        ctx.expect(app.wait_line(prefix) is not None, f"{screen}: logged {prefix.strip()}")
    app.command("wait 1000")
    # Sorted: the order independent requests answer in is not part of the result.
    return sorted(f"{screen}: " + re.sub(r"@[0-9a-f]{4,}", "@X", line) for line in app.lines())


def all_lines(ctx, app):
    return [line for screen, wanted, buttons in SCREENS for line in screen_lines(ctx, app, screen, wanted, buttons)]


def record_baseline(ctx):
    lines = all_lines(ctx, ctx.launch(OPTIONS))
    if ctx.failures:
        raise SystemExit("gms-check: not recorded, see above")
    BASELINE.write_text("".join(line + "\n" for line in lines))
    print(f"recorded {len(lines)} lines in {BASELINE.name}")


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


def off(ctx):
    baseline = BASELINE.read_text().splitlines()
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = ctx.launch([*OPTIONS, *extra])
    lines = all_lines(ctx, app)
    ctx.expect(lines == baseline, "every screen logs what it did without the simulation"
               + "".join(f"\n       - {line}" for line in baseline if line not in lines)
               + "".join(f"\n       + {line}" for line in lines if line not in baseline))
    ctx.expect("apksim-gms-" not in app.threads(), "no apksim-gms- thread")
    answer = app.command("gms")
    ctx.expect(answer == "error: Play services simulation is off (--play-services sim)", "`gms` says it is off: " + answer)
    if ctx.cold:
        loaded = [line for line in app.output if re.search(r"\] dev\.apksim\.gms\.", line)]
        ctx.expect(any(" dev.apksim.GmsGate" in line for line in app.output), "-Xlog:class+load is on")
        ctx.expect(not loaded, "no dev.apksim.gms class loaded " + "".join("\n       " + line for line in loaded[:5]))
    else:
        standby_keeps_nothing(ctx)


def standby_keeps_nothing(ctx):
    """A standby's JVM serves both: the switch is read after the hand-off, whichever the last launch had."""
    for mode, want in (("sim", "availability code=0 "), ("off", "availability code=9 "), ("sim", "availability code=0 ")):
        app = ctx.launch(["--no-network"], mode=mode)
        app.open("gmsfixture://availability")
        line = app.wait_line("availability ")
        ctx.expect(line is not None and line.startswith(want), f"warm launch {mode} after the other: {line}")
        app.quit()


def signers(ctx, app):
    """The two packages' certificates read as a device's do: the old field gives the first, signingInfo the lineage,
    and neither is there unless its flag asks for it."""
    app.command("wait 1000")  # the availability line is logged before the buttons are laid out
    answer = app.command("tap-text signers")
    ctx.expect(not answer.startswith("not found"), f"availability: tapped signers: {answer}")
    for name, now, history in (("com.google.android.gms", "2169eddb", "38918a45,bd324242,2169eddb"),
                               ("com.android.vending", "bd324242", "38918a45,bd324242")):
        want = (f"availability.signers {name} signatures=38918a45 now={now} history={history} past=true has-first=true"
                " unasked=true,true,true,true")
        line = app.wait_line(f"availability.signers {name} ")
        ctx.expect(line == want, f"signers: {line}")


def resolutions(ctx, app):
    """What an app does about a resolvable error: each way ends with RESULT_CANCELED, as backing out of the page."""
    for button, then, how in (("update dialog", "Update", "dialog"), ("disabled intent", None, "intent"),
                              ("resolver", None, "resolver")):
        app.open("gmsfixture://availability")
        app.command("wait 1000")
        answer = app.command("tap-text " + button)
        ctx.expect(not answer.startswith("not found"), f"availability: tapped {button}: {answer}")
        if then:
            app.command("wait 1000")
            answer = app.command("tap-text " + then)
            ctx.expect(not answer.startswith("not found"), f"availability: tapped the dialog's {then}: {answer}")
        line = app.wait_line(f"availability.resolved {how} ")
        ctx.expect(line == f"availability.resolved {how} resultCode=0", f"the {how} comes back cancelled: {line}")


def tap(ctx, app, text):
    app.command("wait 1000")
    answer = app.command("tap-text " + text)
    ctx.expect(not answer.startswith("not found"), f"availability: tapped {text}: {answer}")


def expect_code(ctx, app, button, code):
    """Presses the fixture's button and checks the availability line it logs, or the one of opening the screen."""
    if button:
        app.mark()
        tap(ctx, app, button)
    else:
        app.open("gmsfixture://availability")
    line = app.wait_line("availability ")
    ctx.expect(line is not None and line.startswith(f"availability code={code} "), f"the library finds {code}: {line}")


def repairs(ctx, app):
    """`gms availability` leaves Play services missing, out of date, disabled or signed by another: the library answers
    that code, its dialog's button leads to the page that repairs it, and what was connected is disconnected."""
    for code, name, button in ((1, "SERVICE_MISSING", "Install"), (2, "SERVICE_VERSION_UPDATE_REQUIRED", "Update"),
                               (3, "SERVICE_DISABLED", "Enable")):
        answer = app.command(f"gms availability {code}")
        ctx.expect(answer == f"ok: availability: {code} {name}", f"availability {code}: {answer}")
        expect_code(ctx, app, None, code)
        tap(ctx, app, "fix dialog")
        tap(ctx, app, button)
        line = app.wait_line("availability.resolved dialog ")
        ctx.expect(line == "availability.resolved dialog resultCode=-1", f"{name}: the page repairs it: {line}")
        expect_code(ctx, app, "check", 0)
    app.command("gms availability 2")
    app.command("gms availability next cancel")
    expect_code(ctx, app, None, 2)
    tap(ctx, app, "fix dialog")
    tap(ctx, app, "Update")
    line = app.wait_line("availability.resolved dialog ")
    ctx.expect(line == "availability.resolved dialog resultCode=0", f"a cancelled page comes back so: {line}")
    expect_code(ctx, app, "check", 2)
    tap(ctx, app, "make available")
    tap(ctx, app, "Update")
    line = app.wait_line("availability.made ")
    ctx.expect(line == "availability.made ok", f"makeGooglePlayServicesAvailable succeeds: {line}")
    app.command("gms availability 9")
    expect_code(ctx, app, None, 9)
    app.command("gms availability ok")
    expect_code(ctx, app, "check", 0)


def sim(ctx):
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://availability")
    line = app.wait_line("availability ")
    ctx.expect(line is not None and line.startswith("availability code=0 "), f"Play services is available: {line}")
    signers(ctx, app)
    resolutions(ctx, app)
    ctx.expect("apksim-gms-" not in app.threads(), "no apksim-gms- thread while no API is used")
    repairs(ctx, app)  # before a client is connected: its own error dialog would cover the screen's buttons
    answer = app.command("gms")
    ctx.expect(answer.startswith("play services sim, fcm off"), "`gms` reports the simulation: " + answer)
    # A service this build does not implement is refused (the client sees API_UNAVAILABLE) and listed.
    app.open("gmsfixture://location")
    ctx.expect(app.wait_line("location.last ") is not None, "location answered")
    app.command("wait 1000")
    answer = app.command("gms")
    ctx.expect("location" in answer, "`gms` says what became of the location service: " + answer)
    app.mark()
    app.command("gms availability 3")
    ctx.expect(any("gms: location: disconnected: Play services changed" in line for line in app.output),
               "a connected client is disconnected when Play services is disabled")
    app.command("gms availability ok")
    ctx.expect(app.process.poll() is None, "the app is still running")
