"""--google-account oauth, the real Google sign-in in a browser, against a fake Google in this script
(APKSIM_GOOGLE_OAUTH_TEST), which this script also browses to: what apksim asks it for, the app's nonce, its token given
to the app unchanged, both sign-in APIs, a denied and a forgotten sign-in, an answer with another state, tokens that do
not verify, the hosted domain, a new sign-in replacing a waiting one, a busy port, and the launches that refuse it.
Nothing reaches Google. Needs openssl, and ports 7501 and 7504 free. Real Google is checked by hand
(docs/play-services.md "A real Google sign-in")."""
import base64
import http.client
import http.server
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlencode, urlsplit

from gms_checks.signin import CLIENT_ID, NONCE, NO_CREDENTIAL, UNKNOWN, USER_CANCELED, b64, command, status

ROOT = Path(__file__).resolve().parents[2]
PORT = 7501
SERVE_PORT = 7504
REDIRECT = f"http://localhost:{PORT}/apksim-oauth"
EMAIL = "fake@example.org"
ASKED = "sign in with Google in your browser: "


class Google:
    """The authorization endpoint and the keys. mode says what is wrong with the next answer."""

    def __init__(self, folder):
        self.folder = Path(folder)
        for name in ("key.pem", "other.pem"):
            self.openssl("genrsa", "-out", self.folder / name, "2048")
        modulus = self.openssl("rsa", "-in", self.folder / "key.pem", "-noout", "-modulus").decode()
        n = bytes.fromhex(modulus.strip().split("=")[1])
        self.keys = {"keys": [{"kty": "RSA", "use": "sig", "alg": "RS256", "kid": "fake-key", "n": b64(n),
                               "e": "AQAB"}]}
        self.mode = "ok"
        self.extra = {}
        self.issued = []
        google = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                url = urlsplit(self.path)
                if url.path == "/certs":
                    body = json.dumps(google.keys).encode()
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                asked = {name: values[0] for name, values in parse_qs(url.query).items()}
                answer = {"state": asked["state"]}
                if google.mode == "denied":
                    answer["error"] = "access_denied"
                else:
                    answer["id_token"] = google.token(asked)
                self.send_response(302)
                self.send_header("Location", asked["redirect_uri"] + "#" + urlencode(answer))
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def openssl(self, *args, data=None):
        return subprocess.run(["openssl", *map(str, args)], input=data, capture_output=True, check=True).stdout

    def token(self, asked):
        now = int(time.time())
        claims = {"iss": "https://accounts.google.com", "azp": asked["client_id"], "aud": asked["client_id"],
                  "sub": "110000000000000000001", "email": EMAIL, "email_verified": True, "name": "Fake Person",
                  "given_name": "Fake", "family_name": "Person", "nonce": asked["nonce"], "iat": now,
                  "exp": now + 3600, **self.extra}
        claims.update({"wrong-audience": {"aud": "another-client"}, "wrong-nonce": {"nonce": "another-nonce"},
                       "wrong-issuer": {"iss": "https://accounts.example.org"}, "expired": {"exp": now - 600}}
                      .get(self.mode, {}))
        header = {"alg": "RS256", "kid": "fake-key", "typ": "JWT"}
        signed = b64(json.dumps(header).encode()) + "." + b64(json.dumps(claims).encode())
        key = self.folder / ("other.pem" if self.mode == "bad-signature" else "key.pem")
        token = signed + "." + b64(self.openssl("dgst", "-sha256", "-sign", key, data=signed.encode()))
        self.issued.append(token)
        return token


def request(url, method="GET", body=None):
    parts = urlsplit(url)
    connection = http.client.HTTPConnection(parts.hostname, parts.port, timeout=30)
    try:
        headers = {"Content-Type": "application/x-www-form-urlencoded"} if body is not None else {}
        connection.request(method, parts.path + ("?" + parts.query if parts.query else ""), body, headers)
        response = connection.getresponse()
        return response.status, response.getheader("Location"), response.read().decode()
    finally:
        connection.close()


def redirected(url):
    """What Google sends the browser back with: apksim's address and the fragment."""
    code, location, _ = request(url)
    assert code == 302, f"the fake Google answered {code}"
    return location.split("#", 1)


def deliver(address, fragment):
    """As the browser does with a redirect: the page apksim serves, which posts the fragment back."""
    code, _, page = request(address)
    assert code == 200 and "location.hash" in page, f"apksim's page: {code} {page[:200]}"
    code, _, said = request(address, "POST", fragment)
    return code, said


