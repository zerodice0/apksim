#!/usr/bin/env python3
"""Checks that an app restarting its own process is launched again (docs/restart.md, issue 658).

    scripts/restart-check.py APK [--apksim ./apksim] [--only plain|gms|serve|beam]
    scripts/restart-check.py --serve-url URL [--token FILE] [--app ID]      a running server's session only

APK is the test app (testapks/composeapp), whose `apksim://exit?kind=restart` screen starts its launcher activity and
calls Runtime.exit(0), as restart helpers do.

plain: a launch with `--control auto --fresh`, cold (APKSIM_STANDBY=0) and, on a Mac, from a standby: after the
restart the same control port answers, the app is at its launcher activity in a new process (a warm launch: another
JVM; a cold one: the same PID, a new JVM start), in the same data slot with a file written before the restart still
there (so `--fresh` did not empty it again); `restart-kill` (Process.killProcess) does the same; the fourth restart
within a minute ends the instance with its exit line; `--no-relaunch-on-exit` ends it at the first.

gms: cold and, on a Mac, from a standby with `--play-services sim`: what `gms` commands set holds after the restart
(docs/play-services.md); and on testapks/gms-fixture (build it first, or name it with --gms-apk) what the app registered
by PendingIntent holds too, while mock mode ends.

serve: a session whose app restarts gets `d {"restart": 1}`, frames again and a first-frame line, takes input, and
ends as usual. beam (macOS): the same through an agent of its own (a state folder of its own, removed at the end).
Exits 1 on any failure.
"""
import argparse
import importlib.util
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", ""), os.path.join(HERE, name + ".py"))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


sc = load("serve-check")
check = sc.check
RESTART = "open apksim://exit?kind=restart"


def ctl(port, cmd, timeout=10):
    """One control command's answer, or None when nothing listens."""
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=timeout) as s:
            s.sendall((cmd + "\n").encode())
            f = s.makefile("r")
            return (f.readline() or "").rstrip("\n")
    except OSError:
        return None


def until(pred, seconds, step=0.1):
    end = time.time() + seconds
    while time.time() < end:
        v = pred()
        if v:
            return v
        time.sleep(step)
    return pred()


def stat(port, key):
    m = re.search(r"\b%s=(\S+)" % key, ctl(port, "stats") or "")
    return m.group(1) if m else None


class Launch:
    def __init__(self, apksim, apk, out, name, env=None, args=()):
        self.log = os.path.join(out, name + ".log")
        self.f = open(self.log, "w")
        self.p = subprocess.Popen([apksim, "--headless", "--control", "auto", "--data-slots", "rchk", *args, apk],
                                  stdin=subprocess.DEVNULL, stdout=self.f, stderr=subprocess.STDOUT,
                                  env=dict(os.environ, **(env or {})))

    def text(self):
        with open(self.log, errors="replace") as f:
            return f.read()

    def ports(self):
        return [int(x) for x in re.findall(r"^\[apksim\] control port (\d+)$", self.text(), re.M)]

    def up(self, launches=1, seconds=90):
        """The control port once the app of launch number `launches` has drawn."""
        if not until(lambda: len(self.ports()) >= launches or self.p.poll() is not None, seconds) or self.p.poll() is not None:
            return None
        port = self.ports()[-1]
        return port if until(lambda: (ctl(port, "settle 15000 300") or "").startswith(("settled", "ok")) or ctl(port, "ping") == "pong", 60) else None

    def quit(self):
        ports = self.ports()
        if self.p.poll() is None and ports:
            ctl(ports[-1], "quit")
        try:
            self.p.wait(15)
        except subprocess.TimeoutExpired:
            self.p.kill()
        self.f.close()


def standby(apksim, apk, out, env):
    """For a warm launch: a standby for it, and one for the launch after the restart (instances start the next one after
    their first frame). False when the launch that starts it did not come up."""
    pre = Launch(apksim, apk, out, "plain-warm-pre", env)
    ok = pre.up()
    time.sleep(4)
    pre.quit()
    check(ok is not None, "warm: the launch that starts a standby came up")
    time.sleep(3)
    return ok is not None


