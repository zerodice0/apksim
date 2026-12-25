"""The Wearable Data Layer on the fixture's wear screen (--play-services sim): with no watch, a phone without one; then
`gms wear`'s virtual watch, with what the app's added listeners and its manifest's WearableListenerService get, what the
watch gets from the app, data items with every DataMap type and assets both ways, capabilities and channels, and what
a new launch of the same data slot keeps. With the simulation off, the calls fail and no dev.apksim.gms class loads."""
import gms_panel
import json
from pathlib import Path
import re

from gms_checks.integrity import command

# The DataMap the screen's "Put data" puts, as the app's listeners read it back and as `gms wear data` prints it.
PHONE_MAP = ("{big=long:5000000000, count=int:3, floats=floats:[0.5], ints=list:[int:4, int:-4], longs=longs:[1, -1],"
             " maps=list:[{k=v}], name=phone, nested={k=v}, on=true, picture=asset, precise=double:-2.25,"
             " ratio=float:1.5, raw=bytes:[1, 2, 3], small=byte:-7, strings=strings:[a, b]}")
PHONE_JSON = {"big": {"$long": 5000000000}, "count": 3, "floats": {"$floats": [0.5]}, "ints": [4, -4],
              "longs": {"$longs": [1, -1]}, "maps": [{"k": "v"}], "name": "phone", "nested": {"k": "v"}, "on": True,
              "picture": {"$asset": "0"}, "precise": {"$double": -2.25}, "ratio": {"$float": 1.5},
              "raw": {"$bytes": "010203"}, "small": {"$byte": -7}, "strings": {"$strings": ["a", "b"]}}
WATCH_PUT = 'gms wear put /watch/steps {"steps":1200,"label":"walk","pic":{"$asset":"watch picture"}}'
STEPS = "{label=walk, pic=asset, steps=int:1200}"


def said(ctx, app, *lines):
    """Each line is logged since the mark (in any order)."""
    for line in lines:
        found = app.wait_line(line)
        ctx.expect(found is not None, f"{line!r}" if found else f"{line!r} (got {app.lines()[-6:]})")


def tapped(ctx, app, button, *lines):
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(not answer.startswith("not found"), "tapped " + button)
    said(ctx, app, *lines)


def run_command(ctx, app, line, want="ok"):
    app.mark()
    return command(ctx, app, line, want)


def quiet(ctx, app, prefix, why):
    """Nothing starting with prefix since the mark, after time enough for it."""
    app.command("wait 1000")
    got = [line for line in app.lines() if line.startswith(prefix)]
    ctx.expect(not got, f"{why}: {got}")


def query(ctx, app, line):
    answer = app.command(line)
    ctx.expect(answer.startswith(("[", "{")), f"{line}: {answer[:200]}")
    try:
        return json.loads(answer)
    except ValueError:
        return []


def launch(ctx, fresh=True):
    app = ctx.launch(["--no-network"], fresh=fresh)
    app.open("gmsfixture://wear")
    said(ctx, app, "wear.listen ok")
    return app


def status(app):
    return app.command("gms wear")


def node_id(answer):
    match = re.search(r"; phone ([0-9a-f]{8}) ", answer)
    return match.group(1) if match else None


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


def off(ctx):
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = ctx.launch(["--no-network", *extra])
    app.open("gmsfixture://wear")
    line = app.wait_line("wear.listen ")
    ctx.expect(line is not None and "API_UNAVAILABLE" in line or line is not None and "17:" in line,
               f"the Wearable API is unavailable: {line}")
    command(ctx, app, "gms wear connect", "error: Play services simulation is off")
    if ctx.cold:
        loaded = [line for line in app.output if re.search(r"\] dev\.apksim\.gms\.", line)]
        ctx.expect(not loaded, "no dev.apksim.gms class loaded " + "".join("\n       " + line for line in loaded[:5]))


def alone(ctx, app):
    """A phone with no watch paired."""
    answer = status(app)
    ctx.expect(answer.startswith("wear: no watch connected; ") and "capabilities [fixture_phone]" in answer
               and "listeners: message 1, data 1, capability 1, channel 1" in answer, f"`gms wear`: {answer}")
    tapped(ctx, app, "Nodes", "wear.nodes []", "wear.capability fixture_watch []", "wear.capabilities 0 ")
    local = app.wait_line("wear.local.node ")
    ctx.expect(local is not None and local.split()[1] == node_id(status(app)) and local.endswith("nearby=true"),
               f"the local node is the phone's: {local}")
    for button, item in (("Send message", "wear.send"), ("Send request", "wear.rpc"), ("Open channel", "wear.channel")):
        app.mark()
        app.command("tap-text " + button)
        line = app.wait_line(item + " failure ")
        ctx.expect(line is not None and "4000: TARGET_NODE_NOT_CONNECTED" in line, f"{button} with no watch: {line}")
    for line in ("gms wear disconnect", "gms wear message /x y", "gms wear put /x {}", "gms wear channel open /x"):
        command(ctx, app, line, "error: gms wear: no watch is connected")
    command(ctx, app, "gms wear nonsense", "error: usage")


