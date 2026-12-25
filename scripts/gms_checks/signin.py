"""Google sign-in on the fixture's signin screen: Credential Manager (Google ID, authorized accounts only, nonce, the
Sign in with Google button and its account screen, a hosted domain) and the old GoogleSignIn intent and client, signed
in, with no account, another hosted domain or account name, canceled and failing, revoked, what stays in the slot, and
the ID token's claims and signature against the test key's JWKS (skipped without openssl); on signin/auth, One Tap, the
sign-in and phone number hint intents, saving a password, the authorization API with its consent screen, server auth
codes, GoogleAuthUtil, the account's photo, and that the screens are activities which pause the app's and whose result
survives a rotation; on signin/webauthn, the security key, WebAuthn's options and extensions and a browser's origin; on
signin/keys, saved passwords and passkeys, whose WebAuthn answers are decoded here and whose signatures `openssl` verifies, with the
relying party's assetlinks.json served here (skipped without openssl), and that no password or private key gets into the
log, a recording or a list, the sheets that confirm or choose a saved sign-in, passwords saved on a website, the sites'
files' cache and the public suffix list, account linking; with the simulation off, what baseline-off.txt has.

For the R8 build, whose class names differ (testapks/gms-fixture/build.sh --release):
    scripts/gms-check.py all --only signin --apk testapks/gms-fixture/build/outputs/apk/release/gms-fixture-release.apk"""
import base64
import contextlib
import hashlib
import http.server
import io
import json
import os
from pathlib import Path
import re
import shutil
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.parse
import zipfile

from gms_checks.availability import BASELINE

ROOT = Path(__file__).resolve().parents[2]

EMAIL = "tester@example.com"
CLIENT_ID = "000000000000-gmsfixture-fake.apps.googleusercontent.com"
NONCE = "gms-fixture-nonce"
# Exception types and status codes, not class names: R8 renames those.
NO_CREDENTIAL = "type=android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL"
USER_CANCELED = "type=android.credentials.GetCredentialException.TYPE_USER_CANCELED"
UNKNOWN = "type=android.credentials.GetCredentialException.TYPE_UNKNOWN"
ACCOUNT = ["--no-network", "--google-account", EMAIL + ",Test User"]
# The fixture's passkeys (SignInScreen).
RP_ID = "gmsfixture.example"
USER = b"fixture-user"
PACKAGE = "dev.apksim.gmsfixture"
DRIVE = "https://www.googleapis.com/auth/drive.file"
PHOTO = "https://photos.example/tester.png"
CANCELLED = ["failure resultCode=0 ", " code=16:"]
# What a device's Credential Manager says when the user closes its screen.
CANCELLED_BY_USER = "[16] Cancelled by user."
CREATE_CANCELED = "type=android.credentials.CreateCredentialException.TYPE_USER_CANCELED"
NUMBER = "+15555550100"
DATA_ERROR = "TYPE_DATA_ERROR"
# A DER SubjectPublicKeyInfo of a P-256 key, up to the point.
P256 = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d030107034200")


def press(ctx, app, button, item, *wants):
    """Presses button, checks that the line item logs contains each of wants, and returns that line."""
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    line = app.wait_line(item + " ")
    ctx.expect(line is not None and all(want in line for want in wants), f"{button}: {line}")
    return line


def tap(ctx, app, text):
    """Taps text once it shows: a screen comes up a moment after its request."""
    for _ in range(50):
        answer = app.command("tap-text " + text)
        if not answer.startswith("not found"):
            break
        time.sleep(0.2)
    ctx.expect(not answer.startswith("not found"), f"tapped {text}: {answer}")
    app.command("wait 500")


def screen(ctx, app, button, item, taps, *wants):
    """Presses button, then each of taps ("back" presses Back) on what comes up, and checks the line item logs."""
    app.mark()
    tap(ctx, app, button)
    for text in taps:
        if text == "back":
            # A Back before the screen is up would go to the app's activity and finish it.
            for _ in range(50):
                if app.command("activity").endswith("ScreenActivity"):
                    break
                time.sleep(0.2)
            app.command("wait 500")
            app.command("back")
        else:
            tap(ctx, app, text)
    line = app.wait_line(item + " ")
    ctx.expect(line is not None and all(want in line for want in wants), f"{button} {taps}: {line}")
    return line or ""


def confirm(ctx, app, button, item, *wants, pick="Continue"):
    """As press, for a saved password or passkey: the sheet comes up first, and pick on it answers."""
    return screen(ctx, app, button, item, [pick], *wants)


def value(line, name):
    found = re.search(rf" {name}=(\S+)", line)
    return found.group(1) if found else None


def status(ctx, app, *wants):
    answer = app.command("gms signin")
    ctx.expect(all(want in answer for want in wants), f"`gms signin` has {wants}: {answer}")


def command(ctx, app, line):
    answer = app.command(line)
    ctx.expect(answer == "ok", f"{line}: {answer}")


def open_screen(ctx, options, fresh=True, screen="signin"):
    app = ctx.launch(options, fresh=fresh)
    app.open("gmsfixture://" + screen)
    app.command("wait 1000")
    return app


def both(ctx, app, case, credential, legacy):
    """Presses both sign-in buttons, setting `gms signin next` before each, and checks what each logs."""
    for button, item, wants in (("Credential Manager", "signin.credential", credential),
                                ("GoogleSignIn", "signin.legacy", legacy)):
        if case:
            command(ctx, app, "gms signin next " + case)
        press(ctx, app, button, item, *wants)