def gms_state(apksim, apk, out, warm):
    """What `gms` set holds in the process a restarting app gets (--play-services sim, docs/restart.md)."""
    how = "warm" if warm else "cold"
    env = {} if warm else {"APKSIM_STANDBY": "0"}
    if warm and not standby(apksim, apk, out, env):
        return
    a = Launch(apksim, apk, out, "gms-" + how, env, ["--fresh", "--play-services", "sim"])
    try:
        port = a.up()
        check(port is not None, f"{how}, Play services: the app is up ({a.log})")
        if port is None:
            return
        if warm:
            time.sleep(3)
        for command in ["gms signin account tab@example.com Tab Person https://example.com/tab.png",
                        "gms signin next cancel",
                        "gms signin consent allow", "gms signin securitykey connect no-uv", "gms billing next pending",
                        "gms billing product add gems inapp 2.00 USD Gems", "gms billing price gems 3.00",
                        "gms location next cancel",
                        "gms integrity verdict device=MEETS_BASIC_INTEGRITY", "gms integrity next error -3",
                        "gms integrity optin labels=on recall=on", "gms integrity next dialog failed",
                        "gms safetynet verifyapps off", "gms safetynet harmful add com.example.bad 4",
                        "gms activity RUNNING 80", "gms activity TILTING", "gms fcm mode local",
                        "gms availability 2", "gms availability next cancel"]:
            answer = ctl(port, command) or ""
            check(answer != "" and not answer.startswith("error"), f"{how}: `{command}` ({answer})")
        check((ctl(port, RESTART) or "").startswith("opening"), f"{how}, Play services: the restart screen opens")
        check(until(lambda: len(a.ports()) >= 2, 60) and a.up(2) == port, f"{how}, Play services: it restarts on {port}")
        for command, parts in [("gms signin", ["tab@example.com (Tab Person) photo https://example.com/tab.png, "
                                               "next cancel, next consent allow",
                                               "security key connected, without user verification"]),
                               ("gms billing", ["gems inapp 3.00 USD", "next purchase: pending"]),
                               ("gms location", ["next settings dialog cancel"]),
                               ("gms integrity", ["device=MEETS_BASIC_INTEGRITY", "optin: labels,recall",
                                                  "next: error -3, dialog failed"]),
                               ("gms safetynet", ["verify apps off", "harmful apps: com.example.bad (4)"]),
                               ("gms activity", ["activity TILTING 100"]), ("gms fcm", ["fcm local"]),
                               ("gms availability", ["2 SERVICE_VERSION_UPDATE_REQUIRED", "screen is cancelled"])]:
            answer = ctl(port, command) or ""
            check(all(p in answer for p in parts), f"{how}: after the restart `{command}` still says {parts} ({answer[:200]})")
        # The activity transitions start from, under TILTING, is restored too.
        check("restored: gms activity RUNNING -> ok" in a.text(), f"{how}: the activity under TILTING is set again")
        if warm:
            check(a.text().count("[apksim] handoff") >= 2, "warm, Play services: both launches came from a standby")
    finally:
        a.quit()


def gms_registrations(apksim, apk, out, warm):
    """What the app registered with Play services by PendingIntent is there after it restarts itself, as on a device;
    mock mode, which ends with its client's process, is not. On testapks/gms-fixture, which has the registrations."""
    how = "warm" if warm else "cold"
    env = {"APKSIM_LOGCAT": "1", **({} if warm else {"APKSIM_STANDBY": "0"})}
    if warm and not standby(apksim, apk, out, env):
        return
    a = Launch(apksim, apk, out, "registrations-" + how, env,
               ["--fresh", "--play-services", "sim", "--permissions", "grant"])
    mark = 0

    def told(line, seconds=30):
        return until(lambda: "gms-fixture: " + line in a.text()[mark:], seconds)

    def tap(button, *lines):
        nonlocal mark
        mark = len(a.text())
        answer = ctl(port, "tap-text " + button) or ""
        check(answer != "" and not answer.startswith("not found"), f"{how}: tapped {button} ({answer})")
        for line in lines:
            check(bool(told(line)), f"{how}: {line!r}")

    def move(place):
        nonlocal mark
        mark = len(a.text())
        ctl(port, "location " + place)
        time.sleep(2)

    def restart(launches):
        tap("restart app")
        check(a.up(launches) == port, f"{how}: the app restarted itself (launch {launches})")
        if warm:
            time.sleep(3)

    def screen():
        nonlocal mark
        mark = len(a.text())
        ctl(port, "open gmsfixture://location")
        check(bool(told("location.updates requested")), f"{how}: the location screen is up")

    inside, outside = "37.5665 126.9780", "35.1796 129.0756"
    entered = "location.lasting ENTER lasting"
    try:
        port = a.up()
        check(port is not None, f"{how}, registrations: the app is up ({a.log})")
        if port is None:
            return
        if warm:
            time.sleep(3)
        ctl(port, "location " + outside)
        screen()
        tap("lasting geofence", "location.lasting added")
        tap("activity updates", "activity.updates requested")
        tap("activity transitions", "activity.transitions requested")
        tap("slow updates", "location.slow requested", "location.slow update")
        move(inside)
        check(bool(told(entered)), f"{how}: inside the geofence before the restart")

        restart(2)
        activity = ctl(port, "gms activity") or ""
        check(activity.endswith("1 update requests, 1 transition requests"), f"{how}: the activity requests are kept ({activity})")
        move(inside)
        check("gms-fixture: " + entered not in a.text()[mark:], f"{how}: still inside the geofence, so no second ENTER")
        check("gms-fixture: location.slow update" not in a.text()[mark:], f"{how}: nor an update before its ten minutes")
        move(outside)
        move(inside)
        check(bool(told(entered)), f"{how}: out and in again: the geofence is kept")

        screen()
        tap("mock", "location.mock on", "location.mocked ok lat=48.858400")
        restart(3)
        move(inside)
        check(bool(told(entered)), f"{how}: a real fix reaches the geofence: mock mode ended with the process")
        screen()
        check(bool(told("location.last ok lat=37.566500")), f"{how}: and the app reads the real location")
        tap("remove activity", "activity.removed updates", "activity.removed transitions")
        activity = ctl(port, "gms activity") or ""
        check(activity.endswith("0 update requests, 0 transition requests"), f"{how}: the app's removal finds them ({activity})")
    finally:
        a.quit()


