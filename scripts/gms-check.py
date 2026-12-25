#!/usr/bin/env python3
"""Checks the Play services simulation (--play-services sim, docs/internals/play-services.md) on testapks/gms-fixture.

    scripts/gms-check.py [off|sim|all] [--only NAME] [--apk PATH] [--cold|--warm] [--record-baseline]

The fixture APK is not committed: build it first (testapks/gms-fixture/build.sh, needs an Android SDK) or name it with
--apk. Each module scripts/gms_checks/NAME.py has one `run(ctx)`, called once per mode (ctx.mode, "off" or "sim") and
way of launching (ctx.cold): a cold JVM, then a standby's hand-off. --record-baseline writes the fixture's lines with
the simulation off to scripts/gms_checks/baseline-off.txt: run it only on a runtime without the change under test.
Exits 1 if any check fails."""
import argparse
import importlib
import os
from pathlib import Path
import platform
import re
import socket
import subprocess
import sys
import threading
import time
import traceback

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "testapks/gms-fixture/build/outputs/apk/debug/gms-fixture-debug.apk"
CLIENT = ROOT / "work/runtime/apksim-client"
OUT = ROOT / "work/gms-check"
# A missing file is skipped.
MODULES = ["availability", "location", "fcm", "signin", "oauth", "billing", "integrity", "adsid", "safetynet", "wear",
           "analytics", "replay", "instrument"]
LINE = re.compile(r"gms-fixture: (.*)$")


class App:
    """One launched instance. wait_line and lines look at what was logged since the last open() (or the launch)."""

    def __init__(self, ctx, options, fresh, name, apk, bundle=None):
        self.ctx = ctx
        self.output = []
        self.port = None
        self.since = 0
        self.changed = threading.Condition()
        env = dict(os.environ, APKSIM_LOGCAT="1", APKSIM_COLD_WHY_LOG="1")
        env.pop("APKSIM_STANDBY", None)
        if ctx.cold:
            env["APKSIM_STANDBY"] = "0"
        else:
            standby_ready("n" if "--no-network" in options else "")
        command = [str(ROOT / "apksim"), *(["replay"] if bundle else []), "--headless", "--control", "0",
                   *(["--fresh"] if fresh else []), *options, str(bundle or apk)]
        self.log_file = OUT / (name + ".log")
        self.process = subprocess.Popen(command, cwd=ROOT, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, text=True, errors="replace")
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        self._wait(lambda: self.port is not None or self.process.poll() is not None, 180)
        if self.port is None:
            self.quit()
            raise AssertionError(f"no control port ({self.log_file}):\n" + "\n".join(self.output[-20:]))
        self.socket = socket.create_connection(("127.0.0.1", self.port), timeout=30)
        self.stream = self.socket.makefile("rw")
        self.command("wait 500")
        # A warm run that went cold would check nothing that a cold run does not.
        cold_why = [line for line in self.output if line.startswith("[apksim] cold launch: ")]
        if not ctx.cold and cold_why:
            ctx.expect(False, "launched warm: " + cold_why[0])

    def _read(self):
        with open(self.log_file, "w", encoding="utf-8") as log:
            for line in self.process.stdout:
                line = line.rstrip("\n")
                log.write(line + "\n")
                log.flush()
                with self.changed:
                    self.output.append(line)
                    port = re.match(r"\[apksim\] control port (\d+)", line)
                    if port:
                        self.port = int(port.group(1))
                    self.changed.notify_all()
        with self.changed:
            self.changed.notify_all()

    def _wait(self, ready, timeout):
        end = time.time() + timeout
        with self.changed:
            while not ready():
                left = end - time.time()
                if left <= 0:
                    return False
                self.changed.wait(min(left, 0.2))
        return True

    def command(self, line):
        """One control command's one-line answer."""
        if line.startswith("wait ") and line.split()[1].isdigit():
            time.sleep(int(line.split()[1]) / 1000)
            return "ok"
        self.stream.write(line + "\n")
        self.stream.flush()
        return self.stream.readline().rstrip("\n")

    def mark(self):
        with self.changed:
            self.since = len(self.output)

    def open(self, url):
        self.mark()
        return self.command("open " + url)

    def lines(self):
        """The fixture's "ITEM RESULT" lines since the mark."""
        with self.changed:
            return [m.group(1) for m in (LINE.search(line) for line in self.output[self.since:]) if m]

    def wait_line(self, prefix, timeout=30):
        """The first fixture line since the mark that starts with prefix, or None after timeout seconds."""
        found = []

        def ready():
            found[:] = [m.group(1) for m in (LINE.search(line) for line in self.output[self.since:])
                        if m and m.group(1).startswith(prefix)]
            return bool(found) or self.process.poll() is not None

        self._wait(ready, timeout)
        return found[0] if found else None

    def pid(self):
        """The instance's JVM (a warm launch's is the standby's, not this process)."""
        return int(re.search(r"\bpid=(\d+)", self.command("stats")).group(1))

    def threads(self):
        """The instance's thread names: jcmd's dump on a Mac, /proc's on Linux (the image's JRE has no jcmd)."""
        if platform.system() == "Linux":
            names = []
            for comm in Path(f"/proc/{self.pid()}/task").glob("*/comm"):
                try:
                    names.append(comm.read_text(errors="replace"))
                except OSError:
                    pass  # a thread that ended since the listing
            return "".join(names)
        jdk = (ROOT / "work/jdk.path").read_text().strip() if (ROOT / "work/jdk.path").exists() else ""
        jcmd = (ROOT / jdk / "bin/jcmd") if jdk else Path("jcmd")
        return subprocess.run([str(jcmd), str(self.pid()), "Thread.print"], capture_output=True, text=True,
                              check=True).stdout

    def quit(self):
        if self.process.poll() is None:
            if self.port is not None:
                try:
                    self.command("quit")
                except OSError:
                    pass
            try:
                self.process.wait(30)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        self.reader.join(5)