def der(tag, body):
    size = len(body).to_bytes((len(body).bit_length() + 7) // 8 or 1, "big")
    return bytes([tag]) + (size if len(body) < 128 else bytes([0x80 | len(size)]) + size) + body


def public_spki(jwk):
    """The JWK's RSA key as a SubjectPublicKeyInfo, which `verifies` takes."""
    def integer(value):
        raw = unb64(value)
        return der(2, (b"\0" if raw[0] & 0x80 else b"") + raw)

    rsa_encryption = bytes.fromhex("300d06092a864886f70d0101010500")
    return der(0x30, rsa_encryption + der(3, b"\0" + der(0x30, integer(jwk["n"]) + integer(jwk["e"]))))


def secrets_hidden(ctx):
    """A link that names a server client ID, as a real run's does, keeps tokens and the account out of the log, for the
    rest of the process too; secrets=plain on it leaves them in."""
    app = open_screen(ctx, ACCOUNT, screen="signin?serverClientId=" + CLIENT_ID)
    line = press(ctx, app, "Credential Manager", "signin.credential", "chars in files/secrets/")
    ctx.expect(EMAIL not in line, f"no account name in the log: {line}")
    app.open("gmsfixture://signin")  # a link without it: still hidden
    app.command("wait 1000")
    line = press(ctx, app, "GoogleSignIn", "signin.legacy", "chars in files/secrets/")
    ctx.expect(EMAIL not in line, f"nor in the legacy sign-in's line: {line}")
    app.mark()
    app.command("tap-text Print ID token")
    line = app.wait_line("signin.token ") or ""
    ctx.expect("chars in files/secrets/" in line and "eyJ" not in line, f"no token in the log: {line[:120]}")
    data = Path(os.environ.get("APKSIM_HOME") or ROOT / "work") / "cache" / "data" / "dev.apksim.gmsfixture"
    files = [f for f in data.glob("*/files/secrets/*") if f.is_file()]
    modes = {f.stat().st_mode & 0o777 for f in files} | {f.parent.stat().st_mode & 0o777 for f in files}
    ctx.expect(files and modes == {0o600, 0o700}, f"{len(files)} files, the user's alone: {[oct(m) for m in modes]}")
    plain = open_screen(ctx, ACCOUNT, screen=f"signin?serverClientId={CLIENT_ID}&secrets=plain")
    press(ctx, plain, "Credential Manager", "signin.credential", "ok id=" + EMAIL)


def token(ctx, app):
    """A token's RS256 signature against `gms signin jwks`, which is what `apksim gms-jwks` prints."""
    app.mark()
    app.command("tap-text Print ID token")
    line = app.wait_line("signin.token ") or ""
    if not ctx.expect(" token=" in line, f"an ID token: {line[:120]}"):
        return
    header, claims, signature = line.split(" token=")[1].split(".")
    signed = (header + "." + claims).encode()
    header, claims, signature = json.loads(unb64(header)), json.loads(unb64(claims)), unb64(signature)
    answer = app.command("gms signin jwks")
    keys = [key for key in json.loads(answer)["keys"] if key["kid"] == header.get("kid")]
    if not ctx.expect(header.get("alg") == "RS256" and len(keys) == 1, f"the JWKS has the token's kid: {header} {answer}"):
        return
    if shutil.which("openssl"):
        spki = public_spki(keys[0])
        ctx.expect(verifies(spki, signature, signed), "the token's signature verifies with the JWKS key")
        ctx.expect(not verifies(spki, signature, signed + b"x"), "a changed token does not verify")
    else:
        print("skip signin: no openssl on PATH, so the token's signature is not verified")
    ctx.expect(claims["iss"] == "https://accounts.google.com" and claims["aud"] == CLIENT_ID
               and claims["nonce"] == NONCE and claims["exp"] - claims["iat"] == 3600
               and claims["hd"] == "example.com" and "picture" not in claims, f"its claims: {claims}")
    command_line = subprocess.run([str(ROOT / "apksim"), "gms-jwks"], capture_output=True, text=True, timeout=60)
    ctx.expect(command_line.stdout.strip() == answer,
               f"`apksim gms-jwks` prints the same: {command_line.stdout}{command_line.stderr}")
    config = os.environ.get("APKSIM_CONFIG_DIR") or os.path.join(
        os.environ.get("XDG_CONFIG_HOME") or os.path.expanduser("~/.config"), "apksim")
    mode = os.stat(os.path.join(config, "gms-signin-key.pem")).st_mode & 0o777
    ctx.expect(mode == 0o600, f"the key file is its user's alone: {mode:o}")


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)
        chooser(ctx)
        one_tap(ctx)
        intents(ctx)
        authorization(ctx)
        screens(ctx)
        linking(ctx)
        if shutil.which("openssl"):
            with Site() as site:
                keys(ctx, site)
                webauthn(ctx, site)
                sheets(ctx, site)
                websites(ctx, site)
                refusals(ctx, site)
                requests(ctx, site)
                secrets(ctx, site)
        else:
            print("skip signin: no openssl on PATH, so no assetlinks.json is served and passkeys are not checked")


def off(ctx):
    """No credential provider: Credential Manager's request is never answered, GoogleSignIn fails as before."""
    app = open_screen(ctx, ["--no-network"])
    app.command("tap-text Credential Manager")
    app.command("tap-text GoogleSignIn")
    app.wait_line("signin.legacy ")
    app.command("wait 2000")

    def unnamed(lines):
        return sorted(re.sub(r"\S+ code=", "code=", line) for line in lines)

    lines = unnamed("signin: " + line for line in app.lines())
    baseline = unnamed(line for line in BASELINE.read_text().splitlines() if line.startswith("signin: "))
    ctx.expect(lines == baseline, f"the screen logs what it did without the simulation: {lines}")


def sim(ctx):
    signed_in = ["ok id=" + EMAIL]
    legacy_in = ["ok resultCode=-1 email=" + EMAIL]
    canceled = ["failure resultCode=0 ", " code=12501:"]
    invalid_account = ["failure resultCode=0 ", " code=5:"]
    sign_in_required = ["failure ", " code=4:"]

    app = open_screen(ctx, ACCOUNT)
    press(ctx, app, "Revoke access", "signin.revoke", *sign_in_required)  # nothing to revoke
    press(ctx, app, "Authorized accounts", "signin.authorized", NO_CREDENTIAL)  # never signed in yet
    press(ctx, app, "Silent sign-in", "signin.silent", "failure ", " code=4:")  # nothing saved: the service answers
    both(ctx, app, None, signed_in, legacy_in)
    status(ctx, app, "serverClientId=" + CLIENT_ID, "idToken=true", "(fake ID token)", "ID tokens are fake")
    press(ctx, app, "Authorized accounts", "signin.authorized", *signed_in)
    press(ctx, app, "Nonce", "signin.nonce", "ok id=" + EMAIL + " nonce=" + NONCE)
    status(ctx, app, "nonce=" + NONCE, "(fake ID token)")
    token(ctx, app)
    secrets_hidden(ctx)

    # The library's saved account answers silently; signOut forgets it.
    press(ctx, app, "Silent sign-in", "signin.silent", "ok email=" + EMAIL)
    press(ctx, app, "Sign out", "signin.signout", "ok last=none")
    press(ctx, app, "Silent sign-in", "signin.silent", "failure ", " code=4:")

    # A hosted domain and an account name the account does not have: no sign-in.
    press(ctx, app, "Hosted domain", "signin.domain", NO_CREDENTIAL)
    status(ctx, app, "hostedDomain=corp.example", "not in the hosted domain corp.example")
    # The account screen offers no account outside the domain, and backing out of it cancels.
    screen(ctx, app, "Sign in with Google", "signin.button", ["back"], USER_CANCELED, CANCELLED_BY_USER)
    # With a hosted domain and no account in it, both go straight to adding one.
    screen(ctx, app, "Hosted GoogleSignIn", "signin.legacy", ["back"], *canceled)
    app.mark()
    tap(ctx, app, "Hosted GoogleSignIn")
    tap(ctx, app, "Email address")
    app.command("type added@corp.example")
    tap(ctx, app, "Add account")
    line = app.wait_line("signin.legacy ")
    ctx.expect(line is not None and "ok resultCode=-1 email=added@corp.example" in line, f"an added account: {line}")
    command(ctx, app, f"gms signin account {EMAIL} Test User")
    press(ctx, app, "Domain GoogleSignIn", "signin.legacy", *invalid_account)
    status(ctx, app, "account=someone@corp.example", "invalid account (no account someone@corp.example)")
    command(ctx, app, "gms signin account other@corp.example")
    press(ctx, app, "Hosted domain", "signin.domain", "ok id=other@corp.example")
    screen(ctx, app, "Sign in with Google", "signin.button", ["other@corp.example"],
           "ok id=other@corp.example nonce=" + NONCE)
    press(ctx, app, "Hosted GoogleSignIn", "signin.legacy", "ok resultCode=-1 email=other@corp.example")
    press(ctx, app, "Domain GoogleSignIn", "signin.legacy", *invalid_account)  # the domain, but not the name
    command(ctx, app, "gms signin account someone@corp.example")
    press(ctx, app, "Domain GoogleSignIn", "signin.legacy", "ok resultCode=-1 email=someone@corp.example")
    command(ctx, app, f"gms signin account {EMAIL} Test User")

    # revokeAccess forgets which accounts have signed in to the app.
    press(ctx, app, "Revoke access", "signin.revoke", "signin.revoke ok")
    status(ctx, app, "google-sign-in revokeAccess -> ok")
    press(ctx, app, "Revoke access", "signin.revoke", *sign_in_required)  # already revoked
    press(ctx, app, "Silent sign-in", "signin.silent", "failure ", " code=4:")
    press(ctx, app, "Authorized accounts", "signin.authorized", NO_CREDENTIAL)
    both(ctx, app, None, signed_in, legacy_in)
    press(ctx, app, "Authorized accounts", "signin.authorized", *signed_in)

    both(ctx, app, "cancel", [USER_CANCELED, CANCELLED_BY_USER], canceled)
    both(ctx, app, "error 7", [UNKNOWN, "error 7"], ["failure resultCode=0 ", " code=7:"])
    # `next` answered one request each: the account signs in again.
    both(ctx, app, None, signed_in, legacy_in)
    command(ctx, app, "gms signin account none")
    both(ctx, app, None, [NO_CREDENTIAL], canceled)
    press(ctx, app, "Domain GoogleSignIn", "signin.legacy", *invalid_account)
    command(ctx, app, "gms signin account other@example.com Other")
    other = ["ok id=other@example.com"], ["ok resultCode=-1 email=other@example.com"]
    both(ctx, app, None, *other)
    app.quit()

    # The same slot keeps that the account signed in to this app; --google-account wins over the account chosen above.
    app = open_screen(ctx, ACCOUNT, fresh=False)
    press(ctx, app, "Authorized accounts", "signin.authorized", *signed_in)
    status(ctx, app, "google account " + EMAIL + " (Test User)")
    app.quit()

    # No --google-account: the account `gms signin account` last chose.
    app = open_screen(ctx, ["--no-network"], fresh=False)
    both(ctx, app, None, *other)
    command(ctx, app, "gms signin account none")
    both(ctx, app, None, [NO_CREDENTIAL], canceled)
    app.quit()
    app = open_screen(ctx, ["--no-network"], fresh=False)
    both(ctx, app, None, [NO_CREDENTIAL], canceled)
    command(ctx, app, f"gms signin account {EMAIL}")
    app.quit()

    # --fresh empties it: no chosen account, and no account has signed in.
    app = open_screen(ctx, ["--no-network"])
    both(ctx, app, None, [NO_CREDENTIAL], canceled)
    command(ctx, app, f"gms signin account {EMAIL}")
    press(ctx, app, "Authorized accounts", "signin.authorized", NO_CREDENTIAL)
    app.quit()