def plain(apksim, apk, out, warm):
    how = "warm" if warm else "cold"
    env = {} if warm else {"APKSIM_STANDBY": "0"}
    if warm and not standby(apksim, apk, out, env):
        return
    a = Launch(apksim, apk, out, "plain-" + how, env, ["--fresh"])
    try:
        port = a.up()
        check(port is not None, f"{how}: the app is up ({a.log})")
        if port is None:
            return
        if warm:
            check("[apksim] handoff" in a.text(), "warm: the launch came from a standby")
            time.sleep(3)  # the standby the restarted launch is handed to
        pid, slot = stat(port, "pid"), stat(port, "data")
        check(bool(slot) and slot.endswith("/rchk-0"), f"{how}: the instance holds a data slot ({slot})")
        marker = os.path.join(slot or out, "files", "restart-check-marker")
        os.makedirs(os.path.dirname(marker), exist_ok=True)
        with open(marker, "w") as f:
            f.write("written before the restart")
        check((ctl(port, RESTART) or "").startswith("opening"), f"{how}: the restart screen opens")
        check(until(lambda: len(a.ports()) >= 2, 60), f"{how}: a second launch announces its control port")
        check(a.up(2) == port, f"{how}: the same control port, {port} ({a.ports()})")
        text = a.text()
        check(re.search(r"\[apksim\] restart: the app started \.MainActivity \(NEW_TASK\|CLEAR_TASK\) \d+ ms before "
                        r"Runtime\.exit\(0\), restarting its process; launching it again", text) is not None,
              f"{how}: the restart line")
        check("[apksim] exit " not in text, f"{how}: no exit line for the restart")
        check((ctl(port, "activity") or "").endswith(".MainActivity"), f"{how}: back at the launcher activity")
        pid2 = stat(port, "pid")
        check(a.p.poll() is None, f"{how}: the launch's process is still the one its shell waits for")
        check(pid2 != pid if warm else pid2 == str(a.p.pid), f"{how}: {'another JVM' if warm else 'the same PID'} ({pid} -> {pid2})")
        check(stat(port, "data") == slot, f"{how}: the same data slot")
        check(os.path.exists(marker), f"{how}: what was written before the restart is there (--fresh did not empty the slot again)")
        if warm:
            check(text.count("[apksim] handoff") >= 2, "warm: the restarted launch came from a standby too")
        else:
            # Twice more by killProcess, then a fourth within the minute: the exit stands.
            for n in (3, 4):
                ctl(port, "open apksim://exit?kind=restart-kill")
                check(until(lambda: len(a.ports()) >= n, 60) and a.up(n) == port, f"cold: restart {n - 1} (killProcess) comes back on {port}")
            ctl(port, RESTART)
            check(until(lambda: a.p.poll() is not None, 30), "cold: the fourth restart within a minute ends the instance")
            text = a.text()
            check("not launched again (it restarted 4 times within 60 s)" in text and "[apksim] exit 0: the app called Runtime.exit(0)" in text,
                  "cold: its restart line says why, and the exit line follows")
            check(a.p.poll() == 0, f"cold: the instance exits with the app's own status ({a.p.poll()})")
    finally:
        a.quit()
    if not warm:
        b = Launch(apksim, apk, out, "plain-off", env, ["--no-relaunch-on-exit"])
        try:
            port = b.up()
            ctl(port, RESTART) if port else None
            check(port is not None and until(lambda: b.p.poll() is not None, 30), "--no-relaunch-on-exit: the restart ends the instance")
            check("not launched again (--no-relaunch-on-exit)" in b.text() and len(b.ports()) == 1, "--no-relaunch-on-exit: the line says so, and no second launch")
        finally:
            b.quit()


