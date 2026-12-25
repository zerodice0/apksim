"""`apksim replay` of a flight recording restores the Play services options it was made with (docs/replay.md): the same
`gms` state, the replay's own options over the recorded ones, saved options under neither, --fcm real replayed as local,
and nothing for a recording made without the simulation (or one older than this). And what the simulation held in memory
at the checkpoint a replay starts from (RestartState): next answers, the verdict, the activity, changed products, mock
mode and the app's registrations."""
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
SHOP = {"products": [*CATALOG["products"], {"id": "gms_fixture_second_product", "type": "inapp", "price": "2.99",
                                            "currency": "USD", "title": "Second product"}]}
# The fixture's geofences are at PLACE; MOCKED is where its mock location is.
PLACE, AWAY = "37.5665 126.9780", "35.1796 129.0756"
MOCKED = "location.last ok lat=48.858400 lng=2.294500"
ENTERED = "location.lasting ENTER lasting"
# What sets each thing a checkpoint has only from memory, after the app has made its registrations.
PHOTO = "https://example.com/second.png"
SET = ["gms signin account second@example.com Second Person " + PHOTO, "gms signin next error 7",
       "gms signin consent allow", "gms signin securitykey connect no-uv", "gms billing next pending",
       "gms billing product remove gms_fixture_fake_product",
       "gms billing product add gms_fixture_second_product inapp 5.00 USD Replaced",
       "gms billing product add gms_fixture_third_product inapp 1.00 USD Third",
       "gms billing price gms_fixture_third_product 7.00", "gms location next cancel",
       "gms integrity verdict device=MEETS_BASIC_INTEGRITY app=UNEVALUATED licensing=UNLICENSED",
       "gms integrity optin labels=on recall=on", "gms integrity next error -12", "gms integrity next dialog failed",
       "gms safetynet verifyapps off", "gms safetynet harmful add com.example.bad 4", "gms activity WALKING 80",
       "gms activity routes on",
       "gms wear connect Held Watch", "gms wear capability add held_capability", 'gms wear put /held {"n":1}',
       "gms wear channel open /held", "gms wear channel close ch1"]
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
    checkpoint(ctx, app)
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


def memory(app):
    """What `gms` commands and the app's requests left in the simulation, as its modules report it."""
    return {line: app.command(line)
            for line in ("gms signin", "gms billing", "gms integrity", "gms safetynet", "gms activity", "gms location",
                         "gms sleep", "gms wear", "gms wear data")}


def checkpoint(ctx, app):
    """A checkpoint now, once no touch is down; its answer."""
    for _ in range(20):
        answer = app.command("rec checkpoint now")
        if answer.startswith("checkpoint #"):
            break
        time.sleep(0.5)
    ctx.expect(answer.startswith("checkpoint #"), "checkpoint: " + answer)
    return answer


def save_here(ctx, app, bundle, then=()):
    """A checkpoint now, and a bundle whose replay starts from it: the window saved begins after it. then: commands of
    the recording after the checkpoint."""
    answer = checkpoint(ctx, app)
    for command in then:
        got = app.command(command)
        ctx.expect(got.startswith("ok"), f"{command}: {got}")
    time.sleep(1.5)
    bundle.unlink(missing_ok=True)
    saved = app.command(f"rec save 1 {bundle}")
    ctx.expect(saved.startswith("saving "), "saved: " + saved)
    for _ in range(150):
        if "KB in" in app.command("rec"):
            break
        time.sleep(0.2)
    ctx.expect(answer.startswith(f"checkpoint #{manifest(bundle)['checkpoint']['id']} "),
               f"the bundle starts from it: {manifest(bundle)['checkpoint']['id']}, {answer}")


def tapped(ctx, app, button, *lines):
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    for line in lines:
        ctx.expect(app.wait_line(line) is not None, f"{line!r} (got {app.lines()[-5:]})")


def move(app, place, wait=1500):
    app.mark()
    app.command("location " + place)
    app.command(f"wait {wait}")


def logged(app, text, since=0, timeout=10):
    end = time.time() + timeout
    while not any(text in line for line in app.output[since:]):
        if time.time() > end:
            return False
        time.sleep(0.1)
    return True


