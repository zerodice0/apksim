"""Google sign-in on the fixture's signin screen: Credential Manager (Google ID, authorized accounts only, nonce, the
Sign in with Google button) and the old GoogleSignIn intent and client, signed in, with no account, canceled and
failing, and what stays in the slot; with the simulation off, what baseline-off.txt has.

For the R8 build, whose class names differ (testapks/gms-fixture/build.sh --release):
    scripts/gms-check.py all --only signin --apk testapks/gms-fixture/build/outputs/apk/release/gms-fixture-release.apk"""
import re

from gms_checks.availability import BASELINE

EMAIL = "tester@example.com"
CLIENT_ID = "000000000000-gmsfixture-fake.apps.googleusercontent.com"
NONCE = "gms-fixture-nonce"
# Exception types and status codes, not class names: R8 renames those.
NO_CREDENTIAL = "type=android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL"
USER_CANCELED = "type=android.credentials.GetCredentialException.TYPE_USER_CANCELED"
UNKNOWN = "type=android.credentials.GetCredentialException.TYPE_UNKNOWN"
ACCOUNT = ["--no-network", "--google-account", EMAIL + ",Test User"]


def press(ctx, app, button, item, *wants):
    """Presses button and checks that the line item logs contains each of wants."""
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    line = app.wait_line(item + " ")
    ctx.expect(line is not None and all(want in line for want in wants), f"{button}: {line}")


def status(ctx, app, *wants):
    answer = app.command("gms signin")
    ctx.expect(all(want in answer for want in wants), f"`gms signin` has {wants}: {answer}")


def command(ctx, app, line):
    answer = app.command(line)
    ctx.expect(answer == "ok", f"{line}: {answer}")


def open_screen(ctx, options, fresh=True):
    app = ctx.launch(options, fresh=fresh)
    app.open("gmsfixture://signin")
    app.command("wait 1000")
    return app


def both(ctx, app, case, credential, legacy):
    """Presses both sign-in buttons, setting `gms signin next` before each, and checks what each logs."""
    for button, item, wants in (("Credential Manager", "signin.credential", credential),
                                ("GoogleSignIn", "signin.legacy", legacy)):
        if case:
            command(ctx, app, "gms signin next " + case)
        press(ctx, app, button, item, *wants)


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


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

    app = open_screen(ctx, ACCOUNT)
    press(ctx, app, "Authorized accounts", "signin.authorized", NO_CREDENTIAL)  # never signed in yet
    press(ctx, app, "Silent sign-in", "signin.silent", "failure ", " code=4:")  # nothing saved: the service answers
    both(ctx, app, None, signed_in, legacy_in)
    status(ctx, app, "serverClientId=" + CLIENT_ID, "idToken=true", "(fake ID token)", "ID tokens are fake")
    press(ctx, app, "Authorized accounts", "signin.authorized", *signed_in)
    press(ctx, app, "Nonce", "signin.nonce", "ok id=" + EMAIL + " nonce=" + NONCE)
    status(ctx, app, "nonce=" + NONCE, "(fake ID token)")
    press(ctx, app, "Sign in with Google", "signin.button", "ok id=" + EMAIL + " nonce=" + NONCE)
    status(ctx, app, "hostedDomain=corp.example (ignored)")

    # The library's saved account answers silently; signOut forgets it.
    press(ctx, app, "Silent sign-in", "signin.silent", "ok email=" + EMAIL)
    press(ctx, app, "Sign out", "signin.signout", "ok last=none")
    press(ctx, app, "Silent sign-in", "signin.silent", "failure ", " code=4:")
    press(ctx, app, "Revoke access", "signin.revoke", "failure ", " code=8:")
    press(ctx, app, "Domain GoogleSignIn", "signin.legacy", *legacy_in)
    status(ctx, app, "account=someone@corp.example (ignored)", "hostedDomain=corp.example (ignored)")

    both(ctx, app, "cancel", [USER_CANCELED], canceled)
    both(ctx, app, "error 7", [UNKNOWN, "error 7"], ["failure resultCode=0 ", " code=7:"])
    # `next` answered one request each: the account signs in again.
    both(ctx, app, None, signed_in, legacy_in)
    command(ctx, app, "gms signin account none")
    both(ctx, app, None, [NO_CREDENTIAL], canceled)
    command(ctx, app, "gms signin account other@example.com Other")
    both(ctx, app, None, ["ok id=other@example.com"], ["ok resultCode=-1 email=other@example.com"])
    app.quit()

    # The same slot keeps that the account signed in to this app.
    app = open_screen(ctx, ACCOUNT, fresh=False)
    press(ctx, app, "Authorized accounts", "signin.authorized", *signed_in)
    app.quit()

    # No --google-account: no account.
    app = open_screen(ctx, ["--no-network"], fresh=False)
    both(ctx, app, None, [NO_CREDENTIAL], canceled)
    app.quit()

    # --fresh empties it.
    app = open_screen(ctx, ACCOUNT)
    press(ctx, app, "Authorized accounts", "signin.authorized", NO_CREDENTIAL)
