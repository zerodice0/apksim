"""Firebase Analytics on the fixture's analytics APK (testapks/gms-fixture/analytics): the events, user properties and
consent the library hands Play services' measurement service, read with `gms analytics`, kept in the data slot and gone
with resetAnalyticsData. With the simulation off nothing answers the library and no dev.apksim.gms class loads."""
import io
import json
import re
import time
import zipfile
from pathlib import Path

from gms_checks.integrity import command

OUT = Path(__file__).resolve().parents[2] / "work" / "gms-check"

OPTIONS = ["--no-network"]


def tap(ctx, app, button, item="analytics."):
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    got = app.wait_line(item)
    ctx.expect(got is not None, f"{button}: {got}")
    return got or ""


def events(app):
    return json.loads(app.command("gms analytics events 100"))


def status(app):
    return app.command("gms analytics")


def until(ctx, app, ready, what, timeout=15):
    """The library sends on a thread of its own: polls `gms analytics` until ready(its answer)."""
    end = time.time() + timeout
    while True:
        answer = status(app)
        if ready(answer) or time.time() > end:
            ctx.expect(ready(answer), f"{what}: {answer}")
            return answer
        time.sleep(0.2)


def named(app, name):
    return [e for e in events(app) if e["event"] == name]


def launch(ctx, apk, fresh=True):
    app = ctx.launch(OPTIONS, fresh=fresh, apk=apk)
    up(ctx, app)
    return app


def up(ctx, app):
    ctx.expect(app.wait_line("analytics.ready ") == "analytics.ready ok", "the screen is up")
    app.command("wait 500")  # logged in onCreate: the buttons are laid out after it


def run(ctx):
    apk = ctx.apk.parent.parent / "analytics" / "gms-fixture-analytics.apk"
    if not ctx.expect(apk.is_file(), f"the analytics APK is built (testapks/gms-fixture/build.sh): {apk}"):
        return
    if ctx.mode == "off":
        off(ctx, apk)
        return
    sim(ctx, apk)
    release = apk.with_name("gms-fixture-analytics-release.apk")
    if release.is_file():  # build.sh --release: R8 renames the library's classes
        app = launch(ctx, release)
        tap(ctx, app, "custom event")
        until(ctx, app, lambda a: named(app, "fixture_event"), "an R8 build's event arrives")
        app.quit()


def off(ctx, apk):
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = ctx.launch([*OPTIONS, *extra], apk=apk)
    up(ctx, app)
    tap(ctx, app, "custom event")
    command(ctx, app, "gms analytics", "error: Play services simulation is off")
    if ctx.cold:
        loaded = [line for line in app.output if re.search(r"\] dev\.apksim\.gms\.", line)]
        ctx.expect(not loaded, "no dev.apksim.gms class loaded " + "".join("\n       " + line for line in loaded[:5]))


