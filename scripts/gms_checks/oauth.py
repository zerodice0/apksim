"""--google-account oauth, the real Google sign-in in a browser, against a fake Google in this script
(APKSIM_GOOGLE_OAUTH_TEST), which this script also browses to: what apksim asks it for, the app's nonce, its token given
to the app unchanged, both sign-in APIs, a denied and a forgotten sign-in, an answer with another state, tokens that do
not verify, the hosted domain, a new sign-in replacing a waiting one, a busy port, and the launches that refuse it; and
access tokens and server auth codes through AuthorizationClient, GoogleSignIn and GoogleAuthUtil: kept, silent, expired,
cleared, revoked, denied, partly allowed, offline, and the web client of a request that names none. Nothing reaches
Google. Needs openssl, and ports 7501 and 7504 free. Real Google is checked by hand
(docs/play-services.md "A real Google sign-in")."""
import base64
import hashlib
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
DRIVE = "https://www.googleapis.com/auth/drive.file"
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
        self.tokens = []
        self.codes = []
        self.consented = set()
        self.unticked = set()
        self.expires = 3599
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
                answer = google.answer(asked)
                self.send_response(302)
                self.send_header("Location", asked["redirect_uri"] + "#" + urlencode(answer))
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def answer(self, asked):
        """What the redirect carries: what was asked for, less the scopes left unticked, as Google's screen allows."""
        answer = {"state": asked["state"]}
        types = asked["response_type"].split()
        scopes = asked["scope"].split()
        if self.mode == "denied":
            return {**answer, "error": "access_denied"}
        if asked.get("prompt") == "none" and not set(scopes) <= self.consented:
            return {**answer, "error": "interaction_required"}
        granted = [scope for scope in scopes if scope not in self.unticked]
        if asked.get("include_granted_scopes") == "true":
            granted += sorted(self.consented - self.unticked - set(granted))
        self.consented = (self.consented - self.unticked) | set(granted)
        hashes = {}
        if "token" in types:
            self.tokens.append(f"ya29.fake-{len(self.tokens)}")
            named = [f"https://www.googleapis.com/auth/userinfo.{scope}" for scope in ("email", "profile")
                     if scope in granted]
            answer.update(access_token=self.tokens[-1], token_type="Bearer", expires_in=self.expires,
                          scope=" ".join(dict.fromkeys(granted + named)))
            hashes["at_hash"] = half_hash(self.tokens[-1])
        if "code" in types:
            self.codes.append(f"4/fake-{len(self.codes)}")
            answer["code"] = self.codes[-1]
            hashes["c_hash"] = half_hash(self.codes[-1])
        if self.mode == "another-token":
            answer["access_token"] = "ya29.somebody-elses"
        if self.mode == "another-code":
            answer["code"] = "4/somebody-elses"
        if self.mode == "unasked":
            answer.setdefault("code", "4/unasked")
        if self.mode == "no-hashes":
            hashes = {}
        answer["id_token"] = self.token(asked, hashes)
        return answer

    def openssl(self, *args, data=None):
        return subprocess.run(["openssl", *map(str, args)], input=data, capture_output=True, check=True).stdout

    def token(self, asked, hashes):
        now = int(time.time())
        claims = {"iss": "https://accounts.google.com", "azp": asked["client_id"], "aud": asked["client_id"],
                  "sub": "110000000000000000001", "email": EMAIL, "email_verified": True, "name": "Fake Person",
                  "given_name": "Fake", "family_name": "Person", "nonce": asked["nonce"], "iat": now,
                  "exp": now + 3600, **hashes, **self.extra}
        claims.update({"wrong-audience": {"aud": "another-client"}, "wrong-nonce": {"nonce": "another-nonce"},
                       "wrong-issuer": {"iss": "https://accounts.example.org"}, "expired": {"exp": now - 600}}
                      .get(self.mode, {}))
        header = {"alg": "RS256", "kid": "fake-key", "typ": "JWT"}
        signed = b64(json.dumps(header).encode()) + "." + b64(json.dumps(claims).encode())
        key = self.folder / ("other.pem" if self.mode == "bad-signature" else "key.pem")
        token = signed + "." + b64(self.openssl("dgst", "-sha256", "-sign", key, data=signed.encode()))
        self.issued.append(token)
        return token


