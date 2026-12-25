"""FCM in the Play services simulation: --fcm off keeps what a device without it logs and starts nothing, --fcm local
(and `gms fcm mode local` in a session) gives a token made on this machine, the same again for the same install, and `push` reaches the
messaging service in the foreground and the background, with the priority it is given. A notification message is proxied
as Play services would (setNotificationDelegationEnabled, `push --proxy`), and the client libraries from before the
REGISTER binding (the fixture's legacyfcm module) get tokens and messages too. With --fcm local apksim also answers the
app's Firebase Installations requests where their server cannot be reached or refuses them, through a tunnel of the
app's own and in the beam sandbox too, unless an inspector rule answers them, and never otherwise. Nothing here reaches
Google (--no-network, and the server's answers come from one on the loopback); real FCM is
scripts/gms-fcm-real-check.py's."""
import base64
import contextlib
import gzip
import http.server
import json
import shutil
import ssl
import subprocess
import threading
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
# Slots of this check's own, so that the files it reads and removes are never another run's.
SLOT = ROOT / "work/cache/data/dev.apksim.gmsfixture/gmscheck-0"
OPTIONS = ["--no-network", "--permissions", "grant", "--data-slots", "gmscheck"]
TOKEN = SLOT / "files/fcm-token.txt"
# Where the client library keeps the token it was given: without it, it asks again.
CLIENT_CACHE = SLOT / "shared_prefs/com.google.android.gms.appid.xml"
STATE = SLOT.with_name(SLOT.name + ".device") / "gms"
# The fixture's line without the simulation, as availability.py recorded it.
NO_TOKEN = next(line.removeprefix("fcm: ") for line in Path(__file__).with_name("baseline-off.txt").read_text().splitlines()
                if line.startswith("fcm: fcm.token "))
FIS_HOST = "firebaseinstallations.googleapis.com"
FIS = f"https://{FIS_HOST}/v1/projects/gms-fixture-fake/installations"
HAR = ROOT / "work/gms-check/fcm-installations.har"
CERT, KEY = ROOT / "work/gms-check/fis-cert.pem", ROOT / "work/gms-check/fis-key.pem"


class FisServer(http.server.BaseHTTPRequestHandler):
    """A Firebase Installations server on the loopback: it refuses the project (`status` 400) or answers as Google's
    does (200)."""

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.headers.get("Content-Encoding") == "gzip":
            body = gzip.decompress(body)
        token = {"token": "fake-server-auth", "expiresIn": "604800s"}
        if self.path.endswith("/installations"):
            fid = json.loads(body)["fid"]
            token = {"name": self.path[len("/v1/"):] + "/" + fid, "fid": fid, "refreshToken": "fake-server-refresh",
                     "authToken": token}
        self.answer(token)

    def do_DELETE(self):
        self.answer({})

    def answer(self, value):
        self.server.requests += 1
        status = self.server.status
        if status != 200:
            value = {"error": {"code": status, "message": "API key not valid"}}
        body = json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


@contextlib.contextmanager
def fis_server(status):
    """A FisServer and the launch options that send the app's Installations requests to it, recording to HAR."""
    CERT.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(KEY), "-out", str(CERT),
                    "-days", "2", "-subj", "/CN=" + FIS_HOST, "-addext", "subjectAltName=DNS:" + FIS_HOST],
                   check=True, capture_output=True)
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FisServer)
    server.status, server.requests = status, 0
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(CERT, KEY)
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    HAR.unlink(missing_ok=True)
    try:
        yield server, ["--network-host", f"{FIS_HOST}=127.0.0.1:{server.server_address[1]}",
                       "--network-trust", str(CERT), "--network", "record", str(HAR)]
    finally:
        server.shutdown()
        server.server_close()