def chooser(ctx):
    """"Sign in with Google"'s account screen: with and without an account, adding one, and `gms signin next`."""
    app = open_screen(ctx, ["--no-network"])
    screen(ctx, app, "Google button", "signin.siwg", ["back"], USER_CANCELED)
    status(ctx, app, "google account none", "canceled")
    screen(ctx, app, "Google button", "signin.siwg", ["Use another account", "Add account", "back"], USER_CANCELED)
    app.mark()
    tap(ctx, app, "Google button")
    tap(ctx, app, "Use another account")
    tap(ctx, app, "Email address")
    app.command("type added@example.com")
    tap(ctx, app, "Add account")
    line = app.wait_line("signin.siwg ")
    ctx.expect(line is not None and "ok id=added@example.com nonce=" + NONCE in line, f"an added account: {line}")
    status(ctx, app, "google account added@example.com")
    screen(ctx, app, "Google button", "signin.siwg", ["added@example.com"], "ok id=added@example.com")
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Google button", "signin.siwg", "ok id=added@example.com")  # without the screen
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Google button", "signin.siwg", USER_CANCELED)
    command(ctx, app, "gms signin next error 7")
    press(ctx, app, "Google button", "signin.siwg", UNKNOWN, "error 7")
    app.quit()


def one_tap(ctx):
    app = open_screen(ctx, ["--no-network"], screen="signin/auth")
    failed = " code=16: 16: Cannot find a matching credential."
    press(ctx, app, "One Tap Google", "onetap.google", failed)
    command(ctx, app, f"gms signin account {EMAIL} Test User {PHOTO}")
    status(ctx, app, f"google account {EMAIL} (Test User) photo {PHOTO}")
    press(ctx, app, "One Tap authorized", "onetap.authorized", failed)
    signed_in = ["ok id=" + EMAIL, "name=Test User", "photo=" + PHOTO, "nonce=one-tap-nonce", "hd=example.com"]
    press(ctx, app, "One Tap Google", "onetap.google", *signed_in)
    press(ctx, app, "One Tap authorized", "onetap.authorized", *signed_in)
    confirm(ctx, app, "One Tap", "onetap.all", *signed_in)  # a request for saved sign-ins too: the sheet
    press(ctx, app, "One Tap password", "onetap.password", failed)
    command(ctx, app, "gms signin password add fixture-user fixture-password")
    confirm(ctx, app, "One Tap password", "onetap.password", "ok id=fixture-user password=fixture-password")
    screen(ctx, app, "One Tap password", "onetap.password", ["back"], *CANCELLED)
    confirm(ctx, app, "One Tap", "onetap.all", "ok id=fixture-user password=fixture-password",
            pick="fixture-user (password)")
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "One Tap Google", "onetap.google", *CANCELLED)
    command(ctx, app, "gms signin next error 7")
    press(ctx, app, "One Tap Google", "onetap.google",
          "failure ", " code=7:")
    press(ctx, app, "One Tap sign out", "onetap.signout", "ok")
    command(ctx, app, "gms signin account plain@gmail.com")
    press(ctx, app, "One Tap Google", "onetap.google", "ok id=plain@gmail.com", "hd=none", "photo=null")
    app.quit()


def intents(ctx):
    """The sign-in intent's account screen, the phone number hint and Identity's saving of a password."""
    app = open_screen(ctx, ["--no-network"], screen="signin/auth")
    screen(ctx, app, "Sign-in intent", "intent.signin", ["back"], *CANCELLED)
    app.mark()
    tap(ctx, app, "Sign-in intent")
    tap(ctx, app, "Use another account")
    tap(ctx, app, "Email address")
    app.command("type " + EMAIL)
    tap(ctx, app, "Add account")
    line = app.wait_line("intent.signin ") or ""
    ctx.expect(line.startswith("intent.signin ok id=" + EMAIL) and "nonce=intent-nonce" in line, f"signed in: {line}")

    press(ctx, app, "Phone hint", "intent.phone", "failure ", "code=16:", "No phone number is found on this device.")
    command(ctx, app, "gms signin phone " + NUMBER)
    status(ctx, app, "phone " + NUMBER)
    screen(ctx, app, "Phone hint", "intent.phone", ["back"], *CANCELLED)
    screen(ctx, app, "Phone hint", "intent.phone", [NUMBER], "intent.phone ok number=" + NUMBER)
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Phone hint", "intent.phone", "ok number=" + NUMBER)  # without the screen
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Sign-in intent", "intent.signin", "ok id=" + EMAIL)
    command(ctx, app, "gms signin phone none")

    screen(ctx, app, "Identity save password", "save.password", ["Never"], "resultCode=0")
    press(ctx, app, "One Tap password", "onetap.password", "failure ")
    screen(ctx, app, "Identity save password", "save.password", ["Save"], "resultCode=-1")
    confirm(ctx, app, "One Tap password", "onetap.password", "ok id=identity-user password=identity-password")
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Identity save password", "save.password", "resultCode=0")
    app.quit()