def sim(ctx, apk):
    app = launch(ctx, apk)
    until(ctx, app, lambda a: named(app, "screen_view"), "the automatic screen_view")
    screen = named(app, "screen_view")[0]["params"]
    ctx.expect(screen.get("firebase_screen_class") == "AnalyticsActivity"
               and screen.get("firebase_event_origin") == "auto", f"DebugView's names: {screen}")
    ctx.expect("consent ad_storage=unset analytics_storage=unset ad_user_data=unset ad_personalization=unset"
               in status(app), "no consent set: " + status(app))

    tap(ctx, app, "log event", "analytics.event ")
    until(ctx, app, lambda a: named(app, "view_item"), "view_item")
    params = named(app, "view_item")[-1]["params"]
    ctx.expect(params.get("flavor") == "vanilla bean" and params.get("count") == 3 and params.get("value") == 1.5
               and params.get("items") == [{"item_id": "sku-1", "quantity": 2}]
               and params.get("firebase_event_origin") == "app" and "firebase_error" not in params,
               f"its parameters, items too: {params}")
    tap(ctx, app, "user property", "analytics.property ")
    until(ctx, app, lambda a: "user id fixture-user-1; " in a and "favorite_food=pizza" in a, "user ID and property")
    tap(ctx, app, "default parameters", "analytics.defaults ")
    tap(ctx, app, "custom event", "analytics.event ")
    until(ctx, app, lambda a: named(app, "fixture_event"), "fixture_event")
    params = named(app, "fixture_event")[-1]["params"]
    ctx.expect(params.get("level_name") == "one", f"with the default parameters: {params}")

    line = tap(ctx, app, "instance id", "analytics.instance ")
    instance = line.removeprefix("analytics.instance ok ")
    ctx.expect(re.fullmatch("[0-9a-f]{32}", instance) is not None and f"app instance {instance};" in status(app),
               f"the app instance ID the app gets: {line} / {status(app)}")

    tap(ctx, app, "consent denied", "analytics.consent ")
    until(ctx, app, lambda a: "consent ad_storage=denied analytics_storage=denied ad_user_data=denied "
          "ad_personalization=denied;" in a, "consent denied")
    tap(ctx, app, "consent granted", "analytics.consent ")
    until(ctx, app, lambda a: "consent ad_storage=granted analytics_storage=granted ad_user_data=granted "
          "ad_personalization=granted;" in a, "consent granted")

    tap(ctx, app, "collection off", "analytics.collection ")
    until(ctx, app, lambda a: a.startswith("analytics collection off;"), "collection off")
    count = len(named(app, "fixture_event"))
    tap(ctx, app, "custom event", "analytics.event ")
    app.command("wait 1500")
    ctx.expect(len(named(app, "fixture_event")) == count, "no event with collection off")
    tap(ctx, app, "collection on", "analytics.collection ")
    until(ctx, app, lambda a: a.startswith("analytics collection on;"), "collection on")

    command(ctx, app, "gms analytics events 0", "error: usage")
    answer = app.command("gms")
    ctx.expect("measurement x" in answer and "unknown codes: none" in answer, "`gms` lists the service: " + answer)
    app.quit()

    app = launch(ctx, apk, fresh=False)
    answer = status(app)
    ctx.expect("user id fixture-user-1; " in answer and "favorite_food=pizza" in answer
               and f"app instance {instance};" in answer and named(app, "view_item"),
               "kept in the data slot: " + answer)
    tap(ctx, app, "reset data", "analytics.reset ")
    answer = until(ctx, app, lambda a: "user id none;" in a and "favorite_food" not in a, "resetAnalyticsData")
    ctx.expect(f"app instance {instance};" not in answer, "a new instance ID: " + answer)
    ctx.expect("level_name" not in custom(ctx, app), "reset takes the default parameters too")
    command(ctx, app, "gms analytics clear")
    ctx.expect(app.command("gms analytics events") == "[]", "cleared")

    tap(ctx, app, "default parameters", "analytics.defaults ")
    tap(ctx, app, "second default", "analytics.defaults ")
    params = custom(ctx, app)
    ctx.expect(params.get("level_name") == "one" and params.get("tier") == "gold", f"defaults add up: {params}")
    tap(ctx, app, "remove default", "analytics.defaults ")
    params = custom(ctx, app)
    ctx.expect("level_name" not in params and params.get("tier") == "gold", f"one removed: {params}")

    tap(ctx, app, "user property", "analytics.property ")
    until(ctx, app, lambda a: "favorite_food=pizza" in a, "a property again")
    line = tap(ctx, app, "user properties", "analytics.all ")
    ctx.expect("favorite_food" in line and "_id" not in line and "_sid" not in line,
               "getUserProperties without the internal ones: " + line)
    app.quit()
    recorded(ctx, apk)


def custom(ctx, app):
    """The parameters of one fixture_event logged now."""
    count = len(named(app, "fixture_event"))
    tap(ctx, app, "custom event", "analytics.event ")
    until(ctx, app, lambda a: len(named(app, "fixture_event")) > count, "another fixture_event")
    return named(app, "fixture_event")[-1]["params"]


def recorded(ctx, apk):
    """A flight recording has the app instance ID and consent of the data slot, not its events or user properties."""
    bundle = OUT / "gms-analytics.apkrec"
    bundle.unlink(missing_ok=True)
    app = ctx.launch([*OPTIONS, "--rec", "input"], fresh=False, apk=apk)
    up(ctx, app)
    custom(ctx, app)
    instance = re.search(r"app instance ([0-9a-f]{32});", status(app)).group(1)
    answer = app.command(f"rec save 60 {bundle}")
    ctx.expect(answer.startswith("saving "), "saved: " + answer)
    for _ in range(150):
        if "KB in" in app.command("rec"):
            break
        time.sleep(0.2)
    app.quit()
    with zipfile.ZipFile(bundle) as outer, zipfile.ZipFile(io.BytesIO(outer.read("checkpoint/data.zip"))) as data:
        names = data.namelist()
        kept = [n for n in names if n.endswith("gms/analytics.json")]
        ctx.expect(not [n for n in names if n.endswith("gms/registrations")], "no registrations file in a recording")
        if ctx.expect(len(kept) == 1, f"the recording's analytics.json: {names}"):
            stored = json.loads(data.read(kept[0]))
            ctx.expect(stored.get("instance") == instance and stored.get("events") == []
                       and not [p for p in stored.get("properties") if p["name"] != "_npa"],
                       f"the instance ID, no events or user properties: {stored}")