def exchanges(app):
    """The recording's Installations exchanges: those apksim answered, and all the others."""
    app.command("network save")
    entries = [e for e in json.loads(HAR.read_text())["log"]["entries"] if e["request"]["url"].startswith(FIS)]
    ours = [e for e in entries if any(h["name"] == "X-Apksim-Stand-In" for h in e["response"]["headers"])]
    return ours, [e for e in entries if e not in ours]


def token_line(app):
    """Opens the FCM screen and returns the line of the token it asks for itself. Its buttons can be pressed from then
    on: a press right after `open` may find the screen not laid out yet, and is lost."""
    app.open("gmsfixture://fcm")
    return app.wait_line("fcm.token ") or ""


def token(ctx, app, what):
    """The whole token of an `fcm.token ok` line (the fixture writes it to a file), or None."""
    line = token_line(app)
    if not ctx.expect(line.startswith("fcm.token ok "), f"{what}: {line}"):
        return None
    return TOKEN.read_text()


def pushed(ctx, app, data, what):
    app.mark()
    answer = app.command("push " + data)
    line = app.wait_line("fcm.message ")
    want = "data={" + ", ".join(sorted(data.split())) + "}"
    ctx.expect(line is not None and want in line, f"push in the {what} reaches the messaging service: {line or answer}")


def pressed(app, button, item):
    """The line `item` writes after `button` on the FCM screen, or else what the tap answered."""
    app.mark()
    answer = app.command("tap-text " + button)
    return app.wait_line(item + " ") or answer


def installation(ctx, app, what):
    """The installation ID and auth token's hash that apksim's stand-in for Firebase Installations gave, or Nones."""
    fid = pressed(app, "installation id", "fcm.fid")
    auth = pressed(app, "auth token", "fcm.fis")
    ok = ctx.expect(fid.startswith("fcm.fid ok "), f"{what}: {fid}")
    ok = ctx.expect(auth.startswith("fcm.fis ok prefix=apksim.auth. "), f"{what}: {auth}") and ok
    return (fid.split()[2], auth.rsplit("=", 1)[1]) if ok else (None, None)


def left_alone(ctx, what, options=()):
    """Without --fcm local, the server's refusal is what the app gets."""
    with fis_server(400) as (server, record):
        app = ctx.launch([*OPTIONS, *options, *record])
        token_line(app)
        auth = pressed(app, "auth token", "fcm.fis")
        ctx.expect(auth.startswith("fcm.fis failure "), f"{what}: the server's refusal reaches the app: {auth}")
        proxy = pressed(app, "fis through a proxy", "fcm.fis-proxy")
        ctx.expect(proxy.startswith("fcm.fis-proxy failure "), f"{what}: the app's own proxy is kept: {proxy}")
        tunnel = pressed(app, "fis through a tunnel", "fcm.fis-tunnel")
        ctx.expect(tunnel.startswith("fcm.fis-tunnel failure "), f"{what}: and so is its own tunnel: {tunnel}")
        ours, theirs = exchanges(app)
        ctx.expect(not ours and theirs and server.requests > 0,
                   f"{what}: nothing is answered by apksim ({len(ours)} of {len(ours) + len(theirs)})")
        app.quit()


def refused(ctx):
    """A server that refuses the project: apksim answers, and the recording has both. Replayed, the refusal is not."""
    with fis_server(400) as (server, record):
        app = ctx.launch([*OPTIONS, "--fcm", "local", *record])
        if token(ctx, app, "with a server that refuses the project") is None:
            return
        installation(ctx, app, "with a server that refuses the project")
        ours, theirs = exchanges(app)
        ctx.expect(server.requests > 0 and ours and len(ours) == len(theirs)
                   and all(e["response"]["status"] == 400 and e.get("_apksimSuperseded") for e in theirs),
                   f"the recording has each refused attempt and apksim's answer: {len(theirs)} and {len(ours)}")
        app.quit()

    # A new install, so another installation ID than the recording's: the recording has no answer for it.
    app = ctx.launch([*OPTIONS, "--fcm", "local", "--network", "replay", str(HAR)])
    token(ctx, app, "replaying, with a new install")
    installation(ctx, app, "replaying, with a new install")
    app.quit()