def held_in_memory(ctx, name):
    """Everything RestartState carries is set before a checkpoint, and each is looked for in a replay from there."""
    shop = OUT / (name + "-shop.json")
    shop.write_text(json.dumps(SHOP))
    plain, mocked = OUT / (name + "-memory.apkrec"), OUT / (name + "-mocked.apkrec")
    app = ctx.launch([*OPTIONS, "--location", AWAY.replace(" ", ","), "--google-account", ACCOUNT,
                      "--billing", str(shop)])
    app.open("gmsfixture://location")
    ctx.expect(app.wait_line("location.update 2 ") is not None, "the screen's own updates are done")
    tapped(ctx, app, "lasting geofence", "location.lasting added")
    tapped(ctx, app, "activity updates", "activity.updates requested")
    tapped(ctx, app, "activity transitions", "activity.transitions requested")
    tapped(ctx, app, "pending intent", "location.pending requested")
    tapped(ctx, app, "slow updates", "location.slow requested", "location.slow update")
    tapped(ctx, app, "sleep on", "sleep.updates requested")
    for command in SET:
        answer = app.command(command)
        ctx.expect(answer.startswith("ok"), f"{command}: {answer}")
    move(app, PLACE)
    ctx.expect(app.wait_line(ENTERED) is not None, "inside the geofence before the checkpoint")
    # Registered inside, so each is told at once: one whose PendingIntent the app then cancels, and two whose intents
    # no other process can read, which a checkpoint leaves out rather than fail on.
    tapped(ctx, app, "cancelled geofence", "location.cancelled added")
    tapped(ctx, app, "unsaved geofences", "location.binder added", "location.nested added")
    recorded = memory(app)
    ctx.expect("second@example.com" in recorded["gms signin"] and "next error 7" in recorded["gms signin"]
               and "photo " + PHOTO in recorded["gms signin"] and "next consent allow" in recorded["gms signin"]
               and "security key connected, without user verification" in recorded["gms signin"]
               and "gms_fixture_third_product inapp 7.00" in recorded["gms billing"]
               and "next settings dialog cancel" in recorded["gms location"]
               and recorded["gms sleep"] == "sleep 1 requests"
               and "next purchase: pending" in recorded["gms billing"]
               and "gms_fixture_fake_product" not in recorded["gms billing"]
               and "gms_fixture_second_product inapp 5.00" in recorded["gms billing"]
               and "licensing=UNLICENSED" in recorded["gms integrity"]
               and "optin: labels,recall; next: error -12, dialog failed" in recorded["gms integrity"]
               and "verify apps off; harmful apps: com.example.bad (4)" in recorded["gms safetynet"]
               and '"Held Watch", capabilities [held_capability]' in recorded["gms wear"]
               and '"map":{"n":1}' in recorded["gms wear data"]
               and recorded["gms activity"]
               == "activity WALKING 80; 1 update requests, 1 transition requests; routes set the activity",
               f"set before the checkpoint: {recorded}")
    since = len(app.output)
    save_here(ctx, app, plain)
    left_out = [line for line in app.output[since:] if "gms: state: a registration is not kept" in line]
    ctx.expect(len(left_out) == 2, f"the Binder's and the PendingIntent's are said to be left out: {left_out}")
    tapped(ctx, app, "mock", "location.mock on", "location.mocked ok lat=48.858400")
    app.command("wait 500")
    save_here(ctx, app, mocked)
    # What a replay repeats: the next channel has the id it had, and a put from a file has the file's bytes, not its
    # name.
    asset = OUT / (name + "-asset.txt")
    asset.write_text("from a file")
    later = OUT / (name + "-later.apkrec")
    save_here(ctx, app, later, ["gms wear channel open /later", "gms wear channel send ch2 after",
                                'gms wear put /file {"a":{"$assetFile":"%s"}}' % asset])
    with zipfile.ZipFile(later) as z:
        named = [n for n in z.namelist() if str(asset).encode() in z.read(n).replace(b"\\/", b"/")]
    ctx.expect(not named, f"the recording holds no host path: {named}")
    asset.unlink()
    # Last, as it ends the app's own clients: what `gms availability` says.
    for command in ("gms availability 2", "gms availability next cancel", "gms signin next wait"):
        answer = app.command(command)
        ctx.expect(answer.startswith("ok"), f"{command}: {answer}")
    outdated = OUT / (name + "-availability.apkrec")
    save_here(ctx, app, outdated)
    # The same of the activity's own intent.
    tapped(ctx, app, "binder intent")
    app.command("wait 500")  # the click is posted: a checkpoint right behind the tap can be taken before it
    answer = checkpoint(ctx, app)
    ctx.expect("intent not saved" in answer, "of an intent with a Binder: " + answer)
    ctx.expect(app.command("activity").endswith(".MainActivity"), "and the app goes on")
    app.quit()

    app = replay(ctx, plain, ["--permissions", "grant"])
    restored = memory(app)
    ctx.expect(restored == recorded, f"the same after a replay from the checkpoint: {restored}")
    for what in ("geofence restored (1 geofences)", "updates restored"):
        ctx.expect(logged(app, "gms: location: " + what), what)
    ctx.expect(not any("geofence restored (2 " in line for line in app.output), "and no other geofence")
    move(app, PLACE, 2500)
    ctx.expect(ENTERED not in app.lines(), f"still inside the geofence, so no second ENTER: {app.lines()}")
    ctx.expect("location.slow update" not in app.lines(), f"its ten minutes are not over: {app.lines()}")
    move(app, AWAY)
    ctx.expect("location.slow update" not in app.lines(), f"nor after a move: {app.lines()}")
    move(app, PLACE)
    ctx.expect(app.wait_line(ENTERED) is not None, "out and in again: the restored geofence fires")
    others = [line for line in app.lines() if line.startswith("location.lasting ") and line != ENTERED]
    ctx.expect(not others, f"not the cancelled or the unsaved ones: {others}")
    # The app's own removals find the restored registrations: their PendingIntents are equal to the app's.
    tapped(ctx, app, "remove activity", "activity.removed updates", "activity.removed transitions")
    answer = app.command("gms activity")
    ctx.expect("; 0 update requests, 0 transition requests" in answer, "the app removed them: " + answer)
    since = len(app.output)
    tapped(ctx, app, "remove pending", "location.pending removed")
    ctx.expect(logged(app, "gms: location: updates removed", since), "and the PendingIntent's location updates")
    app.quit()

    app = replay(ctx, mocked, ["--permissions", "grant"])
    last = app.wait_line("location.last ")
    ctx.expect(last is not None and last.startswith(MOCKED), f"mock mode and its location: {last!r}")
    move(app, PLACE, 2500)
    ctx.expect(ENTERED not in app.lines(), f"in mock mode a real fix reaches no geofence: {app.lines()}")
    # The client library tells the service to leave mock mode only when it turned it on in this process.
    tapped(ctx, app, "mock", "location.mock on", "location.mocked ok lat=48.858400")
    tapped(ctx, app, "mock off", "location.mock off", ENTERED)
    app.quit()

    app = replay(ctx, later, ["--permissions", "grant"])
    listed = json.loads(app.command("gms wear channel list"))
    ctx.expect([(c["id"], c["path"]) for c in listed if c["open"]] == [("ch2", "/later")],
               f"the channel ids go on from the checkpoint's: {listed}")
    data = app.command("gms wear data /file")
    ctx.expect('"text":"from a file"' in data, "the put's asset is in the recording: " + data)
    app.quit()

    app = replay(ctx, outdated, ["--permissions", "grant"])
    answer = app.command("gms availability")
    ctx.expect("2 SERVICE_VERSION_UPDATE_REQUIRED" in answer and "screen is cancelled" in answer,
               f"availability after a replay from the checkpoint: {answer}")
    answer = app.command("gms signin")
    ctx.expect("next GoogleSignIn screen waits" in answer, f"and the screen that is to wait: {answer}")
    app.quit()

    app = replay(ctx, plain, ["--permissions", "grant", "--google-account", OTHER, "--billing", str(shop)])
    answer = memory(app)
    ctx.expect(answer["gms signin"].startswith(f"google account {OTHER} ") and "next error 7" in answer["gms signin"]
               and "gms_fixture_fake_product" in answer["gms billing"]
               and "gms_fixture_second_product inapp 2.99" in answer["gms billing"],
               f"the replay's own options go over the restored state: {answer}")
    app.quit()

    app = replay(ctx, plain, ["--permissions", "grant", "--google-account", "none", "--billing", "none"])
    answer = memory(app)
    ctx.expect(answer["gms signin"].startswith("google account none,") and "products: none;" in answer["gms billing"],
               f"`none` of its own leaves the recorded account and products out: {answer}")
    app.quit()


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
    if ctx.mode == "sim":
        held_in_memory(ctx, name)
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