def half_hash(value):
    """OpenID Connect's at_hash and c_hash."""
    return b64(hashlib.sha256(value.encode()).digest()[:16])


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
            access(ctx, google)
            revoked_meanwhile(ctx, google)
            default_client(ctx, google)
            os.environ["APKSIM_GOOGLE_OAUTH_TIMEOUT"] = "3"
            forgotten(ctx)
            silent_unanswered(ctx)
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
    """The other sign-in APIs: One Tap and the sign-in intent go to the browser, account linking names no account, and
    the grants of a real account stay out of what a recording copies."""
    app = screen(ctx, link="gmsfixture://signin/auth")
    no_browser(ctx, app, "One Tap authorized", "onetap.authorized", "failure ")
    sign_in(ctx, app, "One Tap Google", "onetap.google", "ok id=" + EMAIL)
    sign_in(ctx, app, "Sign-in intent", "intent.signin", "ok id=" + EMAIL)
    command(ctx, app, "gms signin next ok")  # which cannot skip the browser
    sign_in(ctx, app, "One Tap authorized", "onetap.authorized", "ok id=" + EMAIL)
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


def params(url):
    return {name: values[0] for name, values in parse_qs(urlsplit(url).query).items()}


def next_url(ctx, app, what, after=None):
    """The address apksim opens next (after: one it has opened since the tap), or None."""
    found = []

    def ready():
        urls = [line.split(ASKED, 1)[1] for line in app.output[app.since:] if ASKED in line]
        found[:] = [url for url in urls if url != after]
        return bool(found)

    app._wait(ready, 30)
    ctx.expect(bool(found), f"{what}: apksim opened a browser address")
    return found[-1] if found else None


def allow(ctx, app, button, item, *wants):
    """Presses button, answers where apksim sends the browser, and checks what the app got. Returns what was asked and
    the line."""
    tap(ctx, app, button)
    url = next_url(ctx, app, button)
    if url is None:
        return {}, ""
    browse(url)
    return params(url), result(ctx, app, button, item, *wants) or ""