def answered(ctx):
    """A server that answers: its answers are the app's, and a replay gives them before apksim's."""
    with fis_server(200) as (server, record):
        app = ctx.launch([*OPTIONS, "--fcm", "local", *record])
        token_line(app)
        auth = pressed(app, "auth token", "fcm.fis")
        ctx.expect(auth.startswith("fcm.fis ok prefix=fake-server-"), "the server's own token: " + auth)
        refreshed = pressed(app, "refresh auth", "fcm.fis-refresh")
        ctx.expect(refreshed.startswith("fcm.fis-refresh ok prefix=fake-server-"), "and its refreshed one: " + refreshed)
        ours, theirs = exchanges(app)
        ctx.expect(not ours and theirs and server.requests > 0,
                   f"apksim answers none that the server does ({len(ours)} of {len(ours) + len(theirs)})")
        app.quit()

    app = ctx.launch([*OPTIONS, "--fcm", "local", "--network", "replay", str(HAR)], fresh=False)
    token_line(app)
    refreshed = pressed(app, "refresh auth", "fcm.fis-refresh")
    ctx.expect(refreshed.startswith("fcm.fis-refresh ok prefix=fake-server-"), "the recorded answer wins: " + refreshed)
    app.quit()


def rules(ctx):
    """An inspector rule that answers goes before apksim's stand-in, a patch rule does not change its answer, and
    `gms fcm mode off` ends it."""
    app = ctx.launch([*OPTIONS, "--fcm", "local", "--network-inspect"])
    if token(ctx, app, "with the network inspector") is None:
        return
    _, auth = installation(ctx, app, "with the network inspector")

    def rule(status, type_, body):
        app.command("network rule clear")
        added = app.command(f"network rule add POST *authTokens:generate {status} 0 {type_} "
                            + base64.b64encode(json.dumps(body).encode()).decode())
        ctx.expect(added.startswith("{"), f"a rule is added: {added}")
        return pressed(app, "refresh auth", "fcm.fis-refresh")

    patched = rule("patch", "-", {"token": "patched"})
    ctx.expect(auth is not None and patched.endswith(" hash=" + auth), "a patch rule leaves apksim's answer: " + patched)
    answered_by_rule = rule("200", "application/json", {"token": "rule-answer", "expiresIn": "3660s"})
    ctx.expect(answered_by_rule.startswith("fcm.fis-refresh ok prefix=rule-answer "),
               "an answering rule goes first: " + answered_by_rule)
    app.command("network rule clear")
    app.command("gms fcm mode off")
    gone = pressed(app, "refresh auth", "fcm.fis-refresh")
    ctx.expect(gone.startswith("fcm.fis-refresh failure "), "`gms fcm mode off`: no stand-in: " + gone)
    app.quit()


def in_memory(ctx):
    """As in the beam sandbox, which denies the loopback the engine listens on (-Dapksim.netInMemory)."""
    app = ctx.launch([*OPTIONS, "--fcm", "local", "--jvm", "-Dapksim.netInMemory=true"])
    if token(ctx, app, "with the engine reached in memory") is None:
        return
    _, auth = installation(ctx, app, "with the engine reached in memory")
    refreshed = pressed(app, "refresh auth", "fcm.fis-refresh")
    ctx.expect(auth is not None and refreshed.endswith(" hash=" + auth), "in memory: a refreshed auth token: " + refreshed)
    for button, item in (("fis through a proxy", "fcm.fis-proxy"), ("fis through a tunnel", "fcm.fis-tunnel")):
        answer = pressed(app, button, item)
        ctx.expect(answer == item + " ok status=200 standIn=true", "in memory: " + answer)
    app.quit()