def standby_ready(flags, timeout=60):
    """Waits for this folder's standby with these sandbox flags, starting one if none is coming (as bench.py does)."""
    sock = subprocess.run([str(CLIENT), "sock", str(ROOT), flags], capture_output=True, text=True,
                          check=True).stdout.strip()
    if not os.path.exists(sock):
        subprocess.run([str(ROOT / "apksim"), "--spawn-standby", flags], check=True)
    end = time.time() + timeout
    while not os.path.exists(sock):
        if time.time() > end:
            raise AssertionError("no standby came up (" + sock + ")")
        time.sleep(0.1)


class Context:
    def __init__(self, apk, mode, cold, name):
        self.apk, self.mode, self.cold, self.name = apk, mode, cold, name
        self.apps = []
        self.failures = 0
        self.launches = 0

    def launch(self, options=(), fresh=True, mode=None, bundle=None, apk=None):
        """An instance of the fixture (or apk=), with --play-services sim in the sim mode (mode= overrides ctx.mode). With
        bundle=, `apksim replay` of that recording with these options alone."""
        options = list(options)
        if bundle:
            fresh = False  # it would erase the data the checkpoint restored
        elif (mode or self.mode) == "sim" and "--play-services" not in options:
            options = ["--play-services", "sim", *options]
        self.launches += 1
        way = "cold" if self.cold else "warm"
        app = App(self, options, fresh, f"{self.name}-{self.mode}-{way}-{self.launches}", apk or self.apk, bundle)
        self.apps.append(app)
        return app

    def expect(self, cond, message):
        way = "cold" if self.cold else "warm"
        print(f"{'ok  ' if cond else 'FAIL'} {self.name} [{self.mode} {way}] {message}")
        if not cond:
            self.failures += 1
        return cond


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", nargs="?", default="all", choices=["off", "sim", "all"])
    parser.add_argument("--only", help="one module's name")
    parser.add_argument("--apk", type=Path, default=APK)
    way = parser.add_mutually_exclusive_group()
    way.add_argument("--cold", action="store_true")
    way.add_argument("--warm", action="store_true")
    parser.add_argument("--record-baseline", action="store_true")
    args = parser.parse_args()
    if not args.apk.is_file():
        sys.exit(f"gms-check: no fixture APK at {args.apk}: build it with testapks/gms-fixture/build.sh")
    OUT.mkdir(parents=True, exist_ok=True)
    sys.path.insert(0, str(ROOT / "scripts"))
    sys.dont_write_bytecode = True
    if args.record_baseline:
        context = Context(args.apk.resolve(), "off", True, "baseline")
        try:
            importlib.import_module("gms_checks.availability").record_baseline(context)
        finally:
            for app in context.apps:
                app.quit()
        return
    names = [args.only] if args.only else [n for n in MODULES if (ROOT / f"scripts/gms_checks/{n}.py").is_file()]
    if not names:  # "all passed" with nothing run would hide a copy of this script without its modules beside it
        sys.exit(f"gms-check: no check modules in {ROOT / 'scripts/gms_checks'}")
    modes = ["off", "sim"] if args.mode == "all" else [args.mode]
    colds = [True] if args.cold else [False] if args.warm else [True] if platform.system() != "Darwin" else [True, False]
    failures = 0
    for name in names:
        module = importlib.import_module("gms_checks." + name)
        for mode in modes:
            for cold in colds:
                context = Context(args.apk.resolve(), mode, cold, name)
                try:
                    module.run(context)
                except Exception:
                    traceback.print_exc()
                    context.expect(False, "ran to the end")
                finally:
                    for app in context.apps:
                        app.quit()
                failures += context.failures
    subprocess.run([str(ROOT / "apksim"), "--stop-standbys"], stdout=subprocess.DEVNULL)
    print(f"gms-check: {failures} failed" if failures else "gms-check: all passed")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
