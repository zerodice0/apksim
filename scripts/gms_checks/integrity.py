"""Play Integrity on the fixture's integrity screen: the test tokens of classic and standard requests (their format, the
nonce and request hash, the running APK's package, version code and certificate), its errors and the request checks,
the verdicts `gms integrity` sets and the optional ones it opts in to, the remediation dialogs and what a successful one
changes, the standard providers' expiry, and a dialog in a test run; with the simulation off, no service and no
dev.apksim.gms class."""
import base64
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
PREFIX = "apksim-test."
NONCE = base64.urlsafe_b64encode(b"gms-fixture-integrity-nonce").decode()  # as IntegrityScreen encodes it
HASH = "gms-fixture-request-hash"
PACKAGE = "dev.apksim.gmsfixture"
DIALOG_TITLE = "Google Play (apksim stand-in)"
TESTS = "dev.apksim.gmsfixture.IntegrityTest"
BASIC, DEVICE, STRONG, VIRTUAL = (f"MEETS_{name}_INTEGRITY" for name in ("BASIC", "DEVICE", "STRONG", "VIRTUAL"))


def signer_digests(apk):
    """The SHA-256 (base64url, no padding) of each signer's certificate in the APK's v3 or v2 signing block."""
    data = Path(apk).read_bytes()
    end = data.rfind(b"PK\x05\x06")
    directory = struct.unpack_from("<I", data, end + 16)[0]
    assert data[directory - 16:directory] == b"APK Sig Block 42", "no APK signing block"
    size = struct.unpack_from("<Q", data, directory - 24)[0]
    at = directory - size  # past the block's leading size
    blocks = {}
    while at < directory - 24:
        length, key = struct.unpack_from("<QI", data, at)
        blocks[key] = data[at + 12:at + 8 + length]
        at += 8 + length

    def parts(buffer):
        offset = 0
        while offset < len(buffer):
            length = struct.unpack_from("<I", buffer, offset)[0]
            yield buffer[offset + 4:offset + 4 + length]
            offset += 4 + length

    signers = next(parts(blocks.get(0xf05368c0) or blocks[0x7109871a]))
    digests = []
    for signer in parts(signers):
        signed_data = next(parts(signer))
        certificates = list(parts(signed_data))[1]
        digest = hashlib.sha256(next(parts(certificates))).digest()
        digests.append(base64.urlsafe_b64encode(digest).decode().rstrip("="))
    return digests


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
    return answer


def token(ctx, app, button, item):
    """Presses button and returns the logged test token's payload ({} if there is none)."""
    line = press(ctx, app, button, item, "ok token=" + PREFIX)
    if line is None or "token=" + PREFIX not in line:
        return {}
    body = line.split("token=" + PREFIX, 1)[1]
    ctx.expect(re.fullmatch(r"[A-Za-z0-9_-]+", body) is not None, "the rest of the token is base64url")
    return json.loads(base64.urlsafe_b64decode(body + "=" * (-len(body) % 4)))


def verdicts(ctx, payload, device=(DEVICE,), app="PLAY_RECOGNIZED", licensing="LICENSED", optional=None,
             environment=None, activity=None, testing=False):
    """The payload beside its requestDetails: optional = deviceIntegrity's opted-in fields, activity = the account
    activity level, testing = testingDetails is there."""
    integrity = {"appRecognitionVerdict": app}
    if app != "UNEVALUATED":  # the running APK's, recognized or not
        integrity.update(packageName=PACKAGE, versionCode="1", certificateSha256Digest=ctx.digests)
    account = {"appLicensingVerdict": licensing}
    if activity:
        account["accountActivity"] = {"activityLevel": activity}
    # A device that meets no label has no deviceRecognitionVerdict at all.
    want = {"appIntegrity": integrity,
            "deviceIntegrity": {**({"deviceRecognitionVerdict": list(device)} if device else {}), **(optional or {})},
            "accountDetails": account}
    if environment is not None:
        want["environmentDetails"] = environment
    if testing:
        want["testingDetails"] = {"isTestingResponse": True}
    got = {key: value for key, value in payload.items() if key != "requestDetails"}
    ctx.expect(got == want, f"the token's verdicts are {want}: {got}")


def request(ctx, payload, key, value):
    details = dict(payload.get("requestDetails", {}))
    millis = details.pop("timestampMillis", "")
    ctx.expect(details == {"requestPackageName": PACKAGE, key: value} and millis.isdigit(),
               f"the token names the request's {key}: {payload.get('requestDetails')}")


def classic(ctx, app):
    return token(ctx, app, "Classic token", "integrity.classic")