def screens(ctx):
    """A consent or account screen is an activity of its own: the app's is paused under it, its ActivityLifecycleCallbacks
    do not hear of it, and the answer reaches the app after a rotation while it is up."""
    app = open_screen(ctx, ACCOUNT, screen="signin/auth")
    press(ctx, app, "Watch lifecycle", "lifecycle", "watching")
    app.mark()
    tap(ctx, app, "Authorize")
    line = app.wait_line("lifecycle paused ")
    ctx.expect(line == "lifecycle paused MainActivity", f"the app's activity is paused: {line}")
    shown = app.command("activity")
    ctx.expect(shown.endswith("ScreenActivity"), f"the screen is an activity: {shown}")
    answer = app.command("rotate left")
    ctx.expect(answer.startswith("ok, "), f"rotate left: {answer}")
    app.command("wait 1500")
    tap(ctx, app, "Allow")
    line = app.wait_line("auth.drive ") or ""
    ctx.expect(line.startswith("auth.drive ok token=ya29.apksim-"), f"the consent's answer after a rotation: {line}")
    shown = app.command("activity")
    ctx.expect(shown.endswith(".MainActivity"), f"the screen is gone: {shown}")
    heard = [line for line in app.lines() if line.startswith("lifecycle ")]
    ctx.expect(not any("ScreenActivity" in line for line in heard), f"the app does not hear of the screen: {heard}")
    app.mark()
    tap(ctx, app, "Sign-in intent")
    ctx.expect(app.command("activity").endswith("ScreenActivity"), "the account screen")
    answer = app.command("rotate portrait")
    ctx.expect(answer.startswith("ok, "), f"rotate portrait: {answer}")
    app.command("wait 1500")
    tap(ctx, app, EMAIL)
    line = app.wait_line("intent.signin ") or ""
    ctx.expect(line.startswith("intent.signin ok id=" + EMAIL), f"the account after a rotation: {line}")
    app.mark()
    tap(ctx, app, "Sign-in intent")
    app.command("wait 500")
    answer = app.command("process-death")
    ctx.expect(answer.startswith("ok, "), f"process-death: {answer}")
    app.command("wait 1500")
    tap(ctx, app, EMAIL)
    line = app.wait_line("intent.signin ") or ""
    ctx.expect(line.startswith("intent.signin ok id=" + EMAIL), f"the account after a process death: {line}")
    app.quit()


def linking(ctx):
    """Account linking: Google's consent screen, then the app's own, whose code completes it; and the screens are not
    among the app's activities."""
    app = open_screen(ctx, ACCOUNT, screen="signin/auth")
    screen(ctx, app, "Link account", "link", ["Agree and continue", "Allow linking"], "resultCode=-1")
    status(ctx, app, "account-linking serviceId=fixture-service scopes=profile.read -> linked")
    listed = press(ctx, app, "List activities", "activities", "MainActivity", "LinkConsentActivity")
    ctx.expect("ScreenActivity" not in listed, f"the screens are not the app's: {listed}")
    screen(ctx, app, "Link account", "link", ["Cancel"], "resultCode=0")
    screen(ctx, app, "Link account", "link", ["back"], "resultCode=0")
    screen(ctx, app, "Link account", "link", ["Agree and continue", "Refuse linking"], "resultCode=0")
    command(ctx, app, "gms signin consent deny")
    press(ctx, app, "Link account", "link", "resultCode=0")
    command(ctx, app, "gms signin consent allow")
    screen(ctx, app, "Link account", "link", ["Allow linking"], "resultCode=-1")
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Link account", "link", "resultCode=0")
    # A rotation while the app's consent screen is over Google's.
    app.mark()
    tap(ctx, app, "Link account")
    tap(ctx, app, "Agree and continue")
    app.command("wait 1000")
    answer = app.command("rotate left")
    ctx.expect(answer.startswith("ok, "), f"rotate left: {answer}")
    app.command("wait 1500")
    tap(ctx, app, "Allow linking")
    line = app.wait_line("link ") or ""
    ctx.expect(line == "link resultCode=-1", f"linked after a rotation: {line}")
    app.quit()


def authorization(ctx):
    """AuthorizationClient, GoogleSignIn's server auth code and GoogleAuthUtil, over the same grants."""
    app = open_screen(ctx, ["--no-network", "--google-account", f"{EMAIL},Test User,{PHOTO}"], screen="signin/auth")
    screen(ctx, app, "Authorize", "auth.drive", ["Deny"], *CANCELLED)
    granted = screen(ctx, app, "Authorize", "auth.drive", ["Allow"], "ok token=ya29.apksim-", "code=null",
                     f"scopes={DRIVE} ")
    token = value(granted, "token")
    press(ctx, app, "Authorize", "auth.drive", f"token={token} ")
    press(ctx, app, "Clear access token", "auth.clear", "ok")
    cleared = press(ctx, app, "Authorize", "auth.drive", "ok token=ya29.apksim-")
    ctx.expect(value(cleared, "token") != token, "a cleared access token is not given again")

    offline = press(ctx, app, "Authorize offline", "auth.offline", "code=4/apksim-")
    code = value(offline, "code")
    press(ctx, app, "Authorize offline", "auth.offline", f"code={code} ")
    server = press(ctx, app, "Server auth code", "legacy.code", "ok email=" + EMAIL, "photo=" + PHOTO)
    ctx.expect(value(server, "code") == code, f"GoogleSignIn's code is the same account and client's: {code}")

    press(ctx, app, "Revoke authorization", "auth.revoke", "ok")
    command(ctx, app, "gms signin consent deny")
    status(ctx, app, "next consent deny")
    press(ctx, app, "Authorize", "auth.drive", *CANCELLED)
    command(ctx, app, "gms signin consent allow")
    again = press(ctx, app, "Authorize", "auth.drive", "ok token=")
    ctx.expect(value(again, "token") != token, "a cleared access token is not given again after revokeAccess either")
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Authorize", "auth.drive", *CANCELLED)
    command(ctx, app, "gms signin next error 7")
    press(ctx, app, "Authorize", "auth.drive", "failure ", " code=7:")
    press(ctx, app, "Authorize basic", "auth.basic", "ok token=", f"email={EMAIL}")  # the email scope gives the address

    press(ctx, app, "Revoke authorization", "auth.revoke", "ok")
    app.mark()
    tap(ctx, app, "AuthUtil token")
    line = app.wait_line("util.token recoverable ")
    ctx.expect(line == "util.token recoverable NeedPermission", f"getToken before consent: {line}")
    app.mark()
    tap(ctx, app, "Allow")
    line = app.wait_line("util.token ") or ""
    ctx.expect(line.startswith("util.token ok token=ya29.apksim-"), f"getToken after consent: {line}")
    util = value(line, "token")
    press(ctx, app, "Authorize", "auth.drive", f"token={util} ")
    press(ctx, app, "AuthUtil clear", "util.clear", "ok")
    again = press(ctx, app, "AuthUtil token", "util.token", "ok token=ya29.apksim-")
    ctx.expect(value(again, "token") != util, "a token cleared by GoogleAuthUtil is not given again")
    id_token = value(press(ctx, app, "AuthUtil ID token", "util.idtoken", "ok token="), "token") or "..."
    claims = json.loads(unb64(id_token.split(".")[1]) or b"{}")
    ctx.expect(claims.get("aud") == CLIENT_ID and claims.get("picture") == PHOTO, f"an audience's ID token: {claims}")
    status(ctx, app, "GoogleAuthUtil scope=audience:")
    app.quit()

    # No account: the screen asks for one before the consent.
    app = open_screen(ctx, ["--no-network"], screen="signin/auth")
    screen(ctx, app, "Authorize", "auth.drive", ["back"], *CANCELLED)
    app.mark()
    tap(ctx, app, "Authorize")
    tap(ctx, app, "Use another account")
    tap(ctx, app, "Email address")
    app.command("type " + EMAIL)
    tap(ctx, app, "Add account")
    tap(ctx, app, "Allow")
    line = app.wait_line("auth.drive ") or ""
    ctx.expect(line.startswith("auth.drive ok token=ya29.apksim-") and "email=null" in line, f"added: {line}")
    status(ctx, app, "google account " + EMAIL)
    app.quit()


