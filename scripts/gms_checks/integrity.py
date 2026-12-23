"""Play Integrity on the fixture's integrity screen: the test tokens of classic and standard requests (their format, the
nonce and request hash, the verdict `gms integrity` sets), its errors and the request checks, and a dialog; with the
simulation off, no service and no dev.apksim.gms class."""
import base64
import json
import re

PREFIX = "apksim-test."
NONCE = base64.urlsafe_b64encode(b"gms-fixture-integrity-nonce").decode()  # as IntegrityScreen encodes it
HASH = "gms-fixture-request-hash"
PACKAGE = "dev.apksim.gmsfixture"


def press(ctx, app, button, item, *wants):
    """Presses button, checks that the line item logs contains each of wants, and returns the line."""
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    line = app.wait_line(item + " ")
    ctx.expect(line is not None and all(want in line for want in wants), f"{button}: {line}")
    return line


def command(ctx, app, line, want="ok"):
    answer = app.command(line)
    ctx.expect(answer.startswith(want), f"{line}: {answer}")


def token(ctx, app, button, item):
    """Presses button and returns the logged test token's payload ({} if there is none)."""
    line = press(ctx, app, button, item, "ok token=" + PREFIX)
    if line is None or "token=" + PREFIX not in line:
        return {}
    body = line.split("token=" + PREFIX, 1)[1]
    ctx.expect(re.fullmatch(r"[A-Za-z0-9_-]+", body) is not None, "the rest of the token is base64url")
    return json.loads(base64.urlsafe_b64decode(body + "=" * (-len(body) % 4)))


def verdicts(ctx, payload, device, recognition, licensing):
    got = (payload.get("deviceIntegrity"), payload.get("appIntegrity"), payload.get("accountDetails"))
    app = {"appRecognitionVerdict": recognition}
    if recognition != "UNEVALUATED":
        app["packageName"] = PACKAGE
    # A device that meets no label has no deviceRecognitionVerdict at all.
    want = ({"deviceRecognitionVerdict": device} if device else {}, app, {"appLicensingVerdict": licensing})
    ctx.expect(got == want, f"the token's verdicts are {want}: {got}")


def request(ctx, payload, key, value):
    details = dict(payload.get("requestDetails", {}))
    millis = details.pop("timestampMillis", "")
    ctx.expect(details == {"requestPackageName": PACKAGE, key: value} and millis.isdigit(),
               f"the token names the request's {key}: {payload.get('requestDetails')}")


def open_screen(ctx, options):
    app = ctx.launch(options)
    app.open("gmsfixture://integrity")
    app.command("wait 1000")
    return app


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


def off(ctx):
    """No Play Store: both libraries answer PLAY_STORE_NOT_FOUND."""
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = open_screen(ctx, ["--no-network", *extra])
    press(ctx, app, "Classic token", "integrity.classic", "failure ", " code=-2:")
    press(ctx, app, "Prepare", "integrity.prepare", "failure ", " code=-2:")
    command(ctx, app, "gms integrity", "error: Play services simulation is off")
    if ctx.cold:
        loaded = [line for line in app.output if re.search(r"\] dev\.apksim\.gms\.", line)]
        ctx.expect(not loaded, "no dev.apksim.gms class loaded " + "".join("\n       " + line for line in loaded[:5]))


def sim(ctx):
    app = open_screen(ctx, ["--no-network"])
    payload = token(ctx, app, "Classic token", "integrity.classic")
    request(ctx, payload, "nonce", NONCE)
    verdicts(ctx, payload, ["MEETS_DEVICE_INTEGRITY"], "PLAY_RECOGNIZED", "LICENSED")
    answer = app.command("gms integrity")
    ctx.expect(answer.startswith("simulated Play Integrity")
               and f"classic nonce={NONCE} cloudProjectNumber=123456789012 -> ok" in answer,
               "`gms integrity` shows the request: " + answer)
    press(ctx, app, "Dialog", "integrity.dialog", "ok code=0")
    press(ctx, app, "Short nonce", "integrity.short", "failure ", " code=-10:")

    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    payload = token(ctx, app, "Standard token", "integrity.request")
    request(ctx, payload, "requestHash", HASH)
    verdicts(ctx, payload, ["MEETS_DEVICE_INTEGRITY"], "PLAY_RECOGNIZED", "LICENSED")
    press(ctx, app, "Long hash", "integrity.long", "failure ", " code=-17:")
    answer = app.command("gms")
    ctx.expect("integrity x" in answer and "integrity-standard x" in answer and "unknown codes: none" in answer,
               "`gms` lists both services: " + answer)

    command(ctx, app, "gms integrity verdict device=none app=UNEVALUATED licensing=UNLICENSED")
    payload = token(ctx, app, "Classic token", "integrity.classic")
    verdicts(ctx, payload, [], "UNEVALUATED", "UNLICENSED")
    command(ctx, app, "gms integrity verdict device=MEETS_BASIC_INTEGRITY app=UNRECOGNIZED_VERSION")
    payload = token(ctx, app, "Standard token", "integrity.request")  # the prepared provider again
    verdicts(ctx, payload, ["MEETS_BASIC_INTEGRITY"], "UNRECOGNIZED_VERSION", "UNLICENSED")
    command(ctx, app, "gms integrity verdict device=MEETS_STRONG", "error: usage")

    # `next` answers one request each, whichever comes first.
    for button, item, code in (("Classic token", "integrity.classic", -3), ("Prepare", "integrity.prepare", -8),
                               ("Standard token", "integrity.request", -19)):
        command(ctx, app, f"gms integrity next error {code}")
        press(ctx, app, button, item, "failure ", f" code={code}:")
        press(ctx, app, button, item, item + " ok")