def standard(ctx, app):
    return token(ctx, app, "Standard token", "integrity.request")


def shown(ctx, app, button, name):
    """Presses a dialog button and waits for the stand-in dialog of type name."""
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    end = time.time() + 30
    nodes = app.command("nodes")
    while DIALOG_TITLE not in nodes and time.time() < end:
        time.sleep(0.1)
        nodes = app.command("nodes")
    ctx.expect(DIALOG_TITLE in nodes and name + "\\n" in nodes, f"{button} shows the {name} dialog: {nodes[:300]}")


def answer_dialog(ctx, app, choice, code):
    command(ctx, app, "tap-text " + choice, "tapped")
    line = app.wait_line("integrity.dialog ")
    ctx.expect(line == f"integrity.dialog ok code={code}", f"{choice}: {line}")


def open_screen(ctx, options):
    app = ctx.launch(options)
    app.open("gmsfixture://integrity")
    app.command("wait 1000")
    return app


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        ctx.digests = signer_digests(ctx.apk)
        sim(ctx)
        if ctx.cold and ctx.apk.parent.name == "debug":  # the test APK is built against the debug app
            test_run(ctx)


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
    requests(ctx, app)
    optional(ctx, app)
    rules(ctx, app)
    dialogs(ctx, app)
    errors(ctx, app)
    expiry(ctx, app)


def requests(ctx, app):
    payload = classic(ctx, app)
    request(ctx, payload, "nonce", NONCE)
    verdicts(ctx, payload)
    answer = app.command("gms integrity")
    ctx.expect(answer.startswith("simulated Play Integrity") and "; optin: none; " in answer
               and f"classic nonce={NONCE} cloudProjectNumber=123456789012 -> ok" in answer,
               "`gms integrity` shows the request: " + answer)
    press(ctx, app, "Short nonce", "integrity.short", "failure ", " code=-10:")
    request(ctx, token(ctx, app, "Max nonce", "integrity.maxnonce"), "nonce",  # 500 bytes, the longest
            base64.urlsafe_b64encode(b"n" * 500).decode())
    press(ctx, app, "Long nonce", "integrity.nonce", "failure ", " code=-11:")

    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    payload = standard(ctx, app)
    request(ctx, payload, "requestHash", HASH)
    verdicts(ctx, payload)
    request(ctx, token(ctx, app, "Max hash", "integrity.maxhash"), "requestHash", "x" * 500)
    press(ctx, app, "Long hash", "integrity.long", "failure ", " code=-17:")
    answer = app.command("gms")
    ctx.expect("integrity x" in answer and "integrity-standard x" in answer and "unknown codes: none" in answer,
               "`gms` lists both services: " + answer)

    command(ctx, app, "gms integrity verdict device=none app=UNEVALUATED licensing=UNLICENSED")
    verdicts(ctx, classic(ctx, app), device=(), app="UNEVALUATED", licensing="UNLICENSED")
    command(ctx, app, f"gms integrity verdict device={VIRTUAL},{DEVICE} app=UNRECOGNIZED_VERSION")
    verdicts(ctx, standard(ctx, app), device=(DEVICE, VIRTUAL), app="UNRECOGNIZED_VERSION",  # the same provider
             licensing="UNLICENSED")
    command(ctx, app, "gms integrity verdict device=MEETS_STRONG", "error: usage")
    command(ctx, app, f"gms integrity verdict app=PLAY_RECOGNIZED recall=12", "error: usage")
    command(ctx, app, f"gms integrity verdict device={DEVICE} app=PLAY_RECOGNIZED licensing=LICENSED")
    verdicts(ctx, classic(ctx, app))  # a refused command changed nothing

    # `restart` keeps what was set, for a request an activity makes as it starts.
    command(ctx, app, "gms integrity verdict licensing=UNLICENSED")
    command(ctx, app, "restart")
    app.open("gmsfixture://integrity")
    app.command("wait 1000")
    verdicts(ctx, classic(ctx, app), licensing="UNLICENSED")
    command(ctx, app, "gms integrity verdict licensing=LICENSED")
    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")  # the new screen's provider