def browse(url):
    return deliver(*redirected(url))


def asked_url(app, timeout=30):
    """The address apksim opened since the last tap, or None."""
    found = []

    def ready():
        found[:] = [line.split(ASKED, 1)[1] for line in app.output[app.since:] if ASKED in line]
        return bool(found)

    app._wait(ready, timeout)
    return found[-1] if found else None


def tap(ctx, app, button):
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)


def result(ctx, app, what, item, *wants):
    line = app.wait_line(item + " ")
    ctx.expect(line is not None and all(want in line for want in wants), f"{what}: {line}")
    return line


def sign_in(ctx, app, button, item, *wants):
    """Presses button, signs in where apksim sends the browser, and checks what the app got. Returns what was asked."""
    tap(ctx, app, button)
    url = asked_url(app)
    if not ctx.expect(url is not None, f"{button}: apksim opened a browser address"):
        return {}
    browse(url)
    result(ctx, app, button, item, *wants)
    return {name: values[0] for name, values in parse_qs(urlsplit(url).query).items()}


def no_browser(ctx, app, button, item, *wants):
    tap(ctx, app, button)
    result(ctx, app, button, item, *wants)
    ctx.expect(asked_url(app, 1) is None, f"{button}: no browser")


def screen(ctx, fresh=True, link="gmsfixture://signin"):
    app = ctx.launch(["--google-account", f"oauth:{PORT}"], fresh=fresh)
    app.open(link)
    app.command("wait 1000")
    return app


def run(ctx):
    if ctx.mode == "off":
        return
    if not shutil.which("openssl"):
        ctx.expect(False, "openssl on PATH")
        return
    if ctx.cold:
        refusals(ctx)
    saved = {name: os.environ.get(name) for name in ("APKSIM_GOOGLE_OAUTH_TEST", "APKSIM_GOOGLE_OAUTH_TIMEOUT")}
    with tempfile.TemporaryDirectory() as folder:
        google = Google(folder)
        try:
            os.environ["APKSIM_GOOGLE_OAUTH_TEST"] = google.url
            os.environ.pop("APKSIM_GOOGLE_OAUTH_TIMEOUT", None)
            flows(ctx, google)
            others(ctx, google)
            os.environ["APKSIM_GOOGLE_OAUTH_TIMEOUT"] = "3"
            forgotten(ctx)
        finally:
            google.server.shutdown()
            google.server.server_close()
            for name, value in saved.items():
                if value is None:
                    os.environ.pop(name, None)
                else:
                    os.environ[name] = value


