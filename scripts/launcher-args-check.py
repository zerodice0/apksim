#!/usr/bin/env python3
"""The launcher's argument handling, with /bin/bash (3.2 on a Mac) and no JVM, APK or build.

Usage: launcher-args-check.py
A launch with no APK or an option that lacks its value exits 2 with a reason and the usage on stderr, and a subcommand
given no further argument does not stop on an unbound variable. APKSIM_JAVA is `true`, so nothing is started.
"""
import os, shutil, subprocess, sys, tempfile

LAUNCHER = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "apksim")
# (arguments, the reason on stderr's first line)
NO_LAUNCH = [
    ([], "no APK given"),
    (["--locale", "fr"], "no APK given"),
    (["-e", "class"], "-e takes KEY VALUE"),
    (["--network", "record"], "--network record takes FILE"),
    (["--standby"], "--standby takes a socket path"),
    (["replay"], "no APK given"),  # with no JVM its plan is empty, and it launches the empty plan
]
SUBCOMMANDS = [["serve"], ["skin"], ["rec", "view"], ["rec", "secrets"]]


def main():
    failed = []
    with tempfile.TemporaryDirectory() as tmp:
        # Nothing saved by whoever runs this: no defaults, device profile, pinned release or state of theirs.
        env = {k: v for k, v in os.environ.items() if not k.startswith("APKSIM_")}
        env.update(HOME=tmp, XDG_CONFIG_HOME=tmp, APKSIM_HOME=tmp, APKSIM_STANDBY="0", APKSIM_JAVA=shutil.which("true"))

        def run(args):
            return subprocess.run(["/bin/bash", LAUNCHER, *args], cwd=tmp, env=env, stdin=subprocess.DEVNULL,
                                  capture_output=True, text=True, timeout=60)

        for args, reason in NO_LAUNCH:
            r = run(args)
            first = r.stderr.partition("\n")[0]
            if r.returncode != 2 or r.stdout or first != f"apksim: {reason}" or "\nUsage: apksim" not in r.stderr:
                failed.append(f"apksim {' '.join(args)}: exit {r.returncode}, stdout {r.stdout[:200]!r}, stderr {r.stderr[:200]!r}")
        for args in SUBCOMMANDS:
            r = run(args)
            if r.returncode or "unbound variable" in r.stderr:
                failed.append(f"apksim {' '.join(args)}: exit {r.returncode}, stderr {r.stderr[:200]!r}")
    for line in failed:
        print(line, file=sys.stderr)
    if failed:
        sys.exit(1)
    print(f"launcher argument check ok: {len(NO_LAUNCH) + len(SUBCOMMANDS)} calls")


if __name__ == "__main__":
    main()