def messages(ctx, app):
    run_command(ctx, app, "gms wear connect Pixel Watch")
    said(ctx, app, "wear.peer connected Pixel Watch", "wear.peer nodes [Pixel Watch nearby=true]")
    command(ctx, app, "gms wear connect", "error: gms wear: a watch is connected already")
    run_command(ctx, app, "gms wear capability add fixture_watch")
    said(ctx, app, "wear.listener.capability fixture_watch [Pixel Watch nearby=true]",
         "wear.service.capability fixture_watch [Pixel Watch nearby=true]")
    tapped(ctx, app, "Nodes", "wear.nodes [Pixel Watch nearby=true]", "wear.capability fixture_watch [Pixel Watch"
           " nearby=true]", "wear.capabilities 1 fixture_watch [Pixel Watch nearby=true]; ")
    tapped(ctx, app, "Send message", "wear.send ok id=true")
    tapped(ctx, app, "Send request")
    line = app.wait_line("wear.rpc failure ")  # (R8 renames the exception's class in a release build)
    ctx.expect(line is not None and "4009: UNSUPPORTED_BY_TARGET" in line, f"the watch answers no request: {line}")
    got = query(ctx, app, "gms wear messages")
    ctx.expect([(m.get("kind"), m.get("path"), m.get("text", m.get("hex"))) for m in got]
               == [("message", "/from-phone", "hello watch"), ("request", "/ask-watch", "01")],
               f"the watch got the message and the request: {got}")
    run_command(ctx, app, "gms wear messages clear")

    answer = run_command(ctx, app, "gms wear message /from-watch hi phone")
    ctx.expect(answer.endswith("sent to 3 receivers"), "the added listener and the two services: " + answer)
    said(ctx, app, "wear.listener.message /from-watch hi phone source=true",
         "wear.service.message /from-watch hi phone source=true")
    run_command(ctx, app, "gms wear message /bytes hex:6869")
    said(ctx, app, "wear.listener.message /bytes hi source=true")
    run_command(ctx, app, "gms wear request /ask hello")
    said(ctx, app, "wear.service.request /ask hello")
    run_command(ctx, app, "gms wear request /listener-ask hi")
    said(ctx, app, "wear.listener.request /listener-ask hi ")
    quiet(ctx, app, "wear.service.request", "an added RpcService takes the request alone")
    app.command("wait 1000")
    got = query(ctx, app, "gms wear messages")
    ctx.expect([(m.get("path"), m.get("text")) for m in got]
               == [("/ask", "service answers hello"), ("/listener-ask", "listener answers hi")],
               f"the watch got the answers: {got}")


