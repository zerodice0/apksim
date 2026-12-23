"""`apksim replay` of a flight recording restores the Play services options it was made with (docs/replay.md): the same
`gms` state, the replay's own options over the recorded ones, saved options under neither, --fcm real replayed as local,
and nothing for a recording made without the simulation (or one older than this)."""
import json
import os
from pathlib import Path
import tempfile
import time
import zipfile

from gms_checks.billing import key_pair

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "work/gms-check"
ACCOUNT = "tester@example.com,Test User"
OTHER = "other@example.com"
CATALOG = {"products": [{"id": "gms_fixture_fake_product", "type": "inapp", "price": "0.99", "currency": "USD",
                         "title": "Fake product"}]}
OPTIONS = ["--no-network", "--permissions", "grant", "--data-slots", "gmsreplay", "--rec", "all"]
NOT_ON = "error: Play services simulation is off (--play-services sim)"
# Saved options of this check's own (APKSIM_CONFIG_DIR), so that the user's are neither read nor written.
CONFIG = OUT / "replay-config"
SAVED = ["--play-services sim", "--fcm real", "--google-account " + OTHER,
         '--billing {"products":[{"id":"gms_fixture_saved_product","type":"inapp","price":"1.99","currency":"USD"}]}']


def state(app):
    """What `gms` and its modules say, without the counts of what the screens have bound so far."""
    # (`gms adsid` is first asked after the checkpoint: the replay has to give the same ID all the same.)
    answers = {line: app.command(line) for line in ("gms", "gms fcm", "gms signin", "gms billing", "gms adsid")}
    answers["gms"] = answers["gms"].split("; binds: ")[0]
    return answers


def record(ctx, options, bundle):
    """The `gms` state of a recorded run, saved to bundle after a checkpoint of that state."""
    app = ctx.launch([*OPTIONS, *options])
    app.open("gmsfixture://availability")
    app.wait_line("availability ")
    for _ in range(20):
        answer = app.command("rec checkpoint now")
        if answer.startswith("checkpoint #"):
            break
        time.sleep(0.5)
    ctx.expect(answer.startswith("checkpoint #"), "checkpoint: " + answer)
    recorded = state(app)
    bundle.unlink(missing_ok=True)
    answer = app.command(f"rec save 60 {bundle}")
    ctx.expect(answer.startswith("saving "), "saved: " + answer)
    for _ in range(150):
        if "KB in" in app.command("rec"):
            break
        time.sleep(0.2)
    app.quit()
    return recorded


def manifest(bundle):
    with zipfile.ZipFile(bundle) as z:
        return json.loads(z.read("manifest.json"))


def edited(bundle, name, change):
    """A copy of bundle whose checkpoint's device went through change."""
    copy = bundle.with_name(f"{bundle.stem}-{name}.apkrec")
    with zipfile.ZipFile(bundle) as source, zipfile.ZipFile(copy, "w", zipfile.ZIP_DEFLATED) as target:
        for info in source.infolist():
            data = source.read(info)
            if info.filename == "manifest.json":
                m = json.loads(data)
                change(m["checkpoint"]["device"])
                data = json.dumps(m).encode()
            target.writestr(info, data)
    return copy


def replay(ctx, bundle, options=()):
    """A replay that has ended and left the app to the control connection."""
    app = ctx.launch(["--compare", "none", *options], bundle=bundle)
    status = ""
    for _ in range(600):
        status = app.command("replay")
        if status.startswith(("replay: matched", "replay: diverged", "replay: crashed")):
            break
        time.sleep(0.2)
    ctx.expect(status.startswith("replay: matched"), "replayed: " + status[:160])
    return app


