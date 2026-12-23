"""Google sign-in on the fixture's signin screen: Credential Manager and the old GoogleSignIn intent, each signed in,
with no account, canceled and failing; with the simulation off, what baseline-off.txt has."""
from gms_checks.availability import BASELINE

EMAIL = "tester@example.com"
CLIENT_ID = "000000000000-gmsfixture-fake.apps.googleusercontent.com"
ERRORS = "androidx.credentials.exceptions."


def press(ctx, app, button, prefix):
    """The line the button's request logs."""
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    return app.wait_line(prefix)


def both(ctx, app, case, credential, legacy):
    """Presses both buttons, setting `gms signin next` before each, and checks what each logs."""
    for button, prefix, want in (("Credential Manager", "signin.credential ", credential),
                                 ("GoogleSignIn", "signin.legacy ", legacy)):
        if case:
            answer = app.command("gms signin next " + case)
            ctx.expect(answer == "ok", f"gms signin next {case}: {answer}")
        line = press(ctx, app, button, prefix)
        ctx.expect(line is not None and line.startswith(prefix + want), f"{button}: {line}")


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


def off(ctx):
    """No credential provider: Credential Manager's request is never answered, GoogleSignIn fails as before."""
    app = ctx.launch(["--no-network"])
    app.open("gmsfixture://signin")
    app.command("wait 1000")
    app.command("tap-text Credential Manager")
    app.command("tap-text GoogleSignIn")
    app.wait_line("signin.legacy ")
    app.command("wait 2000")
    lines = sorted("signin: " + line for line in app.lines())
    baseline = [line for line in BASELINE.read_text().splitlines() if line.startswith("signin: ")]
    ctx.expect(lines == baseline, f"the screen logs what it did without the simulation: {lines}")


def sim(ctx):
    app = ctx.launch(["--no-network", "--google-account", EMAIL + ",Test User"])
    app.open("gmsfixture://signin")
    app.command("wait 1000")
    signed_in = "ok resultCode=-1 email=" + EMAIL
    canceled = "failure resultCode=0 com.google.android.gms.common.api.ApiException code=12501"

    both(ctx, app, None, "ok id=" + EMAIL, signed_in)
    status = app.command("gms signin")
    ctx.expect(f"serverClientId={CLIENT_ID}" in status and "ID tokens are fake" in status,
               "`gms signin` shows the last request and that tokens are fake: " + status)
    both(ctx, app, "cancel", f"failure {ERRORS}GetCredentialCancellationException", canceled)
    both(ctx, app, "error 7", f"failure {ERRORS}GetCredentialUnknownException",
         "failure resultCode=0 com.google.android.gms.common.api.ApiException code=7")
    # `next` answered one request each: the account signs in again.
    both(ctx, app, None, "ok id=" + EMAIL, signed_in)
    ctx.expect(app.command("gms signin account none") == "ok", "account none")
    both(ctx, app, None, f"failure {ERRORS}NoCredentialException", canceled)
    ctx.expect(app.command("gms signin account other@example.com Other") == "ok", "account set")
    both(ctx, app, None, "ok id=other@example.com", "ok resultCode=-1 email=other@example.com")
    app.quit()

    # No --google-account, on the same slot: no account.
    app = ctx.launch(["--no-network"], fresh=False)
    app.open("gmsfixture://signin")
    app.command("wait 1000")
    both(ctx, app, None, f"failure {ERRORS}NoCredentialException", canceled)