def notified(app):
    """The titles of the notifications posted and not dismissed."""
    answer = app.command("notifications")
    return [] if answer == "none" else [entry.split(": ", 1)[1].split(" —")[0] for entry in answer.split(" ; ")]


def proxied(ctx, app, options, title, what):
    """`push` of a notification message that Play services posts itself: the app is not given it."""
    app.mark()
    answer = app.command(f'push {options} {{"notification":{{"title":"{title}","body":"b"}}}}')
    ctx.expect(answer.startswith("proxied by Play services"), f"{what}: proxied ({answer})")
    app.command("wait 1000")
    given = [line for line in app.lines() if line.startswith("fcm.message ")]
    ctx.expect(not given and title in notified(app), f"{what}: posted for the app, not given to it {given} {notified(app)}")


def delivered(ctx, app, options, title, what, priority=None):
    """`push` of a notification message the app is given."""
    app.mark()
    answer = app.command(f'push {options} {{"notification":{{"title":"{title}"}}}}')
    line = app.wait_line("fcm.message ")
    ctx.expect(line is not None and f"title={title} " in line and (priority is None or line.endswith(priority)),
               f"{what}: the app is given it {priority or ''}: {line or answer}")


def delegation(ctx):
    """Notification delegation: firebase-messaging delegates to Play services at its first launch, which then posts
    the notification messages it proxies; the app turns it off and on, and reads what was proxied."""
    app = ctx.launch([*OPTIONS, "--fcm", "local"])
    token_line(app)
    enabled = pressed(app, "delegation", "fcm.delegation")
    ctx.expect(enabled == "fcm.delegation enabled=true", "delegation is on after the library's first launch: " + enabled)
    proxied(ctx, app, "--proxy allow", "Allowed", "proxy allow")
    proxied(ctx, app, "--delivered-priority normal", "Lowered", "a lowered priority (a notification's default is high)")
    tags = pressed(app, "notification tags", "fcm.tags").split()[2:]  # after "fcm.tags are"
    ctx.expect(len(tags) == 2 and len(set(tags)) == 2 and all(t.startswith("FCM-Notification:apksim-") for t in tags),
               f"each proxied message has a tag of its own, from its ID: {tags}")
    delivered(ctx, app, "--priority normal", "Normal", "normal priority", " priority=2 original=2")
    delivered(ctx, app, "", "Default", "a notification's default priority", " priority=1 original=1")
    delivered(ctx, app, "--priority high", "High", "high priority", " priority=1 original=1")
    delivered(ctx, app, "--priority high --delivered-priority normal --proxy deny", "Denied", "proxy deny",
              " priority=2 original=1")
    app.mark()
    app.command("push --proxy allow data=1")
    line = app.wait_line("fcm.message ")
    ctx.expect(line is not None and "data={data=1}" in line and line.endswith(" priority=2 original=2"),
               f"a data message is never proxied, and is normal priority: {line}")
    usage = app.command("push --priority urgent a=1")
    ctx.expect(usage.startswith("usage: push"), "an unknown priority is refused: " + usage)

    off = pressed(app, "delegation off", "fcm.delegate")
    ctx.expect(off == "fcm.delegate enabled=false", "the app turns delegation off: " + off)
    delivered(ctx, app, "--proxy allow", "Off", "without delegation")
    on = pressed(app, "delegation on", "fcm.delegate")
    ctx.expect(on == "fcm.delegate enabled=true", "and on again: " + on)

    ctx.expect(pressed(app, "retain proxied", "fcm.retain") == "fcm.retain ok", "the app asks to read proxied messages")
    proxied(ctx, app, "--proxy allow", "Kept", "with retention")
    data = pressed(app, "proxied data", "fcm.proxied")
    ctx.expect(data.endswith("title=Kept"), "the proxied message is read: " + data)
    data = pressed(app, "proxied data", "fcm.proxied")
    ctx.expect(data == "fcm.proxied none", "and only once: " + data)
    proxied(ctx, app, "--proxy allow", "Later", "with retention")
    app.quit()

    # The delegate and what waits to be read are the slot's: a later launch has them before the app asks.
    app = ctx.launch([*OPTIONS, "--fcm", "local"], fresh=False)
    token_line(app)
    ctx.expect(pressed(app, "delegation", "fcm.delegation") == "fcm.delegation enabled=true",
               "delegation stays for the next launch")
    data = pressed(app, "proxied data", "fcm.proxied")
    ctx.expect(data.endswith("title=Later"), "and so does a proxied message not read yet: " + data)
    proxied(ctx, app, "--proxy allow", "Again", "after a relaunch")
    opened = app.command("notifications open last")
    ctx.expect(opened == "opened: Again", "a tap on a proxied notification opens the app: " + opened)
    app.quit()


