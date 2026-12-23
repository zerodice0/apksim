"""FCM in the Play services simulation: --fcm off keeps what a device without it logs and starts nothing, --fcm local
(and `gms fcm mode local` in a session) gives a token made on this machine, the same again for the same install, and `push` reaches the
messaging service in the foreground and the background. Nothing here reaches Google (--no-network); real FCM is
scripts/gms-fcm-real-check.py's."""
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


def token_line(app):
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


def run(ctx):
    if ctx.mode == "off":
        app = ctx.launch(OPTIONS)
        line = token_line(app)
        ctx.expect(line == NO_TOKEN, "no token without the simulation: " + line)
        return
    session(ctx)
    local(ctx)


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
    app.quit()

    app = ctx.launch([*OPTIONS, "--fcm", "local"])
    fresh = token(ctx, app, "after --fresh")
    ctx.expect(fresh is not None and fresh != first, "a new install gets another token")