class Site:
    """The fixture's relying party: https://gmsfixture.example/.well-known/assetlinks.json on a server of this computer,
    with a certificate made by openssl, which the instance is told to reach and trust."""

    def __enter__(self):
        self.folder = tempfile.TemporaryDirectory()
        self.cert, key = (str(Path(self.folder.name) / name) for name in ("cert.pem", "key.pem"))
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=" + RP_ID,
                        "-addext", "subjectAltName=DNS:" + RP_ID, "-keyout", key, "-out", self.cert],
                       check=True, capture_output=True)
        self.statements = []
        self.cache = "no-store"
        self.status, self.type = 200, "application/json"  # assetlinks.json's answer
        self.files = {}  # other paths: (status, statements)
        site = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                main = self.path == "/.well-known/assetlinks.json"
                status, statements = (site.status, site.statements) if main else site.files.get(self.path, (404, []))
                body = json.dumps(statements).encode()
                self.send_response(status)
                if 300 <= status < 400:
                    self.send_header("Location", "/moved.json")
                self.send_header("Content-Type", site.type if main else "application/json")
                self.send_header("Cache-Control", site.cache)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(self.cert, key)
        self.server.socket = context.wrap_socket(self.server.socket, server_side=True)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.options = ["--network-host", f"{RP_ID}=127.0.0.1:{self.server.server_port}", "--network-trust", self.cert]
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
        self.folder.cleanup()

    def list(self, fingerprint, package=PACKAGE):
        self.statements = [{"relation": ["delegate_permission/common.get_login_creds"],
                            "target": {"namespace": "android_app", "package_name": package,
                                       "sha256_cert_fingerprints": [fingerprint]}}]


def vouch(ctx, app, site):
    """A passkey is refused while the site does not list the app; the log says what to list, which the site then does.
    Returns the certificate's SHA-256."""
    site.statements = []
    press(ctx, app, "Create passkey", "signin.register", "failure ", DATA_ERROR, "RP ID cannot be validated.")
    logged = next((line for line in app.output if "does not give delegate_permission" in line), "")
    found = re.search(rf"to {PACKAGE} with SHA-256 ([0-9A-F:]+)", logged)
    ctx.expect(found is not None, f"the log says what the site has to list: {logged}")
    fingerprint = found.group(1) if found else "00"
    site.list(fingerprint, "com.example.other")
    press(ctx, app, "Create passkey", "signin.register", "failure ", DATA_ERROR)
    site.list(fingerprint)
    return fingerprint


def b64(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def unb64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def cbor(data, at=0):
    """The CBOR item at `at` and where it ends: the integers, strings and maps of WebAuthn."""
    major, info = data[at] >> 5, data[at] & 31
    at += 1
    if info in (24, 25):
        size = info - 23
        info, at = int.from_bytes(data[at:at + size], "big"), at + size
    elif info > 23:
        raise ValueError("CBOR length")
    if major == 0:
        return info, at
    if major == 1:
        return -1 - info, at
    if major in (2, 3):
        value = data[at:at + info]
        return value if major == 2 else value.decode(), at + info
    if major == 5:
        entries = {}
        for _ in range(info):
            key, at = cbor(data, at)
            entries[key], at = cbor(data, at)
        return entries, at
    raise ValueError("CBOR type")


def verifies(spki, signature, signed):
    """Whether openssl verifies signature, ES256's or RS256's, over signed with the public key."""
    with tempfile.TemporaryDirectory() as folder:
        key, sig, data = (Path(folder) / name for name in ("key.pem", "signature", "data"))
        key.write_text("-----BEGIN PUBLIC KEY-----\n" + base64.encodebytes(spki).decode() + "-----END PUBLIC KEY-----\n")
        sig.write_bytes(signature)
        data.write_bytes(signed)
        return subprocess.run(["openssl", "dgst", "-sha256", "-verify", str(key), "-signature", str(sig), str(data)],
                              capture_output=True).returncode == 0


def registration(ctx, line):
    """Checks a registration's answer as a relying party would; returns the credential ID, public key and origin."""
    origin = re.search(r" origin=(\S+) json=", line).group(1)
    answer = json.loads(line.split(" json=", 1)[1])
    response = answer["response"]
    client = json.loads(unb64(response["clientDataJSON"]))
    ctx.expect(client == {"type": "webauthn.create", "challenge": b64(b"gms-fixture-register"), "origin": origin},
               f"registration clientDataJSON: {client}")
    encoded = unb64(response["attestationObject"])
    attestation, end = cbor(encoded)
    data = attestation["authData"]
    ctx.expect(end == len(encoded) and attestation["fmt"] == "none" and attestation["attStmt"] == {}
               and data == unb64(response["authenticatorData"]), "attestation \"none\" with the authenticatorData")
    ctx.expect(data[:32] == hashlib.sha256(RP_ID.encode()).digest() and data[32] == 0x5D and data[33:37] == bytes(4)
               and data[37:53] == bytes(16), f"rpIdHash, flags UP|UV|BE|BS|AT, signCount 0, AAGUID 0: {data[:53].hex()}")
    after_id = 55 + int.from_bytes(data[53:55], "big")
    credential = answer["id"]
    ctx.expect(data[55:after_id] == unb64(credential) and answer["rawId"] == credential
               and answer["type"] == "public-key", f"credential ID {credential}")
    cose, end = cbor(data, after_id)
    ctx.expect(end == len(data) and (cose[1], cose[3], cose[-1], len(cose[-2]), len(cose[-3])) == (2, -7, 1, 32, 32),
               f"COSE ES256 public key: {cose}")
    spki = P256 + b"\x04" + cose[-2] + cose[-3]
    ctx.expect(spki == unb64(response["publicKey"]) and response["publicKeyAlgorithm"] == -7,
               "publicKey is the COSE key")
    return credential, spki, origin


def assertion(ctx, line, credential, spki, origin):
    """Checks a passkey sign-in's answer as a relying party that has the registration would."""
    answer = json.loads(line.split(" json=", 1)[1])
    response = answer["response"]
    encoded = unb64(response["clientDataJSON"])
    client = json.loads(encoded)
    data = unb64(response["authenticatorData"])
    ctx.expect(answer["id"] == credential and response["userHandle"] == b64(USER), "the registered credential and user")
    ctx.expect(client == {"type": "webauthn.get", "challenge": b64(b"gms-fixture-sign-in"), "origin": origin},
               f"sign-in clientDataJSON: {client}")
    ctx.expect(data == hashlib.sha256(RP_ID.encode()).digest() + b"\x1d" + bytes(4),
               f"rpIdHash, flags UP|UV|BE|BS, signCount 0: {data.hex()}")
    signature = unb64(response["signature"])
    signed = data + hashlib.sha256(encoded).digest()
    ctx.expect(verifies(spki, signature, signed), "openssl verifies the signature")
    ctx.expect(not verifies(spki, signature, signed + b"."), "openssl refuses it over other data")


def keys(ctx, site):
    saved = ["ok id=fixture-user password=fixture-password"]
    online = ["--google-account", EMAIL + ",Test User", *site.options]

    app = open_screen(ctx, online, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    confirm(ctx, app, "Save password", "signin.save", "ok type=android.credentials.TYPE_PASSWORD_CREDENTIAL")
    confirm(ctx, app, "Get password", "signin.password", *saved)
    answer = app.command("gms signin password list")
    ctx.expect(answer == "fixture-user ********", f"`gms signin password list` masks the password: {answer}")
    command(ctx, app, "gms signin password add other-user other-secret")
    confirm(ctx, app, "Get password", "signin.password", "ok id=other-user password=other-secret",
            pick="other-user (password)")
    command(ctx, app, "gms signin password remove other-user")
    confirm(ctx, app, "Get password", "signin.password", *saved)
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Get password", "signin.password", USER_CANCELED)

    fingerprint = vouch(ctx, app, site)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)
    line = confirm(ctx, app, "Create passkey", "signin.register", "ok origin=android:apk-key-hash:")
    passkey = registration(ctx, line)
    origin = "android:apk-key-hash:" + b64(bytes.fromhex(fingerprint.replace(":", "")))
    ctx.expect(passkey[2] == origin, f"the origin is the listed certificate's: {passkey[2]} {origin}")
    assertion(ctx, confirm(ctx, app, "Get passkey", "signin.passkey", "ok json="), *passkey)
    press(ctx, app, "Create passkey again", "signin.again", "failure ", "TYPE_INVALID_STATE_ERROR")
    press(ctx, app, "Unknown passkey", "signin.unknown", NO_CREDENTIAL)
    press(ctx, app, "Other site passkey", "signin.other", DATA_ERROR)  # a site that cannot be reached
    answer = app.command("gms signin passkey list")
    ctx.expect(answer == f"{RP_ID} fixture-user {passkey[0]}", f"`gms signin passkey list`: {answer}")
    # The same passkey through One Tap, as JSON and as the old options; a site that stops listing the app ends both.
    app.open("gmsfixture://signin/auth")
    app.command("wait 1000")
    for button, item in (("One Tap passkey", "onetap.passkey"), ("One Tap old passkey", "onetap.old")):
        assertion(ctx, confirm(ctx, app, button, item, "ok id=", "json="), *passkey)
    site.statements = []
    press(ctx, app, "One Tap passkey", "onetap.passkey", "failure ", "code=16:")
    app.open("gmsfixture://signin/keys")
    app.command("wait 1000")
    press(ctx, app, "Get passkey", "signin.passkey", "failure ", DATA_ERROR)
    site.list(fingerprint)
    app.quit()

    # Kept in the slot; with the site out of reach, a passkey made while it listed the app still signs, and no new one is
    # made.
    app = open_screen(ctx, ACCOUNT, fresh=False, screen="signin/keys")
    confirm(ctx, app, "Get password", "signin.password", *saved)
    assertion(ctx, confirm(ctx, app, "Get passkey", "signin.passkey", "ok json="), *passkey)
    press(ctx, app, "Create passkey", "signin.register", "failure ", DATA_ERROR)
    app.quit()

    # --fresh empties it, and so do the clear commands.
    app = open_screen(ctx, online, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)
    confirm(ctx, app, "Save password", "signin.save", "ok type=")
    confirm(ctx, app, "Create passkey", "signin.register", "ok origin=")
    command(ctx, app, "gms signin password clear")
    command(ctx, app, "gms signin passkey clear")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)


