#!/usr/bin/env python3
"""Runs an app beside Google's own Play Store and Play services (--play-services real, docs/internals/play-services-real.md),
each in an apksim instance of its own, headless, with this script as their system process: what `apksim os`
(native/shell.m) relays between apps (bound services, providers, broadcasts, activity starts and results), without its
window. scripts/crossapp-check.py is the same protocol under test.

Usage: scripts/gms-real-run.py GAPPS APP [--logs DIR] [--window]   (APP: an APK, or a folder of base.apk and splits)

GAPPS holds com.google.android.gms/, com.android.vending/ (their APKs) and com.google.android.gsf/. The instances start
one after the other, each once the machine's 1-minute load is below 40, on the control ports printed (drive them with
scripts/drive.py). With --window the app and the Play Store open windows (Play services and the Services Framework stay
headless). Ctrl-C or SIGTERM quits them all.
"""
import argparse
import itertools
import os
import queue
import re
import signal
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

MARK = "[apksim] system: "
ROOT = Path(__file__).resolve().parent.parent
PORTS = {"gsf": 7565, "gms": 7562, "vending": 7566, "app": 7561}


class Instance:
    def __init__(self, name, apk, peer_apk):
        self.name, self.apk, self.peer_apk, self.port = name, apk, peer_apk, PORTS[name]
        self.proc = None
        self.ready = False  # takes commands: broadcasts before that have no receiver to reach
        self.commands = queue.Queue()

    def start(self, others, log, options):
        peers = [arg for other in others for arg in ("--peer", other.peer_apk)]
        self.proc = subprocess.Popen(
            [str(ROOT / "apksim"), "--play-services", "real", "--anr-timeout", "0", "--control", str(self.port),
             *options, *peers, self.apk],
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace",
            bufsize=1, env=dict(os.environ, APKSIM_STANDBY="0", APKSIM_LOGCAT="1"))
        # The log holds the account's name: the user's alone.
        out = os.fdopen(os.open(log, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w")
        threading.Thread(target=self._read, args=(out,), daemon=True).start()
        threading.Thread(target=self._send, daemon=True).start()

    def _read(self, out):
        for line in self.proc.stdout:
            out.write(line)
            out.flush()
            if line.startswith(MARK):
                events.put((self, line[len(MARK):].rstrip("\n").split(" ")))
        out.close()
        print(f"gms-real-run: {self.name} ended", flush=True)

    def ctl(self, command, timeout=60.0):
        with socket.create_connection(("127.0.0.1", self.port), timeout=timeout) as s:
            s.sendall((command + "\n").encode())
            reply = b""
            while not reply.endswith(b"\n"):
                chunk = s.recv(1 << 20)
                if not chunk:
                    break
                reply += chunk
        return reply.decode(errors="replace").strip()

    def send(self, command):
        """In order, on a thread of its own: a busy instance holds up only what goes to it."""
        self.commands.put(command)

    def _send(self):
        while True:
            self.tell(self.commands.get())

    def tell(self, command):
        verb = " ".join(command.split(" ")[:2])
        try:
            reply = self.ctl(command)
            if reply.startswith("error"):
                print(f"gms-real-run: {self.name}: {verb}: {reply}", flush=True)
        except OSError as e:
            print(f"gms-real-run: {self.name}: {verb}: {e}", flush=True)

    def quit(self):
        if self.proc is None or self.proc.poll() is not None:
            return
        try:
            self.ctl("quit", 5)
        except OSError:
            pass
        try:
            self.proc.wait(15)
        except subprocess.TimeoutExpired:
            self.proc.kill()


events = queue.Queue()


def route(instances):
    by_apk = {i.peer_apk: i for i in instances}
    tokens = itertools.count(1)
    binds = {}  # token: (the app that asked, its id, the app asked, a provider's)
    requests = {}  # token: (the app that started for a result, its id)
    while True:
        source, words = events.get()
        verb = words[0]
        if verb in ("bind", "provider", "start") and len(words) >= 4:
            target = by_apk.get(" ".join(words[3:]))
            print(f"gms-real-run: {source.name} -> {target.name if target else '?'}: {verb}", flush=True)
            if target is None:
                continue
            token = next(tokens)
            if verb == "start":
                if words[1] == "0":
                    token = 0
                else:
                    requests[token] = (source, words[1])
                target.send(f"system deliver {token} {words[2]}")
            else:
                binds[token] = (source, words[1], target, verb == "provider")
                target.send(f"system bind {token} {words[2]}")
        elif verb in ("bound", "unbound") and int(words[1]) in binds:
            client, rid, _, provider = binds[int(words[1])]
            reply = f"system bound {rid} {words[2]} {words[3]}" if verb == "bound" else f"system unbound {rid}"
            if provider:
                # The asking thread may be the client's main thread: past the commands queued for it.
                threading.Thread(target=client.tell, args=(reply,), daemon=True).start()
            else:
                client.send(reply)
        elif verb == "unbind":
            for token, (client, rid, target, _) in list(binds.items()):
                if client is source and rid == words[1]:
                    target.send(f"system unbind {token}")
                    del binds[token]
        elif verb == "result" and len(words) == 4 and int(words[1]) in requests:
            client, rid = requests.pop(int(words[1]))
            client.send(f"system result {rid} {words[2]} {words[3]}")
        elif verb == "broadcast" and len(words) >= 3:
            named = " ".join(words[2:])
            for target in instances:
                if target is not source and target.ready and named in ("-", target.peer_apk):
                    target.send(f"system broadcast {words[1]}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("gapps", type=Path)
    parser.add_argument("app", type=Path)
    parser.add_argument("--logs", type=Path, default=Path("/tmp/apksim-gms-real"))
    parser.add_argument("--window", action="store_true", help="show the app's and the Play Store's screens")
    args = parser.parse_args()
    args.logs.mkdir(mode=0o700, parents=True, exist_ok=True)
    gapps, app = args.gapps.resolve(), args.app.resolve()
    gsf = gapps / "com.google.android.gsf" / "GoogleServicesFramework.apk"
    instances = [
        Instance("gsf", str(gsf), str(gsf)),
        Instance("gms", str(gapps / "com.google.android.gms"), str(gapps / "com.google.android.gms" / "base.apk")),
        Instance("vending", str(gapps / "com.android.vending"), str(gapps / "com.android.vending" / "base.apk")),
        Instance("app", str(app), str(app / "base.apk" if app.is_dir() else app)),  # splits: a folder, peers get the base
    ]

    def stop(*_):
        for i in reversed(instances):
            i.quit()
        sys.exit(0)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    threading.Thread(target=route, args=(instances,), daemon=True).start()
    for i in instances:
        while os.getloadavg()[0] >= 40:
            time.sleep(60)
        shown = args.window and i.name in ("app", "vending")
        i.start([o for o in instances if o is not i], args.logs / f"{i.name}.log",
                (["--window", "front"] if shown else ["--headless"]) + ([] if i.name == "app" else ["--no-activity"]))
        while True:
            if i.proc.poll() is not None:
                print(f"gms-real-run: {i.name} did not start: {args.logs / (i.name + '.log')}", flush=True)
                stop()
            try:
                if "pong" in i.ctl("ping", 5):
                    break
            except OSError:
                pass
            time.sleep(2)
        i.ready = True
        print(f"gms-real-run: {i.name} on port {i.port}", flush=True)
        if i.name == "gms":
            # A device's Play services has long filled gservices (the GSF id among it) before the Play Store runs, and
            # the Play Store reads it once.
            deadline = time.monotonic() + 180
            while ("main difference update completed" not in (args.logs / "gms.log").read_text(errors="replace")
                   and time.monotonic() < deadline):
                time.sleep(2)
    print("gms-real-run: ready", flush=True)
    while True:
        signal.pause()


if __name__ == "__main__":
    main()