def old_libraries(ctx):
    """firebase-messaging 11.4.2 (a com.google.iid.TOKEN_REQUEST broadcast) and 21.1.0 (cloud-messaging 16.0.0's
    binding), built by the fixture's build.sh."""
    folder = ctx.apk.parents[1] / "legacyfcm"
    for version in ("11", "21"):
        apk = folder / f"gms-fixture-legacyfcm-{version}.apk"
        if ctx.expect(apk.is_file(), f"the old library's APK is built: {apk}"):
            old_library(ctx, apk, version)


def old_library(ctx, apk, version):
    options = ["--no-network", "--data-slots", "gmscheck"]
    app = ctx.launch(options, apk=apk)
    line = app.wait_line("oldfcm.token ") or ""
    # 21 asks Firebase Installations first, which --no-network fails: Play services then refuses it, as a phone did.
    error = "FIS_AUTH_ERROR" if ctx.mode == "sim" and version == "21" else "MISSING_INSTANCEID_SERVICE"
    ctx.expect(line == f"oldfcm.token failure java.io.IOException: {error}", f"{version}: without --fcm: {line}")
    app.quit()
    if ctx.mode == "off":
        return
    app = ctx.launch([*options, "--fcm", "local"], apk=apk)
    first = app.wait_line("oldfcm.token ") or ""
    if not ctx.expect(first.startswith("oldfcm.token ok "), f"{version}: a token: {first}"):
        return
    written = ROOT / "work/cache/data/dev.apksim.gmsfixture.oldfcm/gmscheck-0/files/fcm-token.txt"
    first_token = written.read_text()
    asked = any("com.google.iid.TOKEN_REQUEST" in each for each in app.output)
    ctx.expect(asked == (version == "11"), f"{version}: asked {'by broadcast' if asked else 'over the binding'}")
    app.mark()
    app.command("push n=1")
    line = app.wait_line("oldfcm.message ")
    ctx.expect(line == "oldfcm.message data={n=1}", f"{version}: a message reaches the messaging service: {line}")
    app.command("home")
    app.mark()
    app.command('push {"notification":{"title":"hi"}}')
    app.command("wait 1000")
    ctx.expect("hi" in notified(app), f"{version}: its own library posts a notification in the background")
    app.command("resume")
    app.mark()
    app.command("tap-text delete token")
    ctx.expect(app.wait_line("oldfcm.delete ") == "oldfcm.delete ok", f"{version}: the token is deleted")
    app.mark()
    app.command("tap-text get token")
    again = app.wait_line("oldfcm.token ") or ""
    ctx.expect(again.startswith("oldfcm.token ok ") and written.read_text() != first_token,
               f"{version}: and the next is another: {again}")
    app.quit()