def access(ctx, google):
    """The authorization API, GoogleSignIn's server auth code and GoogleAuthUtil: access tokens and codes are Google's."""
    google.consented.clear()
    app = screen(ctx, link="gmsfixture://signin/auth?account=" + EMAIL)
    # Nothing has named a web client yet, and the fixture has no default_web_client_id.
    no_browser(ctx, app, "Authorize", "auth.drive", "failure ", " code=10:")
    no_browser(ctx, app, "AuthUtil token", "util.token", "failure ", "UNREGISTERED_ON_API_CONSOLE")

    asked, _ = allow(ctx, app, "Authorize offline", "auth.offline", "ok ", DRIVE)
    # Nothing was allowed to this app in this slot: Google's consent screen, whatever Google remembers.
    want = {"client_id": CLIENT_ID, "redirect_uri": REDIRECT, "response_type": "code token id_token",
            "scope": "openid email profile " + DRIVE, "access_type": "offline", "prompt": "consent select_account"}
    ctx.expect(asked.items() >= want.items() and "include_granted_scopes" not in asked,
               f"what apksim asks for offline access: {asked}")
    line = app.wait_line("auth.offline ") or ""
    token = google.tokens[-1]
    ctx.expect(f"token={token} code={google.codes[-1]} " in line, f"Google's token and code, as they are: {line}")

    # A live token is given at once, to whoever asks for no more: no client ID is named by these.
    no_browser(ctx, app, "Authorize", "auth.drive", f"ok token={token} code=null")
    no_browser(ctx, app, "AuthUtil token", "util.token", "ok token=" + token)
    no_browser(ctx, app, "AuthUtil ID token", "util.idtoken", "ok token=" + google.issued[-1])

    # A server auth code is used once: a new one is fetched, silently for what was allowed before.
    used = google.codes[-1]
    asked, line = allow(ctx, app, "Authorize offline", "auth.offline", "ok ")
    ctx.expect(asked.get("prompt") == "none" and asked.get("login_hint") == EMAIL, f"asked silently: {asked}")
    ctx.expect(google.codes[-1] != used and f"code={google.codes[-1]} " in line, f"a new server auth code: {line}")

    # A cleared token is not given out again.
    token = google.tokens[-1]
    tap(ctx, app, "Clear access token")
    result(ctx, app, "Clear access token", "auth.clear", "ok")
    asked, line = allow(ctx, app, "Authorize", "auth.drive", "ok ")
    ctx.expect(asked.get("prompt") == "none" and f"token={google.tokens[-1]} " in line and token not in line,
               f"a new token after clearToken: {line}")
    # GoogleAuthUtil's caller waits for the browser, as for a device's fetch. An expired token is fetched again.
    google.expires = 62  # a minute before Google's end it is not given out, so 2 s
    no_browser(ctx, app, "AuthUtil token", "util.token", "ok token=" + google.tokens[-1])
    tap(ctx, app, "AuthUtil clear")
    result(ctx, app, "AuthUtil clear", "util.clear", "ok")
    asked, line = allow(ctx, app, "AuthUtil token", "util.token", "ok token=")
    short = google.tokens[-1]
    ctx.expect(asked.get("prompt") == "none" and line.endswith(short), f"a token fetched while the app waits: {line}")
    time.sleep(3)
    google.expires = 3599
    _, line = allow(ctx, app, "AuthUtil token", "util.token", "ok token=")
    ctx.expect(google.tokens[-1] != short and line.endswith(google.tokens[-1]), f"a new token once it expired: {line}")

    # Several asking at once are one question.
    tap(ctx, app, "AuthUtil clear")
    result(ctx, app, "AuthUtil clear", "util.clear", "ok")
    app.mark()
    for _ in range(5):
        app.command("tap-text AuthUtil token")
    url = next_url(ctx, app, "five at once")
    if url:
        app.command("wait 2000")
        asked_urls = [line for line in app.output[app.since:] if ASKED in line]
        ctx.expect(len(asked_urls) == 1, f"one browser tab for five requests: {len(asked_urls)}")
        browse(url)
        ctx.expect(app._wait(lambda: sum(line.startswith("util.token ok ") for line in app.lines()) == 5, 30),
                   f"each of the five gets the token: {app.lines()}")

    # A request that opts out of the scopes granted before gets a token without them.
    drive_token = google.tokens[-1]
    asked, line = allow(ctx, app, "Authorize only basic", "auth.only", "ok ")
    ctx.expect(asked.get("scope") == "openid email profile" and drive_token not in line and DRIVE not in line,
               f"only what is asked for: {asked.get('scope')} {line}")

    # Answers Google did not bind to the ID token are refused, and what was not asked for is dropped.
    for mode in ("no-hashes", "another-code"):
        google.mode = mode
        tap(ctx, app, "Authorize offline")
        url = next_url(ctx, app, mode)
        if url:
            browse(url)
            if params(url).get("prompt") == "none":  # the silent request's refusal leads to the screen
                url = next_url(ctx, app, mode, after=url)
                if url:
                    browse(url)
            result(ctx, app, mode, "auth.offline", "failure ", " code=8:")
    google.mode = "unasked"
    tap(ctx, app, "Authorize")  # the token Drive's, which is then cleared
    result(ctx, app, "Authorize", "auth.drive", "ok ")
    tap(ctx, app, "Clear access token")
    result(ctx, app, "Clear access token", "auth.clear", "ok")
    allow(ctx, app, "Authorize", "auth.drive", "ok ", "code=null")
    google.mode = "ok"

    # Access taken away at Google: the silent request is answered with the consent screen.
    google.consented.clear()
    tap(ctx, app, "Authorize offline")
    silent = next_url(ctx, app, "access taken away")
    if silent:
        ctx.expect(params(silent).get("prompt") == "none", "asked silently first")
        browse(silent)
        consent = next_url(ctx, app, "then the consent screen", after=silent)
        if consent:
            ctx.expect("prompt" not in params(consent), f"Google's own screen: {params(consent)}")
            browse(consent)
            result(ctx, app, "allowed again", "auth.offline", "ok ", DRIVE)

    # A silent request Google answers with "ask the person" is not made again until a sign-in succeeds.
    google.consented.clear()
    tap(ctx, app, "Authorize offline")
    silent = next_url(ctx, app, "access taken away again")
    if silent:
        browse(silent)
        consent = next_url(ctx, app, "then the consent screen", after=silent)
        if consent:
            google.mode = "denied"
            browse(consent)
            result(ctx, app, "denied", "auth.offline", "failure ", " code=16:")
            google.mode = "ok"
    asked, _ = allow(ctx, app, "Authorize offline", "auth.offline", "ok ")
    ctx.expect("prompt" not in asked, f"no second silent tab: {asked}")

    # revokeAccess: the next consent is asked for, though Google's grant stands. Denied, then only partly allowed.
    tap(ctx, app, "Revoke authorization")
    result(ctx, app, "Revoke authorization", "auth.revoke", "ok")
    google.mode = "denied"
    asked, _ = allow(ctx, app, "Authorize", "auth.drive", "failure resultCode=0 ", " code=16:")
    ctx.expect(asked.get("prompt") == "consent select_account", f"the consent screen again after revoke: {asked}")
    google.mode = "ok"
    google.unticked = {DRIVE}
    _, line = allow(ctx, app, "Authorize", "auth.drive", "ok ")
    ctx.expect(DRIVE not in line, f"a scope left unticked is not granted: {line}")
    tap(ctx, app, "AuthUtil token")
    recovery = next_url(ctx, app, "the unticked scope's recovery")
    if recovery:
        browse(recovery)
        ctx.expect(app.wait_line("util.token denied resultCode=0") is not None, "unticked again: canceled")
    google.unticked = set()
    tap(ctx, app, "AuthUtil token")
    recovery = next_url(ctx, app, "the recovery")
    if recovery:
        browse(recovery)
        ctx.expect(app.wait_line("util.token ok token=" + google.tokens[-1]) is not None, "allowed: the token")

    # Offline: a live token is still given; a new one is a network error.
    ctx.expect(app.command("network offline") == "network: offline", "network offline")
    no_browser(ctx, app, "AuthUtil token", "util.token", "ok token=" + google.tokens[-1])
    tap(ctx, app, "AuthUtil clear")
    result(ctx, app, "AuthUtil clear", "util.clear", "ok")
    no_browser(ctx, app, "AuthUtil token", "util.token", "failure ", "NetworkError")
    no_browser(ctx, app, "Authorize", "auth.drive", "failure ", " code=7:")
    app.command("network online")

    # Another account than GoogleAuthUtil named; `gms signin consent deny` answers without the browser.
    tap(ctx, app, "Revoke authorization")
    result(ctx, app, "Revoke authorization", "auth.revoke", "ok")
    google.extra = {"email": "other@example.org", "sub": "110000000000000000002"}
    tap(ctx, app, "AuthUtil token")
    recovery = next_url(ctx, app, "another account")
    if recovery:
        browse(recovery)
        ctx.expect(app.wait_line("util.token denied resultCode=0") is not None, "another account is no answer")
    google.extra = {}
    google.mode = "another-token"  # not the one the ID token's at_hash says
    allow(ctx, app, "Authorize", "auth.drive", "failure resultCode=0 ", " code=8:")
    google.mode = "ok"
    command(ctx, app, "gms signin consent deny")
    no_browser(ctx, app, "Authorize", "auth.drive", "failure resultCode=0 ", " code=16:")

    # The old GoogleSignIn's requestServerAuthCode, and the token that came with it.
    asked, line = allow(ctx, app, "Server auth code", "legacy.code", "ok email=" + EMAIL)
    ctx.expect(asked.get("response_type") == "code token id_token" and asked.get("access_type") == "offline"
               and DRIVE in asked.get("scope", ""), f"what GoogleSignIn asks for: {asked}")
    ctx.expect(f"code={google.codes[-1]} " in line, f"GoogleSignIn's server auth code is Google's: {line}")
    no_browser(ctx, app, "AuthUtil token", "util.token", "ok token=" + google.tokens[-1])

    slot = Path(re.search(r" data=(.*?) clockAheadMs=", app.command("stats")).group(1) + ".device") / "gms"
    app.quit()
    secrets = google.tokens + google.codes + google.issued
    leaked = [line[:120] for line in app.output if "gms-fixture: " not in line and any(s in line for s in secrets)]
    ctx.expect(not leaked, f"apksim logs no token or code: {leaked[:3]}")
    kept = [path.name for path in slot.rglob("*") if path.is_file() and any(s.encode() in path.read_bytes() for s in secrets)]
    ctx.expect(not kept, f"apksim writes no token or code to the slot: {kept}")