def made(ctx, app, button, create=None, get=None, origin=None, client_data=None):
    """Opens signin/webauthn with these requests and presses button; the answer's JSON, or the failure's line."""
    query = {name: json.dumps(request) for name, request in (("create", create), ("get", get)) if request}
    query.update({name: value for name, value in (("origin", origin), ("clientData", client_data)) if value})
    app.open("gmsfixture://signin/webauthn?" + urllib.parse.urlencode(query, quote_via=urllib.parse.quote))
    app.command("wait 1000")
    command(ctx, app, "gms signin next ok")  # without the sheet; a sign-in takes the newest passkey
    line = press(ctx, app, button, "webauthn.create" if create else "webauthn.get")
    return json.loads(line.split(" json=", 1)[1]) if " json=" in line else line


def creation(extensions=None, **selection):
    return {"rp": {"id": RP_ID, "name": "Fixture"}, "user": {"id": b64(USER), "name": "fixture-user"},
            "challenge": b64(b"challenge"), "pubKeyCredParams": [{"type": "public-key", "alg": -7}],
            "authenticatorSelection": selection, "extensions": extensions or {}}


def request(*ids, verification=None, extensions=None):
    wanted = {"rpId": RP_ID, "challenge": b64(b"challenge"), "extensions": extensions or {},
              "allowCredentials": [{"type": "public-key", "id": i} for i in ids]}
    if verification:
        wanted["userVerification"] = verification
    return wanted


def flags(answer):
    """authenticatorData's flags and signature counter."""
    data = unb64(answer["response"]["authenticatorData"])
    return data[32], int.from_bytes(data[33:37], "big")


def signed(ctx, answer, spki):
    response = answer["response"]
    over = unb64(response["authenticatorData"]) + hashlib.sha256(unb64(response["clientDataJSON"])).digest()
    ctx.expect(verifies(spki, unb64(response["signature"]), over), "openssl verifies the signature")


def webauthn(ctx, site):
    """The device's and a security key's passkeys: authenticatorSelection, the extensions and a browser's origin."""
    app = open_screen(ctx, ["--google-account", EMAIL, *site.options], screen="signin/keys")
    vouch(ctx, app, site)
    salt = {"eval": {"first": b64(b"salt")}}

    # The device's: verified, synced, with credProps, largeBlob and prf.
    answer = made(ctx, app, "Create", create=creation(
        {"credProps": True, "largeBlob": {"support": "required"}, "prf": salt},
        authenticatorAttachment="platform", requireResidentKey=True, userVerification="required"))
    device, spki, results = answer["id"], unb64(answer["response"]["publicKey"]), answer["clientExtensionResults"]
    prf = results.get("prf", {}).get("results")
    ctx.expect(answer["authenticatorAttachment"] == "platform" and answer["response"]["transports"] == ["internal"]
               and flags(answer) == (0x5D, 0), f"a platform passkey: {answer}")
    ctx.expect(results == {"credProps": {"rk": True}, "largeBlob": {"supported": True},
                           "prf": {"enabled": True, "results": prf}} and len(unb64(prf["first"])) == 32,
               f"the registration's extensions: {results}")
    answer = made(ctx, app, "Get", get=request(device, extensions={"largeBlob": {"write": b64(b"blob")}, "prf": salt}))
    ctx.expect(answer["clientExtensionResults"] == {"largeBlob": {"written": True}, "prf": {"results": prf}}
               and flags(answer) == (0x1D, 0), f"writes the blob, the same prf: {answer}")
    signed(ctx, answer, spki)
    answer = made(ctx, app, "Get", get=request(device, extensions={"largeBlob": {"read": True}}))
    ctx.expect(answer["clientExtensionResults"] == {"largeBlob": {"blob": b64(b"blob")}}, f"reads it: {answer}")
    line = made(ctx, app, "Get", get=request(extensions={"largeBlob": {"write": b64(b"blob")}}))
    ctx.expect("TYPE_NOT_SUPPORTED_ERROR" in line, f"a write without allowCredentials: {line}")

    # A security key, when none is connected.
    cross = creation({"credProps": True}, authenticatorAttachment="cross-platform", residentKey="discouraged")
    line = made(ctx, app, "Create", create=cross)
    ctx.expect(CREATE_CANCELED in line and CANCELLED_BY_USER in line, f"no security key: {line}")
    command(ctx, app, "gms signin securitykey connect")
    status(ctx, app, "security key connected")
    answer = made(ctx, app, "Create", create=cross)
    key, key_spki = answer["id"], unb64(answer["response"]["publicKey"])
    ctx.expect(answer["authenticatorAttachment"] == "cross-platform" and answer["response"]["transports"] == ["usb"]
               and flags(answer) == (0x45, 0) and answer["clientExtensionResults"] == {"credProps": {"rk": False}},
               f"a security key's credential: {answer}")
    for count in (1, 2):
        answer = made(ctx, app, "Get", get=request(key))
        ctx.expect(answer["id"] == key and flags(answer) == (0x05, count) and "userHandle" not in answer["response"],
                   f"the key's sign-in {count}: {answer}")
        signed(ctx, answer, key_spki)
    answer = made(ctx, app, "Get", get=request())  # not discoverable: the device's answers
    ctx.expect(answer["id"] == device, f"with no allowCredentials the key's is not found: {answer}")
    answer = app.command("gms signin securitykey list")
    ctx.expect(answer == f"{RP_ID} fixture-user {key} (not discoverable)", f"securitykey list: {answer}")
    command(ctx, app, "gms signin securitykey connect no-uv")
    status(ctx, app, "security key connected, without user verification")
    line = made(ctx, app, "Get", get=request(key, verification="required"))
    ctx.expect("TYPE_NOT_ALLOWED_ERROR" in line, f"a key without a PIN cannot verify: {line}")
    answer = made(ctx, app, "Get", get=request(key))
    ctx.expect(flags(answer) == (0x01, 3), f"presence alone: {answer}")
    command(ctx, app, "gms signin securitykey reset")
    answer = app.command("gms signin securitykey list")
    ctx.expect(answer == "no credentials on the security key", f"after reset: {answer}")
    command(ctx, app, "gms signin securitykey disconnect")
    status(ctx, app, "security key disconnected")

    # A privileged browser: its own origin, the site's assetlinks.json is not asked, and its hash is what is signed.
    site.statements = []
    origin = "https://login." + RP_ID
    answer = made(ctx, app, "Create as browser", create=creation(), origin=origin)
    client = json.loads(unb64(answer["response"]["clientDataJSON"]))
    ctx.expect(client["origin"] == origin, f"the browser's origin: {client}")
    browser, browser_spki = answer["id"], unb64(answer["response"]["publicKey"])
    mine = '{"type":"webauthn.get"}'
    answer = made(ctx, app, "Get as browser with hash", get=request(browser), origin=origin, client_data=mine)
    ctx.expect(unb64(answer["response"]["clientDataJSON"]) == b"{}", f"a placeholder for the clientDataJSON: {answer}")
    over = unb64(answer["response"]["authenticatorData"]) + hashlib.sha256(mine.encode()).digest()
    ctx.expect(verifies(browser_spki, unb64(answer["response"]["signature"]), over), "signs the browser's hash")
    line = made(ctx, app, "Get as browser", get=request(browser), origin="https://evil.example")
    ctx.expect("TYPE_SECURITY_ERROR" in line, f"another site's origin: {line}")
    # A public suffix is no relying party: neither a browser's parent domain nor an app's.
    line = made(ctx, app, "Get as browser", get=dict(request(browser), rpId="co.uk"), origin="https://shop.co.uk")
    ctx.expect("TYPE_SECURITY_ERROR" in line, f"a public suffix of the origin: {line}")
    line = made(ctx, app, "Create", create=dict(creation(), rp={"id": "github.io", "name": "Pages"}))
    ctx.expect(DATA_ERROR in line and "RP ID cannot be validated." in line, f"a public suffix: {line}")
    command(ctx, app, "gms signin passkey clear")
    app.quit()