def by_installation_id(ctx):
    """The fixture's fidRegistration build, whose manifest has firebase-messaging register by installation ID: through
    ICloudMessagingService with the Play services version apksim reports, through the Messenger with the older one."""
    apk = ctx.apk.parent.parent / "fidRegistration" / "gms-fixture-fidRegistration.apk"
    if not ctx.expect(apk.is_file(), f"the fidRegistration APK is built (testapks/gms-fixture/build.sh): {apk}"):
        return
    for versions, service in ((None, "cloudmessaging"), ("old", "iid")):
        setting = ["--setting", "global:apksim_play_versions=old"] if versions else []
        app = ctx.launch([*OPTIONS, "--fcm", "local", *setting], apk=apk)
        app.open("gmsfixture://fcm")
        app.wait_line("fcm.token ")  # the screen's own getToken, which this build's library refuses
        app.mark()
        app.command("tap-text register")
        done = app.wait_line("fcm.register ") or ""
        ctx.expect(done == "fcm.register ok", f"register(), {versions or 'current'} versions: {done}")
        fid = pressed(app, "installation id", "fcm.fid").removeprefix("fcm.fid ok ")
        binds = app.command("gms")
        ctx.expect(f"{service} x" in binds and "unknown codes: none" in binds, f"through {service}: {binds}")
        if not versions:
            registered = app.command("gms fcm")
            ctx.expect(registered == f"fcm local; token {fid[:12]}…", f"the installation ID is the token: {registered}")
            app.mark()
            app.command("tap-text unregister")
            done = app.wait_line("fcm.onUnregistered ") or ""
            ctx.expect(done == f"fcm.onUnregistered ok {fid}", f"unregister(): {done}")
        pushed(ctx, app, "n=1", "app registered by installation ID")
        app.quit()


def versions_stay(ctx):
    """The Play services and Play Store versions are chosen at the launch: nothing later changes one of them alone."""
    old = "254730035 84731030"
    app = ctx.launch([*OPTIONS, "--setting", "global:apksim_play_versions=old"])
    app.open("gmsfixture://availability")
    app.wait_line("availability ")
    app.command("wait 500")  # the buttons are laid out after the first check
    ctx.expect(pressed(app, "versions", "availability.versions") == "availability.versions " + old, "the older versions")
    put = base64.b64encode(b"settings put global apksim_play_versions new").decode()
    answer = app.command("tabshell full " + put)
    ctx.expect(answer.startswith("ok 0"), "the setting changed: " + answer)
    for state in ("2", "ok"):
        app.command("gms availability " + state)
    got = pressed(app, "versions", "availability.versions")
    ctx.expect(got == "availability.versions " + old, "and still after Play services came back: " + got)
    app.quit()


def run(ctx):
    # A recording launches cold, and the server's certificate needs openssl.
    served = ctx.cold and shutil.which("openssl") is not None
    if ctx.mode == "off":
        app = ctx.launch(OPTIONS)
        line = token_line(app)
        ctx.expect(line == NO_TOKEN, "no token without the simulation: " + line)
        app.mark()
        app.command("push a=1")
        line = app.wait_line("fcm.message ")
        ctx.expect(line is not None and line.endswith(" priority=0 original=0"),
                   f"without the simulation `push` gives no priority unasked: {line}")
        app.quit()
        old_libraries(ctx)
        if served:
            left_alone(ctx, "without the simulation")
        return
    session(ctx)
    local(ctx)
    delegation(ctx)
    old_libraries(ctx)
    by_installation_id(ctx)
    versions_stay(ctx)
    rules(ctx)
    if ctx.cold:
        in_memory(ctx)  # a --jvm option launches cold
    if served:
        left_alone(ctx, "--fcm off")
        refused(ctx)
        answered(ctx)