def revoked_meanwhile(ctx, google):
    """revokeAccess while a silent request is out: its late answer gives nothing and records nothing."""
    google.consented.clear()
    app = screen(ctx, link="gmsfixture://signin/auth?account=" + EMAIL)
    allow(ctx, app, "Authorize offline", "auth.offline", "ok ")
    for button, item in (("Authorize offline", "auth.offline"), ("AuthUtil token", "util.token")):
        if button == "AuthUtil token":  # without a live token, so that it too asks silently
            tap(ctx, app, "Clear access token")
            result(ctx, app, "Clear access token", "auth.clear", "ok")
        tap(ctx, app, button)
        silent = next_url(ctx, app, f"{button}: asked silently")
        if not silent:
            continue
        ctx.expect(params(silent).get("prompt") == "none", f"silently: {params(silent)}")
        app.command("tap-text Revoke authorization")
        ctx.expect(app.wait_line("auth.revoke ok") is not None, "revoked while it is out")
        browse(silent)
        consent = next_url(ctx, app, f"{button}: then the consent screen", after=silent)
        if consent:
            ctx.expect("consent" in params(consent).get("prompt", ""), f"asked again: {params(consent)}")
            google.mode = "denied"
            browse(consent)
            google.mode = "ok"
        app.command("wait 1000")
        got = [line for line in app.lines() if line.startswith(item + " ok ")]
        ctx.expect(not got, f"{button}: nothing from the answer after the revoke: {got}")
        if button == "Authorize offline":
            asked, _ = allow(ctx, app, "Authorize offline", "auth.offline", "ok ")
            ctx.expect("consent" in asked.get("prompt", ""), f"and nothing was recorded: {asked}")
    app.quit()