def session_restarts(s, what, inspect=False):
    """A session at its first frame: its app restarts and comes back for the same socket."""
    s.pump(10, until=lambda: s.stats.get("pid", 0) > 0)
    pid = s.stats.get("pid")
    n, t = len(s.frames), len(s.texts)
    rules = inspect and s.ws is not None
    if rules:
        # Issue 710: rules (and logcat) set before the restart are the session's to keep.
        s.ws.send("inspect rule add GET /kept/* 200 0 text/plain a2VwdA==")
        s.ws.send("logcat on")
        s.pump(10, until=lambda: any(x.startswith("n r rule {") for x in s.texts[t:]))
    s.ws.send(RESTART)
    check(s.pump(60, until=lambda: any(x.startswith('d {"restart":1') for x in s.texts[t:])), f"{what}: the tab hears d {{\"restart\":1}}")
    at = len(s.frames)
    ok = s.pump(120, until=lambda: any(x.startswith("p first frame after ") for x in s.texts[t:]) and len(s.frames) > at)
    check(ok, f"{what}: frames again and a first-frame line, on the same socket")
    check(not any(x.startswith("x ") for x in s.texts[t:]), f"{what}: the session did not end")
    s.stats = {}
    s.ws.send("stats")
    s.pump(15, until=lambda: s.stats.get("pid", 0) > 0)
    check(s.stats.get("pid", 0) > 0 and s.stats.get("pid") != pid, f"{what}: a new instance ({pid} -> {s.stats.get('pid')})")
    # Home, Trips, back: the app is at its launcher activity and takes input.
    got = s.after(["touch down 350 1690", "touch up 350 1690"], 3)
    check(len(got) > 0, f"{what}: a touch after the restart draws frames ({len(got)})")
    if rules:
        check(any(x.startswith('d {"restart":1,"kept":{"rules":1,"logcat":true}}') for x in s.texts[t:]), f"{what}: the restart says what was kept")
        u = len(s.texts)
        s.ws.send("inspect rule list")
        s.pump(10, until=lambda: any(x.startswith("n r rule [") for x in s.texts[u:]))
        lst = [x for x in s.texts[u:] if x.startswith("n r rule [")]
        check(bool(lst) and "/kept/*" in lst[0], f"{what}: the rule is in the new instance's list ({lst[:1]})")
    return pid


def serve_session(url, token, app, inspect=False):
    if app is None:
        st, body = sc.http(url, "/api/apps", token)
        apps = json.loads(body) if st == 200 else []
        app = apps[0]["id"] if apps else None
    if app is None:
        check(False, "serve: the server lists an app")
        return
    s = sc.Session(url, token, app, "phone")
    check(s.ws.status == 101 and s.pump(180, until=lambda: len(s.frames) > 0), "serve: a session's first frame")
    if not s.frames:
        return
    session_restarts(s, "serve", inspect)
    s.ws.send("", op=8, raw=b"")


def serve(apksim, apk, out):
    port = free_port()
    log = open(os.path.join(out, "serve.log"), "w")
    state = tempfile.mkdtemp(prefix="restart-check-serve-")
    p = subprocess.Popen([apksim, "serve", "--port", str(port), "--apps", apk, "--inspect-network", "--allow-logcat"], stdout=subprocess.DEVNULL, stderr=log,
                         env=dict(os.environ, APKSIM_HOME=state))
    try:
        url = f"http://127.0.0.1:{port}"
        up = until(lambda: p.poll() is None and sc.http(url, "/api/health")[0] == 200 if listening(port) else False, 60, 0.3)
        check(bool(up), f"serve: the server is up ({log.name})")
        if up:
            serve_session(url, None, None, True)
    finally:
        p.terminate()
        try:
            p.wait(20)
        except subprocess.TimeoutExpired:
            p.kill()
        shutil.rmtree(state, ignore_errors=True)