def session(ctx):
    """Without --fcm: no token, until `gms fcm mode local` turns it on."""
    app = ctx.launch(OPTIONS)
    line = token_line(app)
    # The fixture's project is made up and its Installations request fails: a phone's Play services answered that.
    ctx.expect(line == NO_TOKEN.replace("MISSING_INSTANCEID_SERVICE", "FIS_AUTH_ERROR"),
               "--fcm off: FIS_AUTH_ERROR for a request without an Installations auth token: " + line)
    ctx.expect(app.command("gms fcm") == "fcm off", "`gms fcm` says off")
    # (apksim-gms-binder answers the registration client's connection, which the library makes on its own.)
    threads = app.threads()
    ctx.expect("apksim-gms-iid" not in threads and "apksim-gms-mcs" not in threads, "--fcm off starts no FCM thread")
    ctx.expect(not [p for p in STATE.glob("fcm*") if p.name != "fcm-proxy.properties"]
               and not (STATE / "private").exists(),
               "--fcm off writes nothing of FCM to the slot but the notification delegate")
    answer = app.command("gms fcm mode local")
    ctx.expect(answer == "fcm local", "`gms fcm mode local`: " + answer)
    token(ctx, app, "a token after the mode command")
    app.quit()


def local(ctx):
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = ctx.launch([*OPTIONS, "--fcm", "local", *extra])
    first = token(ctx, app, "--fcm local gives a token")
    if first is None:
        return
    answer = app.command("gms fcm")
    ctx.expect(answer == f"fcm local; token {first[:12]}…", "`gms fcm` shows the token's first 12 characters: " + answer)
    fid, auth = installation(ctx, app, "apksim answers Firebase Installations with no network")
    ctx.expect(fid is not None and first.startswith(fid + ":"), "the FCM token is this installation's")
    refreshed = pressed(app, "refresh auth", "fcm.fis-refresh")
    ctx.expect(auth is not None and refreshed.endswith(" hash=" + auth), "a refreshed auth token: " + refreshed)
    proxy = pressed(app, "fis through a proxy", "fcm.fis-proxy")
    ctx.expect(proxy == "fcm.fis-proxy ok status=200 standIn=true", "through the app's own proxy too: " + proxy)
    tunnel = pressed(app, "fis through a tunnel", "fcm.fis-tunnel")
    ctx.expect(tunnel == "fcm.fis-tunnel ok status=200 standIn=true", "and through a CONNECT tunnel of its own: " + tunnel)
    app.command("network offline")
    offline = pressed(app, "refresh auth", "fcm.fis-refresh")
    ctx.expect(auth is not None and offline.endswith(" hash=" + auth), "apksim answers under `network offline`: " + offline)
    app.command("network online")
    pushed(ctx, app, "n=1 title=hi", "foreground")
    app.command("home")
    pushed(ctx, app, "n=2", "background")
    app.command("resume")
    threads = app.threads()
    ctx.expect("apksim-gms-iid" in threads and "apksim-gms-mcs" not in threads, "no connection thread with --fcm local")
    ctx.expect(not any("one way request" in line for line in app.output), "the client accepts every one-way answer")
    if ctx.cold:
        real = [line for line in app.output if "] dev.apksim.gms.fcm.RealFcm " in line or "] dev.apksim.gms.fcm.Mcs " in line]
        ctx.expect(not real, "nothing of real FCM loaded " + "".join("\n       " + line for line in real[:3]))
    app.quit()

    CLIENT_CACHE.unlink()
    app = ctx.launch([*OPTIONS, "--fcm", "local"], fresh=False)
    again = token(ctx, app, "asked again in the same slot")
    ctx.expect(again == first, "the same install gets the same token")
    ctx.expect("iid x" in app.command("gms"), "it was asked for again, not read from the client's cache")
    ctx.expect(installation(ctx, app, "the same installation again") == (fid, auth),
               "the same install has the same installation ID and auth token")
    deleted = pressed(app, "delete installation", "fcm.fis-delete")
    ctx.expect(deleted == "fcm.fis-delete ok", "the installation is deleted: " + deleted)
    app.quit()

    app = ctx.launch([*OPTIONS, "--fcm", "local"])
    fresh = token(ctx, app, "after --fresh")
    ctx.expect(fresh is not None and fresh != first, "a new install gets another token")
    other, _ = installation(ctx, app, "after --fresh")
    ctx.expect(other is not None and other != fid, "and another installation ID")