def data_items(ctx, app):
    tapped(ctx, app, "Put data", "wear.put ok /phone/state assets=[0] host=true",
           "wear.listener.data changed /phone/state " + PHONE_MAP,
           "wear.service.data changed /phone/state " + PHONE_MAP, "wear.put.raw ok",
           "wear.listener.data changed /phone/raw", "wear.service.data changed /phone/raw")
    large = app.wait_line("wear.put.large ")
    ctx.expect(large is not None and "4003: DATA_ITEM_TOO_LARGE" in large, f"101 KB is refused: {large}")
    got = query(ctx, app, "gms wear data /phone/state")
    ctx.expect(len(got) == 1 and got[0].get("map") == PHONE_JSON
               and got[0].get("assets", {}).get("0", {}).get("text") == "asset bytes of the phone",
               f"the watch reads the DataMap and its asset: {got}")
    got = query(ctx, app, "gms wear data /phone/raw")
    ctx.expect(len(got) == 1 and got[0].get("text") == "plain" and "map" not in got[0], f"and plain bytes: {got}")
    out = Path(__file__).resolve().parents[2] / "work/gms-check/wear-asset.bin"  # (the sandbox writes the repo's work/)
    command(ctx, app, f"gms wear asset /phone/state 0 {out}")
    ctx.expect(out.is_file() and out.read_bytes() == b"asset bytes of the phone", "the asset written to a file")
    out.unlink(missing_ok=True)

    run_command(ctx, app, WATCH_PUT)
    said(ctx, app, "wear.listener.data changed /watch/steps " + STEPS, "wear.service.data changed /watch/steps " + STEPS)
    run_command(ctx, app, WATCH_PUT)
    quiet(ctx, app, "wear.", "a put that changes nothing is told to nobody")
    tapped(ctx, app, "Read data", "wear.get 3 items", "wear.item /phone/state " + PHONE_MAP
           + " picture='asset bytes of the phone'", "wear.item /phone/raw plain",
           "wear.item /watch/steps " + STEPS + " pic='watch picture'", "wear.get.watch 1 items",
           "wear.one /watch/steps " + STEPS + " pic='watch picture'")
    tapped(ctx, app, "Delete data", "wear.delete 2 deleted", "wear.listener.data deleted /phone/state",
           "wear.listener.data deleted /phone/raw", "wear.service.data deleted /phone/state")
    ctx.expect([item.get("uri", "").endswith("/watch/steps") for item in query(ctx, app, "gms wear data")] == [True],
               "the watch's item is left")
    tapped(ctx, app, "Capability", "wear.local.add ok", "wear.local.removed ok")
    for item, code in (("wear.local.again", "4006: DUPLICATE_CAPABILITY"),
                       ("wear.local.missing", "4007: UNKNOWN_CAPABILITY")):
        line = app.wait_line(item + " ")
        ctx.expect(line is not None and code in line, f"{item}: {line}")


def channels(ctx, app):
    tapped(ctx, app, "Open channel", "wear.channel opened /to-watch node=true", "wear.channel closed",
           "wear.listener.channel closed /to-watch reason=3 error=7",
           "wear.listener.channel output closed /to-watch reason=0 error=0")
    got = query(ctx, app, "gms wear channel list")
    ctx.expect(len(got) == 1 and got[0].get("fromApp", {}).get("text") == "bytes to the watch"
               and got[0].get("appOutputEnded") is True and got[0].get("closedBy") == "app"
               and got[0].get("errorCode") == 7, f"the watch got the channel's bytes: {got}")

    run_command(ctx, app, "gms wear channel open /from-watch")
    said(ctx, app, "wear.listener.channel opened /from-watch", "wear.service.channel opened /from-watch")
    run_command(ctx, app, "gms wear channel send ch2 kept in a file")
    tapped(ctx, app, "Channel file", "wear.file sent", "wear.file.received kept in a file",
           "wear.listener.channel output closed /to-watch reason=0 error=0")
    got = query(ctx, app, "gms wear channel list")
    ctx.expect(len(got) == 3 and got[2].get("fromApp", {}).get("text") == "a file for the watch",
               f"the watch got the file: {got}")

    run_command(ctx, app, "gms wear channel open /stream")
    said(ctx, app, "wear.service.channel opened /stream")
    run_command(ctx, app, "gms wear channel send ch4 part one,")
    tapped(ctx, app, "Read channel", "wear.read stream open")
    quiet(ctx, app, "wear.read end", "the input stream waits for more")
    run_command(ctx, app, "gms wear channel send ch4 hex:20616e642074776f")  # " and two"
    run_command(ctx, app, "gms wear channel end ch4")
    said(ctx, app, "wear.read end part one, and two", "wear.listener.channel input closed /stream reason=0 error=0")
    command(ctx, app, "gms wear channel send ch4 late", "error: gms wear: the watch ended ch4's stream")
    run_command(ctx, app, "gms wear channel close ch4")
    said(ctx, app, "wear.listener.channel closed /stream reason=2 error=0")

    run_command(ctx, app, "gms wear channel open /cut")
    said(ctx, app, "wear.service.channel opened /cut")
    tapped(ctx, app, "Read channel", "wear.read stream open")
    run_command(ctx, app, "gms wear channel close ch5 3")
    line = app.wait_line("wear.read failure ")
    ctx.expect(line is not None and "Channel closed unexpectedly" in line, f"a stream cut short throws: {line}")
    said(ctx, app, "wear.listener.channel closed /cut reason=2 error=3",
         "wear.listener.channel input closed /cut reason=2 error=3")

    tapped(ctx, app, "Write channel", "wear.write open")
    run_command(ctx, app, "gms wear channel close ch6 4")
    line = app.wait_line("wear.write failure ")
    ctx.expect(line is not None and "Channel closed unexpectedly" in line,
               f"a write after the watch closed the channel throws: {line}")
    said(ctx, app, "wear.listener.channel output closed /to-watch reason=2 error=4")

    # receiveFile after the watch sent and ended its stream, then before.
    run_command(ctx, app, "gms wear channel open /late")
    said(ctx, app, "wear.listener.channel opened /late")
    run_command(ctx, app, "gms wear channel send ch7 all of it")
    run_command(ctx, app, "gms wear channel end ch7")
    quiet(ctx, app, "wear.listener.channel input closed", "the input is not closed before the app takes it")
    tapped(ctx, app, "Receive file", "wear.receive asked /late", "wear.receive closed /late reason=0 'all of it'")
    run_command(ctx, app, "gms wear channel open /early")
    said(ctx, app, "wear.listener.channel opened /early")
    tapped(ctx, app, "Receive file", "wear.receive asked /early")
    run_command(ctx, app, "gms wear channel send ch8 first,")
    run_command(ctx, app, "gms wear channel send ch8 last")
    run_command(ctx, app, "gms wear channel end ch8")
    said(ctx, app, "wear.receive closed /early reason=0 'first,last'")

    run_command(ctx, app, "gms wear channel open /own")
    said(ctx, app, "wear.listener.channel opened /own")
    run_command(ctx, app, "gms wear channel send ch9 unread")
    tapped(ctx, app, "Close reading", "wear.listener.channel input closed /own reason=3 error=0")
    line = app.wait_line("wear.selfclose failure ")
    ctx.expect(line is not None and "Channel closed unexpectedly" in line,
               f"a read after the app closed the channel throws: {line}")

    run_command(ctx, app, "gms wear channel open /twice")
    said(ctx, app, "wear.listener.channel opened /twice")
    tapped(ctx, app, "Streams twice", "wear.twice input=refused receive=refused output=refused send=refused")
    run_command(ctx, app, "gms wear channel close ch10")