def sheets(ctx, site):
    """The sheet that confirms one saved sign-in or lets the user choose among several, what skips it, and Back."""
    app = open_screen(ctx, ["--google-account", EMAIL, *site.options], screen="signin/keys")
    vouch(ctx, app, site)
    command(ctx, app, "gms signin password add first first-secret")
    press(ctx, app, "Get password itself", "signin.auto", "ok id=first password=first-secret")  # the one, by itself
    screen(ctx, app, "Get password", "signin.password", ["back"], USER_CANCELED, CANCELLED_BY_USER)
    command(ctx, app, "gms signin password add second second-secret")
    confirm(ctx, app, "Get password itself", "signin.auto", "ok id=first password=first-secret",
            pick="first (password)")  # two: the user chooses
    command(ctx, app, "gms signin next ok")
    status(ctx, app, "next ok without asking")
    press(ctx, app, "Get password", "signin.password", "ok id=second password=second-secret")  # the newest
    confirm(ctx, app, "Create passkey", "signin.register", "ok origin=")
    confirm(ctx, app, "Get saved", "signin.saved", f"ok id={EMAIL}", pick=EMAIL + " (Google)")
    confirm(ctx, app, "Get saved", "signin.saved", "ok id=first password=first-secret", pick="first (password)")
    confirm(ctx, app, "Get saved", "signin.saved", "ok json=", pick="fixture-user (passkey)")
    screen(ctx, app, "Get saved", "signin.saved", ["back"], USER_CANCELED, CANCELLED_BY_USER)
    app.open("gmsfixture://signin/auth")
    app.command("wait 1000")
    confirm(ctx, app, "One Tap password itself", "onetap.auto", "ok id=first password=first-secret",
            pick="first (password)")
    command(ctx, app, "gms signin password remove second")
    press(ctx, app, "One Tap password itself", "onetap.auto", "ok id=first password=first-secret")
    app.open("gmsfixture://signin/keys")
    app.command("wait 1000")
    # Saving asks too: Back and the next commands answer it, and then nothing is saved.
    command(ctx, app, "gms signin password clear")
    command(ctx, app, "gms signin passkey clear")
    create_canceled = [CREATE_CANCELED, CANCELLED_BY_USER]
    screen(ctx, app, "Save password", "signin.save", ["back"], *create_canceled)
    screen(ctx, app, "Create passkey", "signin.register", ["back"], *create_canceled)
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Save password", "signin.save", *create_canceled)
    command(ctx, app, "gms signin next error 7")
    press(ctx, app, "Create passkey", "signin.register", "TYPE_UNKNOWN", "error 7")
    for name, empty in (("password", "no saved passwords"), ("passkey", "no passkeys")):
        answer = app.command(f"gms signin {name} list")
        ctx.expect(answer == empty, f"nothing was saved: {answer}")
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Save password", "signin.save", "ok type=")
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Create passkey", "signin.register", "ok origin=")
    app.open("gmsfixture://signin/auth")
    app.command("wait 1000")
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Identity save password", "save.password", "resultCode=-1")
    app.quit()


def websites(ctx, site):
    """A password saved on a website comes to the app only when its asset_statements name the site and the site names
    the app; the site's file is used again as long as its server says."""
    app = open_screen(ctx, ["--google-account", EMAIL, *site.options], screen="signin/keys")
    fingerprint = vouch(ctx, app, site)
    command(ctx, app, f"gms signin password add web-user web-secret https://{RP_ID}")
    answer = app.command("gms signin password list")
    ctx.expect(answer == f"web-user ******** (https://{RP_ID})", f"listed with its site: {answer}")
    confirm(ctx, app, "Get password", "signin.password", "ok id=web-user password=web-secret")
    site.statements = []
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)  # the site no longer names the app
    site.list(fingerprint)
    command(ctx, app, "gms signin password remove web-user")
    command(ctx, app, "gms signin password add web-user web-secret https://other.example")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)  # the app does not name that site
    ctx.expect(any("asset_statements do not name the site" in line for line in app.output), "and the log says why")

    # Kept an hour: the site's change is seen only after it, on the app's clock.
    site.cache = "max-age=3600"
    confirm(ctx, app, "Create passkey", "signin.register", "ok origin=")
    site.statements = []
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Get passkey", "signin.passkey", "ok json=")
    app.command(f"clock {int((time.time() + 7200) * 1000)}")
    command(ctx, app, "gms signin next ok")
    press(ctx, app, "Get passkey", "signin.passkey", "failure ", DATA_ERROR)
    site.cache = "no-store"
    app.quit()