def optional(ctx, app):
    """The optional verdicts, each only in tokens once opted in."""
    values = (f"device={STRONG},{BASIC},{DEVICE} sdk=33 recent=LEVEL_3 recall=101 "
              "access=UNKNOWN_CAPTURING,KNOWN_INSTALLED protect=MEDIUM_RISK "
              "location=HIGH_RISK_NETWORK,MEDIUM_RISK_DEVICE account=UNUSUAL")
    answer = command(ctx, app, "gms integrity verdict " + values)
    ctx.expect("not opted in, so not in tokens: access,account,attributes,labels,location,protect,recall,recent"
               in answer, "the answer names what is not opted in: " + answer)
    verdicts(ctx, classic(ctx, app))  # BASIC and STRONG are optional labels, too

    command(ctx, app, "gms integrity optin all=on",
            "ok: optin access,account,attributes,labels,location,protect,recall,recent,testing")
    month = int(time.strftime("%Y%m", time.gmtime()))
    attributes = {"deviceAttributes": {"sdkVersion": 33}, "recentDeviceActivity": {"deviceActivityLevel": "LEVEL_3"},
                  "deviceRecall": {"values": {"bitFirst": True, "bitSecond": False, "bitThird": True},
                                   "writeDates": {"yyyymmFirst": month, "yyyymmThird": month}}}
    environment = {"appAccessRiskVerdict": {"appsDetected": ["KNOWN_INSTALLED", "UNKNOWN_CAPTURING"]},
                   "playProtectVerdict": "MEDIUM_RISK",
                   "locationSpoofingRiskVerdict": ["MEDIUM_RISK_DEVICE", "HIGH_RISK_NETWORK"]}
    verdicts(ctx, classic(ctx, app), device=(BASIC, DEVICE, STRONG), optional=attributes, environment=environment,
             activity="UNUSUAL", testing=True)
    # A standard request may opt out of app access risk, which is then unevaluated.
    verdicts(ctx, token(ctx, app, "Opt-out token", "integrity.optout"), device=(BASIC, DEVICE, STRONG),
             optional=attributes, environment={**environment, "appAccessRiskVerdict": {}}, activity="UNUSUAL",
             testing=True)

    command(ctx, app, "gms integrity verdict device=none app=UNEVALUATED sdk=none recent=UNEVALUATED recall=none "
                      "access=none protect=UNEVALUATED location=none account=UNEVALUATED")
    verdicts(ctx, classic(ctx, app), device=(), app="UNEVALUATED",
             optional={"deviceAttributes": {}, "recentDeviceActivity": {"deviceActivityLevel": "UNEVALUATED"},
                       "deviceRecall": {"values": {}, "writeDates": {}}},
             environment={"appAccessRiskVerdict": {}, "playProtectVerdict": "UNEVALUATED"}, activity="UNEVALUATED",
             testing=True)
    command(ctx, app, "gms integrity verdict sdk=current app=PLAY_RECOGNIZED")
    payload = classic(ctx, app)
    sdk = payload.get("deviceIntegrity", {}).get("deviceAttributes", {}).get("sdkVersion")
    ctx.expect(isinstance(sdk, int) and sdk >= 26, f"sdk=current is the running SDK: {sdk}")

    command(ctx, app, "gms integrity optin attributes=off recent=off recall=off protect=off location=off account=off "
                      "testing=off", "ok: optin access,labels")
    verdicts(ctx, classic(ctx, app), device=(), environment={"appAccessRiskVerdict": {}})
    command(ctx, app, "gms integrity optin all=off", "ok: optin none")
    command(ctx, app, "gms integrity optin everything=on", "error: usage")
    command(ctx, app, f"gms integrity verdict device={DEVICE} protect=NO_ISSUES access=KNOWN_INSTALLED")
    verdicts(ctx, classic(ctx, app))


def rules(ctx, app):
    """The rules Google documents between the verdicts, for Android 13 and higher and below."""
    command(ctx, app, "gms integrity optin labels=on")
    for settings, device, licensing in (
            (f"device={STRONG} sdk=33", (DEVICE, STRONG), "LICENSED"),  # STRONG requires DEVICE
            ("licensing=UNLICENSED", (DEVICE,), "UNLICENSED"),  # no STRONG for an unlicensed app
            (f"device={BASIC}", (), "UNLICENSED"),  # nor BASIC: no label remains
            (f"device={BASIC},{STRONG} sdk=32", (BASIC, STRONG), "UNLICENSED")):  # neither rule below Android 13
        command(ctx, app, "gms integrity verdict " + settings)
        verdicts(ctx, classic(ctx, app), device=device, licensing=licensing)
    command(ctx, app, f"gms integrity verdict device={DEVICE} sdk=current licensing=LICENSED")
    command(ctx, app, "gms integrity optin all=off")