def beam(apksim, apk, out):
    import hashlib
    bc = load("beam-check")
    state = tempfile.mkdtemp(prefix="restart-check-beam-")
    env = dict(os.environ, APKSIM_HOME=state, APKSIM_BEAM_CONSENT="allow")
    gp, origin = free_port(), "http://restart.beam-check.test"
    log = open(os.path.join(out, "beam-agent.log"), "w")
    g = subprocess.Popen([apksim, "beam", "--port", str(gp)], stdout=subprocess.DEVNULL, stderr=log, env=env)
    try:
        if not bc.wait_up(gp, "/beam/hello"):
            check(False, f"beam: the agent is up ({log.name})")
            return
        with open(apk, "rb") as f:
            body = f.read()
        grant, _ = bc.begin(gp, origin, {"sha256": hashlib.sha256(body).hexdigest(), "name": "restart-check.apk", "size": len(body), "options": []}, body)
        s = bc.open_session(gp, grant, origin)
        check(len(s.frames) > 0, "beam: a session's first frame")
        if s.frames:
            session_restarts(s, "beam")
            s.ws.send("", op=8, raw=b"")
            time.sleep(2)
    finally:
        g.terminate()
        try:
            g.wait(30)
        except subprocess.TimeoutExpired:
            g.kill()
        # The agent leaves its standby for its next start (launchd's); this agent has none. The standby is named for this
        # state folder, so only this environment's --stop-standbys finds it.
        subprocess.run([apksim, "--stop-standbys"], env=env, capture_output=True)
        shutil.rmtree(state, ignore_errors=True)
        shutil.rmtree(bc.STATE, ignore_errors=True)


def listening(port):
    try:
        socket.create_connection(("127.0.0.1", port), timeout=1).close()
        return True
    except OSError:
        return False


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("apk", nargs="?")
    ap.add_argument("--apksim", default=os.path.join(os.path.dirname(HERE), "apksim"))
    ap.add_argument("--only", choices=["plain", "gms", "serve", "beam"])
    ap.add_argument("--gms-apk", default=os.path.join(os.path.dirname(HERE), "testapks/gms-fixture/build/outputs/apk/debug/gms-fixture-debug.apk"),
                    help="the Play services fixture, for gms (testapks/gms-fixture/build.sh builds it)")
    ap.add_argument("--out", help="where the logs go (default: a temporary folder)")
    ap.add_argument("--serve-url", help="check a session of this running server instead")
    ap.add_argument("--token", help="that server's token file")
    ap.add_argument("--inspect", action="store_true", help="that server runs --inspect-network and --allow-logcat: check they are kept")
    ap.add_argument("--app", help="that server's app id (default: the first listed)")
    a = ap.parse_args()
    if a.serve_url:
        token = open(a.token).read().strip() if a.token else None
        serve_session(a.serve_url.rstrip("/"), token, a.app, a.inspect)
    else:
        if not a.apk:
            ap.error("an APK, or --serve-url")
        apk = os.path.abspath(a.apk)
        out = a.out or tempfile.mkdtemp(prefix="restart-check-")
        os.makedirs(out, exist_ok=True)
        mac = sys.platform == "darwin"
        if a.only in (None, "plain"):
            plain(a.apksim, apk, out, False)
            if mac:
                plain(a.apksim, apk, out, True)
        if a.only in (None, "gms"):
            gms_state(a.apksim, apk, out, False)
            if mac:
                gms_state(a.apksim, apk, out, True)
            fixture = os.path.abspath(a.gms_apk)
            check(os.path.isfile(fixture), f"the Play services fixture is built ({fixture}: testapks/gms-fixture/build.sh)")
            if os.path.isfile(fixture):
                gms_registrations(a.apksim, fixture, out, False)
                if mac:
                    gms_registrations(a.apksim, fixture, out, True)
        if a.only in (None, "serve"):
            serve(a.apksim, apk, out)
        if a.only in (None, "beam") and mac:
            beam(a.apksim, apk, out)
        print("logs: " + out)
    if sc.FAILED:
        print(f"{len(sc.FAILED)} check(s) failed")
        sys.exit(1)
    print("restart check passed")


if __name__ == "__main__":
    main()