def default_client(ctx, google):
    """A request that names no client ID, in an app that has google-services' default_web_client_id (the noAdId build),
    in a slot that has allowed nothing, though Google has: the first request shows Google's consent screen. An address
    of another spelling is the same account."""
    apk = ctx.apk.parents[1] / "noAdId/gms-fixture-noAdId.apk"
    if not ctx.expect(apk.is_file(), f"{apk} (testapks/gms-fixture/build.sh)"):
        return
    google.consented.update(["openid", "email", "profile", DRIVE])
    app = ctx.launch(["--google-account", f"oauth:{PORT}"], apk=apk)
    spelled = EMAIL.capitalize()
    app.open("gmsfixture://signin/auth?account=" + spelled)
    app.command("wait 1000")
    tap(ctx, app, "AuthUtil token")
    url = next_url(ctx, app, "the first token of a new slot")
    if url:
        asked = params(url)
        ctx.expect(asked.get("prompt") == "consent" and asked.get("client_id") == CLIENT_ID,
                   f"Google's consent screen, as the app's web client: {asked}")
        browse(url)
        ctx.expect(app.wait_line("util.token ok token=") is not None, f"{spelled}: the recovery ends in a token")
    app.quit()

    app = ctx.launch(["--google-account", f"oauth:{PORT}"], apk=apk)
    app.open("gmsfixture://signin/auth")
    app.command("wait 1000")
    asked, _ = allow(ctx, app, "Authorize", "auth.drive", "ok ", DRIVE)
    ctx.expect(asked.items() >= {"client_id": CLIENT_ID, "response_type": "token id_token",
                                 "prompt": "consent select_account"}.items(), f"asked as the app's web client: {asked}")
    app.quit()

    # The app's own client ID stands before the one a request last named.
    app = ctx.launch(["--google-account", f"oauth:{PORT}"], apk=apk)
    app.open("gmsfixture://signin/auth?serverClientId=000000000000-another.apps.googleusercontent.com")
    app.command("wait 1000")
    allow(ctx, app, "Authorize offline", "auth.offline", "ok ")
    asked, _ = allow(ctx, app, "Authorize basic", "auth.basic", "ok ")
    ctx.expect(asked.get("client_id") == CLIENT_ID, f"the app's web client: {asked.get('client_id')}")
    app.quit()

    # GoogleSignIn with no client ID anywhere is the developer's error, not a cancel.
    app = screen(ctx, link="gmsfixture://signin/auth")
    no_browser(ctx, app, "Plain sign-in", "legacy.plain", "failure ", " code=10:")
    app.quit()