def dialogs(ctx, app):
    command(ctx, app, "gms integrity verdict device=none app=UNRECOGNIZED_VERSION licensing=UNLICENSED")
    classic(ctx, app)
    shown(ctx, app, "Licensed dialog", "GET_LICENSED")
    answer_dialog(ctx, app, "Cancel", 2)
    press(ctx, app, "Licensed dialog", "integrity.dialog", "ok code=0")  # the library asks once per token
    verdicts(ctx, classic(ctx, app), device=(), app="UNRECOGNIZED_VERSION", licensing="UNLICENSED")

    shown(ctx, app, "Licensed dialog", "GET_LICENSED")
    answer_dialog(ctx, app, "Get license", 3)
    verdicts(ctx, classic(ctx, app), device=())  # licensed and recognized; the device as it was

    shown(ctx, app, "Integrity dialog", "GET_INTEGRITY")
    answer_dialog(ctx, app, "Fail", 1)
    verdicts(ctx, classic(ctx, app), device=())
    shown(ctx, app, "Integrity dialog", "GET_INTEGRITY")
    answer_dialog(ctx, app, "Fix", 3)
    verdicts(ctx, classic(ctx, app))  # DEVICE alone: the guide names no BASIC

    # A dialog outlives its activity, which a rotation recreates. The back key then cancels it.
    shown(ctx, app, "Integrity dialog", "GET_INTEGRITY")
    command(ctx, app, "rotate left")
    app.command("wait 1000")
    nodes = app.command("nodes")
    ctx.expect(DIALOG_TITLE in nodes, "the dialog is up again after a rotation: " + nodes[:300])
    command(ctx, app, "back")
    line = app.wait_line("integrity.dialog ")
    ctx.expect(line == "integrity.dialog ok code=2", f"back: {line}")
    command(ctx, app, "rotate portrait")
    app.open("gmsfixture://integrity")  # the recreated screen is the launch's menu
    app.command("wait 1000")
    # `restart` takes a dialog that is up with it; the next one is shown once.
    classic(ctx, app)
    shown(ctx, app, "Licensed dialog", "GET_LICENSED")
    command(ctx, app, "restart")
    app.open("gmsfixture://integrity")
    app.command("wait 1000")
    nodes = app.command("nodes")
    ctx.expect(DIALOG_TITLE not in nodes, "no dialog after a restart: " + nodes[:300])
    classic(ctx, app)
    shown(ctx, app, "Licensed dialog", "GET_LICENSED")
    ctx.expect(app.command("nodes").count(DIALOG_TITLE) == 1, "one dialog")
    answer_dialog(ctx, app, "Cancel", 2)
    # An unknown type is unavailable, preset or not.
    command(ctx, app, "gms integrity next dialog unavailable")
    classic(ctx, app)
    press(ctx, app, "Unknown dialog", "integrity.dialog", "ok code=0")
    classic(ctx, app)
    press(ctx, app, "Unknown dialog", "integrity.dialog", "ok code=0")

    command(ctx, app, "gms integrity optin access=on labels=on protect=on")
    command(ctx, app, "gms integrity verdict device=none licensing=UNLICENSED protect=HIGH_RISK "
                      "access=KNOWN_INSTALLED,KNOWN_CAPTURING,UNKNOWN_CONTROLLING")
    # `next dialog` answers one dialog, without showing it.
    for button, outcome, code in (("Licensed dialog", "unavailable", 0), ("Licensed dialog", "cancelled", 2),
                                  ("Licensed dialog", "failed", 1)):
        classic(ctx, app)
        command(ctx, app, "gms integrity next dialog " + outcome)
        press(ctx, app, button, "integrity.dialog", f"ok code={code}")
    for button, apps, device, licensing, protect in (
            ("Unknown access dialog", ["KNOWN_INSTALLED", "KNOWN_CAPTURING", "UNKNOWN_INSTALLED"], (), "UNLICENSED",
             "HIGH_RISK"),
            ("All access dialog", ["KNOWN_INSTALLED", "UNKNOWN_INSTALLED"], (), "UNLICENSED", "HIGH_RISK"),
            ("Strong dialog", ["KNOWN_INSTALLED", "UNKNOWN_INSTALLED"], (DEVICE, STRONG), "LICENSED", "NO_ISSUES")):
        classic(ctx, app)
        command(ctx, app, "gms integrity next dialog successful")
        press(ctx, app, button, "integrity.dialog", "ok code=3")
        verdicts(ctx, classic(ctx, app), device=device, licensing=licensing,
                 environment={"appAccessRiskVerdict": {"appsDetected": apps}, "playProtectVerdict": protect})
    answer = app.command("gms integrity")
    ctx.expect(f"verdict device={DEVICE},{STRONG} " in answer, "the verdict the dialogs left: " + answer)
    command(ctx, app, f"gms integrity verdict device={DEVICE} access=KNOWN_INSTALLED")
    command(ctx, app, "gms integrity optin all=off")

    # A standard provider keeps the verdicts it was prepared with; a classic request and a new provider have the new.
    command(ctx, app, "gms integrity verdict licensing=UNLICENSED")
    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    verdicts(ctx, standard(ctx, app), licensing="UNLICENSED")
    shown(ctx, app, "Standard dialog", "GET_LICENSED")  # IExpressIntegrityService's call 6
    answer_dialog(ctx, app, "Get license", 3)
    verdicts(ctx, standard(ctx, app), licensing="UNLICENSED")
    verdicts(ctx, classic(ctx, app))
    answer = app.command("gms")
    ctx.expect("unknown codes: none" in answer, "the standard service knows its dialog call: " + answer)
    verdicts(ctx, standard(ctx, app), licensing="UNLICENSED")
    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    verdicts(ctx, standard(ctx, app))
    # What a command sets reaches every provider.
    command(ctx, app, "gms integrity verdict licensing=UNLICENSED")
    verdicts(ctx, standard(ctx, app), licensing="UNLICENSED")
    command(ctx, app, "gms integrity verdict licensing=LICENSED")


