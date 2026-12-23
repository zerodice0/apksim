"""Google sign-in on the fixture's signin screen: Credential Manager (Google ID, authorized accounts only, nonce, the
Sign in with Google button, a hosted domain) and the old GoogleSignIn intent and client, signed in, with no account,
another hosted domain or account name, canceled and failing, revoked, what stays in the slot, and the ID token's
signature against the test key's JWKS (skipped without openssl); on signin/keys, saved passwords and passkeys, whose
WebAuthn answers are decoded here and whose signatures `openssl` verifies, and that no password or private key gets into
the log, a recording or a list; with the simulation off, what baseline-off.txt has.

For the R8 build, whose class names differ (testapks/gms-fixture/build.sh --release):
    scripts/gms-check.py all --only signin --apk testapks/gms-fixture/build/outputs/apk/release/gms-fixture-release.apk"""
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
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
               and claims["nonce"] == NONCE and claims["exp"] - claims["iat"] == 3600, f"its claims: {claims}")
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
        keys(ctx)
        secrets(ctx)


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

    # The library's saved account answers silently; signOut forgets it.
    press(ctx, app, "Silent sign-in", "signin.silent", "ok email=" + EMAIL)
    press(ctx, app, "Sign out", "signin.signout", "ok last=none")
    press(ctx, app, "Silent sign-in", "signin.silent", "failure ", " code=4:")

    # A hosted domain and an account name the account does not have: no sign-in.
    press(ctx, app, "Hosted domain", "signin.domain", NO_CREDENTIAL)
    status(ctx, app, "hostedDomain=corp.example", "not in the hosted domain corp.example")
    press(ctx, app, "Sign in with Google", "signin.button", NO_CREDENTIAL)
    press(ctx, app, "Hosted GoogleSignIn", "signin.legacy", *canceled)
    press(ctx, app, "Domain GoogleSignIn", "signin.legacy", *invalid_account)
    status(ctx, app, "account=someone@corp.example", "invalid account (no account someone@corp.example)")
    command(ctx, app, "gms signin account other@corp.example")
    press(ctx, app, "Hosted domain", "signin.domain", "ok id=other@corp.example")
    press(ctx, app, "Sign in with Google", "signin.button", "ok id=other@corp.example nonce=" + NONCE)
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

    both(ctx, app, "cancel", [USER_CANCELED], canceled)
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
    ctx.expect(data[:32] == hashlib.sha256(RP_ID.encode()).digest() and data[32] == 0x45 and data[33:37] == bytes(4)
               and data[37:53] == bytes(16), f"rpIdHash, flags UP|UV|AT, signCount 0, AAGUID 0: {data[:53].hex()}")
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
    ctx.expect(data == hashlib.sha256(RP_ID.encode()).digest() + b"\x05" + bytes(4),
               f"rpIdHash, flags UP|UV, signCount 0: {data.hex()}")
    signature = unb64(response["signature"])
    signed = data + hashlib.sha256(encoded).digest()
    ctx.expect(verifies(spki, signature, signed), "openssl verifies the signature")
    ctx.expect(not verifies(spki, signature, signed + b"."), "openssl refuses it over other data")


def keys(ctx):
    saved = ["ok id=fixture-user password=fixture-password"]

    app = open_screen(ctx, ACCOUNT, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Save password", "signin.save", "ok type=android.credentials.TYPE_PASSWORD_CREDENTIAL")
    press(ctx, app, "Get password", "signin.password", *saved)
    answer = app.command("gms signin password list")
    ctx.expect(answer == "fixture-user ********", f"`gms signin password list` masks the password: {answer}")
    command(ctx, app, "gms signin password add other-user other-secret")
    press(ctx, app, "Get password", "signin.password", "ok id=other-user password=other-secret")  # the last saved
    command(ctx, app, "gms signin password remove other-user")
    press(ctx, app, "Get password", "signin.password", *saved)
    command(ctx, app, "gms signin next cancel")
    press(ctx, app, "Get password", "signin.password", USER_CANCELED)

    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)
    line = press(ctx, app, "Create passkey", "signin.register", "ok origin=android:apk-key-hash:")
    passkey = registration(ctx, line)
    assertion(ctx, press(ctx, app, "Get passkey", "signin.passkey", "ok json="), *passkey)
    press(ctx, app, "Create passkey again", "signin.again", "failure ", "TYPE_INVALID_STATE_ERROR")
    press(ctx, app, "Unknown passkey", "signin.unknown", NO_CREDENTIAL)
    press(ctx, app, "Other site passkey", "signin.other", NO_CREDENTIAL)
    answer = app.command("gms signin passkey list")
    ctx.expect(answer == f"{RP_ID} fixture-user {passkey[0]}", f"`gms signin passkey list`: {answer}")
    app.quit()

    # Kept in the slot.
    app = open_screen(ctx, ACCOUNT, fresh=False, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", *saved)
    assertion(ctx, press(ctx, app, "Get passkey", "signin.passkey", "ok json="), *passkey)
    app.quit()

    # --fresh empties it, and so do the clear commands.
    app = open_screen(ctx, ACCOUNT, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)
    press(ctx, app, "Save password", "signin.save", "ok type=")
    press(ctx, app, "Create passkey", "signin.register", "ok origin=")
    command(ctx, app, "gms signin password clear")
    command(ctx, app, "gms signin passkey clear")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)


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


def secrets(ctx):
    """A saved password and a passkey's private key are in gms/private alone, and a damaged file there is as none."""
    # Passwords the fixture never asks for, so that its own lines do not say them.
    hidden = ["quiet-secret", "split-secret", "more-secret", "typo-secret"]
    app = open_screen(ctx, [*ACCOUNT, "--rec", "input,logcat"], screen="signin/keys")
    command(ctx, app, "gms signin password add quiet-user quiet-secret")
    # Refused, and still logged and recorded.
    for line in ("gms signin password add quiet-user split-secret more-secret",
                 "gms signin password set quiet-user typo-secret"):
        answer = app.command(line)
        ctx.expect(answer.startswith("error: usage:"), f"refused: {answer}")
    press(ctx, app, "Create passkey", "signin.register", "ok origin=")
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
    app = open_screen(ctx, ["--no-network"], fresh=False, screen="signin/keys")
    press(ctx, app, "Get password", "signin.password", NO_CREDENTIAL)
    press(ctx, app, "Get passkey", "signin.passkey", NO_CREDENTIAL)
    status(ctx, app, "google account none")
    app.quit()
    for said in ("passwords.json not read: damaged", "a damaged passkey of " + RP_ID, "not an email address"):
        ctx.expect(any(said in line for line in app.output), "logged: " + said)
    ctx.expect(not any(secret in line for line in app.output for secret in hidden), "no secret in the log of it")
    ctx.expect(passwords.with_name("passwords.json.corrupt").is_file(), "the damaged file is kept as .corrupt")
