"""FCM in the Play services simulation: --fcm off keeps what a device without it logs and starts nothing, --fcm local
(and `gms fcm mode local` in a session) gives a token made on this machine, the same again for the same install, and `push` reaches the
messaging service in the foreground and the background. With --fcm local apksim also answers the app's Firebase
Installations requests where their server cannot be reached or refuses them, and never otherwise. Nothing here reaches
Google (--no-network, and the server's answers come from one on the loopback); real FCM is
scripts/gms-fcm-real-check.py's."""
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


def run(ctx):
    # A recording launches cold, and the server's certificate needs openssl.
    served = ctx.cold and shutil.which("openssl") is not None
    if ctx.mode == "off":
        app = ctx.launch(OPTIONS)
        line = token_line(app)
        ctx.expect(line == NO_TOKEN, "no token without the simulation: " + line)
        app.quit()
        if served:
            left_alone(ctx, "without the simulation")
        return
    session(ctx)
    local(ctx)
    if served:
        left_alone(ctx, "--fcm off")
        refused(ctx)
        answered(ctx)


def session(ctx):
    """Without --fcm: as a device without it, until `gms fcm mode local` turns it on."""
    app = ctx.launch(OPTIONS)
    line = token_line(app)
    ctx.expect(line == NO_TOKEN, "--fcm off fails as without the simulation: " + line)
    ctx.expect(app.command("gms fcm") == "fcm off", "`gms fcm` says off")
    ctx.expect("apksim-gms-" not in app.threads(), "--fcm off starts no thread")
    ctx.expect(not STATE.exists(), "--fcm off writes nothing to the slot")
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