def big_data(ctx, app):
    tapped(ctx, app, "Big data", "wear.big 26 items 26 whole 25 assets", "wear.big deleted 26")
    tapped(ctx, app, "Old asset", "wear.assets replaced=refused current='two' deleted=refused")


def leaving(ctx, app):
    run_command(ctx, app, "gms wear disconnect")
    said(ctx, app, "wear.peer disconnected Pixel Watch", "wear.listener.capability fixture_watch []",
         "wear.listener.channel closed /from-watch reason=1 error=0",
         "wear.listener.channel input closed /from-watch reason=1 error=0")
    tapped(ctx, app, "Remove listeners", "wear.remove true true true true true")
    ctx.expect("listeners: message 0, data 0, capability 0, channel 0; open channels 0" in status(app),
               "no listener is left: " + status(app))
    run_command(ctx, app, "gms wear connect Second Watch")
    run_command(ctx, app, "gms wear message /after hi")
    said(ctx, app, "wear.service.message /after hi source=true")
    quiet(ctx, app, "wear.listener", "a removed listener gets nothing")


def unavailable(ctx, app):
    """`gms availability`: with Play services disabled nothing binds the app's services."""
    command(ctx, app, "gms availability 3")
    run_command(ctx, app, "gms wear message /disabled hi")
    quiet(ctx, app, "wear.", "nothing reaches the app with Play services disabled")
    command(ctx, app, "gms availability ok")


def sim(ctx):
    app = launch(ctx)
    alone(ctx, app)
    messages(ctx, app)
    data_items(ctx, app)
    channels(ctx, app)
    big_data(ctx, app)
    leaving(ctx, app)
    unavailable(ctx, app)
    reads = gms_panel.patterns()["wear"]  # the serve panel's
    run_command(ctx, app, "gms wear disconnect")
    answer = status(app)
    ctx.expect(reads.search(answer) is not None, "the panel reads `gms wear` without a watch: " + answer)
    run_command(ctx, app, "gms wear connect Panel Watch")
    run_command(ctx, app, "gms wear capability add panel_capability")
    found = reads.search(status(app))
    ctx.expect(found is not None and found.group(1, 2) == ("Panel Watch", "panel_capability"),
               f"and with one: {status(app)}")
    run_command(ctx, app, "gms wear disconnect")
    answer = app.command("gms")
    ctx.expect("wearable x" in answer and "unknown codes: none" in answer, "`gms` lists the service: " + answer)
    before = status(app)
    app.quit()

    app = launch(ctx, fresh=False)
    answer = status(app)
    ctx.expect(answer.startswith("wear: no watch connected; ") and node_id(answer) == node_id(before),
               f"a new launch of the slot: the same phone, no watch: {answer}")
    ctx.expect([item.get("map", {}).get("steps") for item in query(ctx, app, "gms wear data")] == [1200],
               "and its data items")
    app.quit()