def silent_unanswered(ctx):
    """With a 3 s limit: a silent request nobody answers ends in the consent screen, and does not cancel a sign-in that
    is waiting for the person."""
    app = screen(ctx, link="gmsfixture://signin/auth")
    allow(ctx, app, "Authorize offline", "auth.offline", "ok ")
    tap(ctx, app, "Authorize offline")
    silent = next_url(ctx, app, "asked again")
    if silent:
        consent = next_url(ctx, app, "nobody answers the silent request: the consent screen", after=silent)
        if consent:
            ctx.expect(params(silent).get("prompt") == "none" and "prompt" not in params(consent),
                       f"silently, then Google's screen: {params(consent)}")
            browse(consent)
            result(ctx, app, "allowed", "auth.offline", "ok ", DRIVE)
    app.open("gmsfixture://signin")
    app.command("wait 1000")
    tap(ctx, app, "Credential Manager")
    waiting = next_url(ctx, app, "a sign-in waits")
    app.open("gmsfixture://signin/auth")
    app.command("wait 1000")
    tap(ctx, app, "Authorize offline")
    silent = next_url(ctx, app, "a silent request beside it", after=waiting)
    if waiting and silent:
        browse(silent)
        result(ctx, app, "the silent request", "auth.offline", "ok ")
        code, said = browse(waiting)
        ctx.expect(code == 200 and said.startswith("Signed in"), f"the sign-in was still waiting: {code} {said}")
    app.quit()


def forgotten(ctx):
    """With a 3 s limit: a tab nobody answers in is a cancel; a port in use is an error."""
    app = screen(ctx)
    tap(ctx, app, "Credential Manager")
    url = asked_url(app)
    ctx.expect(url is not None, "apksim opened a browser address")
    result(ctx, app, "nobody answers", "signin.credential", USER_CANCELED)
    status(ctx, app, "no answer from the browser in 3 s")
    # The tab answers late: apksim's page is still there to take what the address carries out of it.
    try:
        code, said = browse(url)
        ctx.expect(code == 400 and "already ended" in said, f"a late answer: {code} {said}")
    except OSError as e:
        ctx.expect(False, f"a late answer finds apksim's page: {e}")
    app.command("wait 1000")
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