def flows(ctx, google):
    signed_in = ["ok id=" + EMAIL]
    failed = [UNKNOWN, "error 8"]
    app = screen(ctx)
    status(ctx, app, f"oauth (browser sign-in, {REDIRECT})", "test keys, not Google's")
    ctx.expect(any("APKSIM_GOOGLE_OAUTH_TEST is set" in line for line in app.output), "the launcher says so")
    # No account has signed in to the app yet, whoever would in the browser.
    no_browser(ctx, app, "Authorized accounts", "signin.authorized", NO_CREDENTIAL)

    # An answer with another state is refused, and the sign-in goes on waiting for its own.
    tap(ctx, app, "Nonce")
    url = asked_url(app)
    if not ctx.expect(url is not None, "Nonce: apksim opened a browser address"):
        return
    asked = {name: values[0] for name, values in parse_qs(urlsplit(url).query).items()}
    want = {"client_id": CLIENT_ID, "redirect_uri": REDIRECT, "response_type": "id_token",
            "scope": "openid email profile", "nonce": NONCE, "prompt": "select_account"}
    ctx.expect(url.startswith(google.url + "/auth?") and asked.items() >= want.items() and len(asked["state"]) >= 20,
               f"what apksim asks Google for: {asked}")
    address, fragment = redirected(url)
    code, _ = deliver(address, fragment.replace(asked["state"], "forged-state"))
    ctx.expect(code == 400 and app.wait_line("signin.nonce ", 2) is None, f"another state is refused: {code}")
    code, said = deliver(address, fragment)
    ctx.expect(code == 200 and said.startswith("Signed in"), f"the browser is told: {code} {said}")
    result(ctx, app, "Nonce", "signin.nonce", "ok id=" + EMAIL + " nonce=" + NONCE)
    status(ctx, app, f"ok {EMAIL} (a test server's ID token, not Google's)")

    # The activity that asked is relaunched while the browser is open: the new instance gets the result. It is started
    # with the screen's link first: a relaunch keeps the intent the activity was started with, not one it got later.
    app.command("restart gmsfixture://signin")
    app.command("wait 1000")
    for change in ("recreate", "appearance dark"):
        tap(ctx, app, "GoogleSignIn")
        url = asked_url(app)
        if not ctx.expect(url is not None, f"GoogleSignIn, then {change}: apksim opened a browser address"):
            continue
        app.command(change)
        app.command("wait 1000")
        browse(url)
        result(ctx, app, f"signed in after {change}", "signin.legacy", "ok resultCode=-1 email=" + EMAIL)
    app.command("appearance light")
    app.command("wait 1000")

    sign_in(ctx, app, "Print ID token", "signin.token", "ok id=" + EMAIL)
    printed = app.wait_line("signin.token ") or ""
    ctx.expect(printed.endswith(" token=" + google.issued[-1]), "the app gets Google's token as it is")
    sign_in(ctx, app, "Authorized accounts", "signin.authorized", *signed_in)
    sign_in(ctx, app, "Sign in with Google", "signin.button", NO_CREDENTIAL)  # no hd claim: not in corp.example
    asked = sign_in(ctx, app, "GoogleSignIn", "signin.legacy", "ok resultCode=-1 email=" + EMAIL)
    ctx.expect(asked.get("client_id") == CLIENT_ID and len(asked.get("nonce", "")) >= 20 and asked["nonce"] != NONCE,
               f"a request with no nonce gets one of apksim's: {asked}")
    no_browser(ctx, app, "Silent sign-in", "signin.silent", "ok email=" + EMAIL)  # the library's saved account

    google.mode = "denied"
    sign_in(ctx, app, "Credential Manager", "signin.credential", USER_CANCELED)
    sign_in(ctx, app, "GoogleSignIn", "signin.legacy", "failure resultCode=0 ", " code=12501:")
    for mode in ("bad-signature", "wrong-audience", "wrong-nonce", "wrong-issuer", "expired"):
        google.mode = mode
        sign_in(ctx, app, "Credential Manager", "signin.credential", *failed)
    google.mode = "bad-signature"
    sign_in(ctx, app, "GoogleSignIn", "signin.legacy", "failure resultCode=0 ", " code=8:")

    google.mode = "ok"
    google.extra = {"hd": "corp.example"}
    asked = sign_in(ctx, app, "Hosted domain", "signin.domain", *signed_in)  # the hd claim, not the email's domain
    ctx.expect(asked.get("hd") == "corp.example", f"the hosted domain is asked for: {asked}")
    asked = sign_in(ctx, app, "Domain GoogleSignIn", "signin.legacy", "failure resultCode=0 ", " code=5:")
    ctx.expect(asked.get("login_hint") == "someone@corp.example", f"the account name is the hint: {asked}")
    google.extra = {}

    command(ctx, app, "gms signin next cancel")
    no_browser(ctx, app, "Credential Manager", "signin.credential", USER_CANCELED)
    ctx.expect(app.command("network offline") == "network: offline", "network offline")
    no_browser(ctx, app, "Credential Manager", "signin.credential", UNKNOWN, "error 7")
    app.command("network online")

    # A second request while one waits: the first is canceled, the second waits for the browser.
    tap(ctx, app, "Credential Manager")
    first = asked_url(app)
    tap(ctx, app, "Credential Manager")
    result(ctx, app, "the replaced sign-in", "signin.credential", USER_CANCELED)
    second = asked_url(app)
    if ctx.expect(first and second and first != second, "a new address for the new sign-in"):
        browse(second)
        ctx.expect(app.wait_line("signin.credential ok id=" + EMAIL) is not None, "the new sign-in signs in")

    # A simulated account chosen while it runs takes the browser's place.
    command(ctx, app, "gms signin account someone@example.com")
    no_browser(ctx, app, "Credential Manager", "signin.credential", "ok id=someone@example.com")
    app.quit()
    leaked = [line[:120] for line in app.output for token in google.issued
              if token in line and "gms-fixture: signin.token " not in line]
    ctx.expect(not leaked, f"apksim logs no token: {leaked[:3]}")