def saved_options(ctx, bundle, recorded):
    """defaults.conf has its own Play services options: a replay takes the recording's, absent ones included."""
    defaults = CONFIG / "defaults.conf"
    # A saved --billing-key too: its file is outside what the sandbox refuses, so only the replay's plan leaves it out.
    with tempfile.TemporaryDirectory() as folder:
        key, _ = key_pair(Path(folder), "replay-saved-key")
        defaults.write_text("".join(line + "\n" for line in [*SAVED, f"--billing-key {key}"]))
        try:
            app = replay(ctx, bundle)
            answer = state(app)
            ctx.expect(answer == recorded, f"saved options do not add to the recorded ones: {answer}")
            app.quit()

            bare = edited(bundle, "bare", lambda device: device.update(playServices={"fcm": "off"}))
            app = replay(ctx, bare)
            answer = state(app)
            ctx.expect(answer["gms fcm"] == "fcm off" and answer["gms signin"].startswith("google account none,")
                       and "products: none;" in answer["gms billing"], f"nor fill in what was not recorded: {answer}")
            app.quit()

            # --no-network: should the saved --fcm real get through, the launcher refuses it and nothing reaches Google.
            real = edited(bundle, "live", lambda device: device["playServices"].update(fcm="real"))
            app = replay(ctx, real, ["--live-network", "--no-network"])
            answer = app.command("gms fcm")
            ctx.expect(answer == "fcm off", "--live-network leaves --fcm real out, saved or recorded: " + answer)
            app.quit()
        finally:
            defaults.unlink()


def run(ctx):
    CONFIG.mkdir(parents=True, exist_ok=True)
    (CONFIG / "defaults.conf").unlink(missing_ok=True)
    before = os.environ.get("APKSIM_CONFIG_DIR")
    os.environ["APKSIM_CONFIG_DIR"] = str(CONFIG)
    try:
        checks(ctx)
    finally:
        if before is None:
            del os.environ["APKSIM_CONFIG_DIR"]
        else:
            os.environ["APKSIM_CONFIG_DIR"] = before


def checks(ctx):
    name = f"replay-{ctx.mode}-{'cold' if ctx.cold else 'warm'}"
    bundle = OUT / (name + ".apkrec")
    if ctx.mode == "off":
        record(ctx, [], bundle)
        ctx.expect("playServices" not in manifest(bundle)["checkpoint"]["device"], "nothing recorded with the switch off")
        app = replay(ctx, bundle)
        answer = app.command("gms")
        ctx.expect(answer == NOT_ON, "a replay of it is without the simulation: " + answer)
        return
    catalog = OUT / (name + "-billing.json")
    text = json.dumps(CATALOG, indent=2)  # over several lines, as a file is
    catalog.write_text(text)
    recorded = record(ctx, ["--fcm", "local", "--google-account", ACCOUNT, "--billing", str(catalog)], bundle)
    ctx.expect(recorded["gms fcm"].startswith("fcm local") and "tester@example.com" in recorded["gms signin"]
               and "gms_fixture_fake_product" in recorded["gms billing"]
               and recorded["gms adsid"].startswith("advertising ID "), f"recorded state: {recorded}")
    kept = manifest(bundle)["checkpoint"]["device"].get("playServices")
    ctx.expect(kept == {"fcm": "local", "googleAccount": ACCOUNT, "billing": [text]}, f"the checkpoint keeps: {kept}")
    catalog.unlink()  # a replay has the content, not the file

    app = replay(ctx, bundle)
    restored = state(app)
    ctx.expect(restored == recorded, f"the same `gms` state: {restored}")
    app.quit()

    app = replay(ctx, bundle, ["--google-account", OTHER, "--fcm", "off"])
    answer = state(app)
    ctx.expect(answer["gms signin"].startswith(f"google account {OTHER} ") and answer["gms fcm"] == "fcm off"
               and answer["gms billing"] == recorded["gms billing"], f"the replay's own options win: {answer}")
    app.quit()

    app = replay(ctx, bundle, ["--play-services", "off"])
    answer = app.command("gms")
    ctx.expect(answer == NOT_ON, "--play-services off wins: " + answer)
    app.quit()

    saved_options(ctx, bundle, recorded)

    real = edited(bundle, "real", lambda device: device["playServices"].update(fcm="real"))
    app = replay(ctx, real)
    said = [line for line in app.output if "replaying with --fcm local" in line]
    ctx.expect(len(said) == 1, f"says --fcm real is replayed as local: {said}")
    answer = app.command("gms fcm")
    ctx.expect(answer.startswith("fcm local"), "--fcm real replayed as local: " + answer)
    app.quit()

    old = edited(bundle, "old", lambda device: device.pop("playServices"))
    app = replay(ctx, old)
    answer = app.command("gms")
    ctx.expect(answer == NOT_ON, "a recording without the options replays without them: " + answer)