def errors(ctx, app):
    # `next` answers one request each, whichever comes first.
    for button, item, code in (("Classic token", "integrity.classic", -3), ("Prepare", "integrity.prepare", -8),
                               ("Standard token", "integrity.request", -19)):
        command(ctx, app, f"gms integrity next error {code}")
        press(ctx, app, button, item, "failure ", f" code={code}:")
        press(ctx, app, button, item, item + " ok")

    # The errors Google's dialogs can fix are remediable, and only for those does the library ask.
    command(ctx, app, "gms integrity next error -3")
    press(ctx, app, "Classic token", "integrity.classic", " code=-3:", "remediable=true")
    shown(ctx, app, "Error dialog", "GET_INTEGRITY")
    nodes = app.command("nodes")
    ctx.expect("failed with error -3" in nodes, "the dialog names the error: " + nodes[:300])
    answer_dialog(ctx, app, "Fix", 3)
    classic(ctx, app)
    command(ctx, app, "gms integrity next error -15")
    press(ctx, app, "Standard token", "integrity.request", " code=-15:", "remediable=true")
    command(ctx, app, "gms integrity next dialog successful")
    press(ctx, app, "Standard error dialog", "integrity.dialog", "ok code=3")
    command(ctx, app, "gms integrity next error -8")
    press(ctx, app, "Classic token", "integrity.classic", " code=-8:", "remediable=false")
    press(ctx, app, "Error dialog", "integrity.dialog", "ok code=0")


def expiry(ctx, app):
    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    command(ctx, app, "gms integrity expire")
    press(ctx, app, "Standard token", "integrity.request", "failure ", " code=-19:", "remediable=false")
    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    standard(ctx, app)

    # A provider works for 24 hours of the app's clock.
    command(ctx, app, "clock 2031-01-01T00:00:00Z", "2031-01-01")
    press(ctx, app, "Prepare", "integrity.prepare", "integrity.prepare ok")
    command(ctx, app, "clock 2031-01-01T23:59:00Z", "2031-01-01")
    millis = standard(ctx, app).get("requestDetails", {}).get("timestampMillis", "0")
    ctx.expect(millis.startswith("19250"), "the token's time is the app's clock: " + millis)
    command(ctx, app, "clock 2031-01-02T00:00:01Z", "2031-01-02")
    press(ctx, app, "Standard token", "integrity.request", "failure ", " code=-19:")
    command(ctx, app, "clock real", "2")


def test_run(ctx):
    """--instrument starts Play Core's dialog wrapper too, and `apksim gms` answers its dialog; `expire` also ends a
    standard provider an earlier test prepared."""
    test_apk = ctx.apk.parents[1] / "androidTest/debug/gms-fixture-debug-androidTest.apk"
    if not ctx.expect(test_apk.is_file(), f"the test APK is built: {test_apk}"):
        return
    command = [str(ROOT / "apksim"), "--play-services", "sim", "--no-network", "--instrument", str(test_apk),
               "-e", "class", TESTS, str(ctx.apk)]
    out = subprocess.run(command, cwd=ROOT, stdin=subprocess.DEVNULL, capture_output=True, text=True, errors="replace",
                         timeout=300)
    text = out.stdout + out.stderr
    log = ROOT / "work/gms-check/integrity-instrument.log"
    log.write_text(text)
    ctx.expect(out.returncode == 0 and "OK (3 tests)" in text,
               f"a dialog's result reaches the test, and an earlier test's provider expires ({log})")