def others(ctx, google):
    """The other sign-in APIs: One Tap and the sign-in intent go to the browser, nothing is authorized, account linking
    names no account, and the grants of a real account stay out of what a recording copies."""
    app = screen(ctx, link="gmsfixture://signin/auth")
    no_browser(ctx, app, "One Tap authorized", "onetap.authorized", "failure ")
    sign_in(ctx, app, "One Tap Google", "onetap.google", "ok id=" + EMAIL)
    sign_in(ctx, app, "Sign-in intent", "intent.signin", "ok id=" + EMAIL)
    command(ctx, app, "gms signin next ok")  # which cannot skip the browser
    sign_in(ctx, app, "One Tap authorized", "onetap.authorized", "ok id=" + EMAIL)
    no_browser(ctx, app, "Authorize", "auth.drive", "failure ")
    status(ctx, app, "error 8 (not simulated with --google-account oauth)")
    no_browser(ctx, app, "AuthUtil token", "util.token", "failure ")
    status(ctx, app, "(not simulated with --google-account oauth) -> Unknown")
    # No account screen before the linking's own: adding an account there would end the sign-in in the browser.
    tap(ctx, app, "Link account")
    app.command("wait 2000")
    tap(ctx, app, "Cancel")
    result(ctx, app, "linking canceled", "link", "link resultCode=0")
    status(ctx, app, f"oauth (browser sign-in, {REDIRECT})")
    app.open("gmsfixture://signin")
    app.command("wait 1000")
    sign_in(ctx, app, "GoogleSignIn", "signin.legacy", "ok resultCode=-1 email=" + EMAIL)
    slot = Path(re.search(r" data=(.*?) clockAheadMs=", app.command("stats")).group(1) + ".device") / "gms"
    app.quit()
    kept = [path.name for path in slot.glob("*.properties") if EMAIL.replace("@", "\\@") in path.read_text()
            or EMAIL in path.read_text()]
    ctx.expect(not kept, f"a real account's address is only under gms/private: {kept}")
    private = slot / "private/signin-grants.properties"
    ctx.expect(private.is_file() and "fake" in private.read_text(), f"its grants are there: {private}")


def forgotten(ctx):
    """With a 3 s limit: a tab nobody answers in is a cancel; a port in use is an error."""
    app = screen(ctx)
    tap(ctx, app, "Credential Manager")
    ctx.expect(asked_url(app) is not None, "apksim opened a browser address")
    result(ctx, app, "nobody answers", "signin.credential", USER_CANCELED)
    status(ctx, app, "no answer from the browser in 3 s")
    with socket.socket() as busy:
        busy.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        busy.bind(("127.0.0.1", PORT))
        busy.listen()
        tap(ctx, app, "Credential Manager")
        result(ctx, app, "the port is taken", "signin.credential", UNKNOWN, "cannot wait for the browser")
    app.quit()


def refusals(ctx):
    """The launches that cannot sign in with Google: each ends with exit 2 and says why, and serve refuses the app."""
    oauth = ["--play-services", "sim", "--google-account", "oauth"]
    with tempfile.TemporaryDirectory() as folder:
        recording = Path(folder) / "network.har"
        recording.write_text('{"log":{"version":"1.2","entries":[]}}')
        catalog = Path(folder) / "catalog.txt"
        catalog.write_text(f"{ctx.apk} -- {' '.join(oauth)}\n")
        cases = [([*oauth, "--no-network"], "needs the network"),
                 ([*oauth, "--network", "replay", recording], "cannot go with --network replay"),
                 ([*oauth, "--instrument", ctx.apk], "not --instrument"),
                 (["--google-account", "oauth"], "needs --play-services sim"),
                 (["--play-services", "sim", "--google-account", "oauth:70000"], "takes EMAIL[,NAME][,PHOTO_URL], oauth[:PORT]")]
        for options, why in cases:
            run = subprocess.run([str(ROOT / "apksim"), "--headless", *map(str, options), str(ctx.apk)], cwd=ROOT,
                                 capture_output=True, text=True, timeout=60)
            ctx.expect(run.returncode == 2 and why in run.stderr, f"refused ({why}): {run.returncode} {run.stderr}")
        run = subprocess.run([str(ROOT / "apksim"), "serve", "--port", str(SERVE_PORT), "--apps", str(catalog)], cwd=ROOT,
                             capture_output=True, text=True, timeout=60)
        ctx.expect(run.returncode != 0 and "oauth opens a browser" in run.stderr + run.stdout,
                   f"serve refuses the app: {run.returncode} {run.stderr[-400:]}")