def refusals(ctx, site):
    """What a verifier does not take as the site's word, and include statements."""
    app = open_screen(ctx, ["--google-account", EMAIL, *site.options], screen="signin/keys")
    fingerprint = vouch(ctx, app, site)
    listing = site.statements
    refused = ["failure ", DATA_ERROR]
    site.files["/moved.json"] = (200, listing)
    site.status = 302
    press(ctx, app, "Create passkey", "signin.register", *refused)  # redirects are not followed
    site.status, site.type = 200, "text/plain"
    press(ctx, app, "Create passkey", "signin.register", *refused)
    site.type = "application/json"
    site.files["/listed.json"] = (200, listing)
    site.files["/down.json"] = (500, [])
    site.statements = [{"include": f"https://{RP_ID}/down.json"}]
    press(ctx, app, "Create passkey", "signin.register", *refused)
    # One include out of reach does not hide the other.
    site.statements = [{"include": f"https://{RP_ID}/down.json"}, {"include": f"https://{RP_ID}/listed.json"}]
    confirm(ctx, app, "Create passkey", "signin.register", "ok origin=")
    # The site in trouble (5xx) still takes the passkey made while it named the app, and makes no new one.
    site.status = 500
    confirm(ctx, app, "Get passkey", "signin.passkey", "ok json=")
    press(ctx, app, "Create passkey", "signin.register", *refused)
    # A passkey saved before the backup flags were: it signs without them, as it was registered.
    slot = Path(re.search(r" data=(.*?) clockAheadMs=", app.command("stats")).group(1) + ".device") / "gms"
    app.quit()
    saved = slot / "private/passkeys.json"
    saved.write_text(json.dumps([{k: v for k, v in one.items() if k != "backup"}
                                 for one in json.loads(saved.read_text())]))
    site.status, site.statements = 200, listing
    app = open_screen(ctx, ["--google-account", EMAIL, *site.options], fresh=False, screen="signin/keys")
    line = confirm(ctx, app, "Get passkey", "signin.passkey", "ok json=")
    ctx.expect(flags(json.loads(line.split(" json=", 1)[1])) == (0x05, 0), f"UP|UV alone: {line}")
    app.quit()
    site.files = {}


def requests(ctx, site):
    """Request values that cannot be read are answered with an error, a cancelled request with nothing."""
    app = open_screen(ctx, ["--google-account", EMAIL, *site.options], screen="signin/keys")
    vouch(ctx, app, site)
    # Standard base64 where base64url belongs, refused before the sheet.
    bad = {"eval": {"first": "a+b/"}}
    line = made(ctx, app, "Create", create=creation({"prf": bad}))
    ctx.expect(DATA_ERROR in line, f"prf inputs that cannot be read: {line}")
    line = made(ctx, app, "Get", get=request(extensions={"prf": bad}))
    ctx.expect(DATA_ERROR in line, f"signing in with them: {line}")
    for button, wanted in (("Create as browser", dict(create=creation())), ("Get as browser", dict(get=request()))):
        line = made(ctx, app, button, origin="https://ex ample.com", **wanted)
        ctx.expect("TYPE_SECURITY_ERROR" in line, f"an origin that is no URI: {line}")
    # An IP address or a part of one is no relying party ID; the public suffix list is not case sensitive.
    line = made(ctx, app, "Create as browser", create=dict(creation(), rp={"id": "0.1", "name": "Part"}),
                origin="https://10.0.0.1")
    ctx.expect(DATA_ERROR in line, f"a part of an IP address: {line}")
    line = made(ctx, app, "Create", create=dict(creation(), rp={"id": "GitHub.IO", "name": "Pages"}))
    ctx.expect(DATA_ERROR in line, f"a public suffix in capitals: {line}")
    # Cancelled while its site is asked: nothing is saved and nothing answered.
    command(ctx, app, "gms signin passkey clear")
    app.open("gmsfixture://signin/webauthn?" + urllib.parse.urlencode({"create": json.dumps(creation())},
                                                                     quote_via=urllib.parse.quote))
    app.command("wait 1000")
    command(ctx, app, "gms signin next ok")
    app.mark()
    tap(ctx, app, "Create and cancel")
    app.command("wait 3000")
    answer = app.command("gms signin passkey list")
    ctx.expect(answer == "no passkeys", f"a cancelled request saves nothing: {answer}")
    answered = [line for line in app.lines() if line.startswith("webauthn.create ok")]
    ctx.expect(not answered, f"a cancelled request is not answered with a credential: {answered}")
    app.quit()


def entries(data, under=""):
    """(name, bytes) of every file of a zip, and of the zips inside it."""
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for name in z.namelist():
            body = z.read(name)
            yield under + name, body
            if name.endswith(".zip"):
                yield from entries(body, under + name + "/")


def record(ctx, app, bundle):
    """Saves the flight recording, with a checkpoint of the slot, and returns its files."""
    for _ in range(20):
        if app.command("rec checkpoint now").startswith("checkpoint #"):
            break
        time.sleep(0.5)
    answer = app.command(f"rec save 120 {bundle}")
    ctx.expect(answer.startswith("saving"), f"rec save: {answer}")
    for _ in range(100):
        status = app.command("rec")
        if "KB in" in status:
            break
        time.sleep(0.2)
    ctx.expect("KB in" in status, f"recorded: {status}")
    return dict(entries(bundle.read_bytes()))


def secrets(ctx, site):
    """A saved password and a passkey's private key are in gms/private alone, and a damaged file there is as none."""
    # Passwords the fixture never asks for, so that its own lines do not say them.
    hidden = ["quiet-secret", "split-secret", "more-secret", "typo-secret"]
    app = open_screen(ctx, [*site.options, "--google-account", EMAIL, "--rec", "input,logcat"], screen="signin/keys")
    vouch(ctx, app, site)
    command(ctx, app, "gms signin password add quiet-user quiet-secret")
    # Refused, and still logged and recorded.
    for line in ("gms signin password add quiet-user split-secret more-secret",
                 "gms signin password set quiet-user typo-secret"):
        answer = app.command(line)
        ctx.expect(answer.startswith("error: usage:"), f"refused: {answer}")
    confirm(ctx, app, "Create passkey", "signin.register", "ok origin=")
    slot = Path(re.search(r" data=(.*?) clockAheadMs=", app.command("stats")).group(1) + ".device") / "gms"
    passwords, passkeys = slot / "private/passwords.json", slot / "private/passkeys.json"
    modes = [path.stat().st_mode & 0o777 for path in (slot / "private", passwords, passkeys)]
    ctx.expect(modes == [0o700, 0o600, 0o600], f"gms/private and its files: {[oct(mode) for mode in modes]}")
    key = json.loads(passkeys.read_text())[0]["key"]
    hidden.append(key)

    lists = app.command("gms signin password list") + " | " + app.command("gms signin passkey list")
    ctx.expect("quiet-user ********" in lists and not any(secret in lists for secret in hidden), "lists hold no secret")
    files = record(ctx, app, app.log_file.with_suffix(".apkrec"))
    ctx.expect(b'"quiet-user"' in files.get("input.jsonl", b""), "the recording has the password commands")
    leaks = sorted({name for name, body in files.items() for secret in hidden if secret.encode() in body})
    ctx.expect(not leaks, f"no secret in the recording: {leaks}")
    ctx.expect("checkpoint/data.zip" in files and not any("gms/private" in name for name in files),
               "the recording's checkpoint leaves gms/private out")
    app.quit()
    logged = [line for line in app.output if "gms signin password add quiet-user ************" in line]
    ctx.expect(bool(logged), "the log has the command with the password hidden")
    ctx.expect(not any(secret in line for line in app.output for secret in hidden), "no secret in the instance's log")

    # Damaged files are as none, and are said to be without their contents.
    passwords.write_text(passwords.read_text()[:-1])
    passkeys.write_text(passkeys.read_text().replace(key, "!"))
    (slot / "signin-account.properties").write_text("email=no-address\n")
    app = open_screen(ctx, site.options, fresh=False, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)
    status(ctx, app, "google account none")
    app.quit()
    for said in ("passwords.json not read: damaged", "a damaged passkey of " + RP_ID, "not an email address"):
        ctx.expect(any(said in line for line in app.output), "logged: " + said)
    ctx.expect(not any(secret in line for line in app.output for secret in hidden), "no secret in the log of it")
    ctx.expect(passwords.with_name("passwords.json.corrupt").is_file(), "the damaged file is kept as .corrupt")
