#!/usr/bin/env python3
"""drive.py and ctl.py print no secret of a command they send (scripts/control_log.py), and the launcher and
gms-real-setup.py name the same legacy HTTP library. No instance."""
import pathlib, re, sys

from control_log import shown

ROOT = pathlib.Path(__file__).resolve().parent.parent
SECRET = "s3cret"
# Each command the control log hides something of (Host.run), with SECRET where it hides.
HIDDEN = [
    "type s3cret value", "type64 s3cret==", "clipboard set s3cret", "autofill fill User=a&Password=s3cret",
    "devpush com.example s3cret", "system deliver 3 s3cret", "system result 3 s3cret", "system bind 4 s3cret",
    "system broadcast s3cret", "gms signin password add ID s3cret", "gms signin password add ID s3cret https://a.example",
    "gms signin password set s3cret",
]
KEPT = ["tap 1 2", "key DEL", "key A ctrl", "clipboard get", "autofill", "gms signin password list", "open app://x"]


def main():
    bad = [f"{c!r} is printed as {shown(c)!r}" for c in HIDDEN if SECRET in shown(c)]
    bad += [f"key {k} shows the key" for k in ("s", "3", "PERIOD") if shown(f"key {k}") != "key (a character)"]
    bad += [f"{c!r} is printed as {shown(c)!r}" for c in KEPT if shown(c) != c]
    for name in ("drive.py", "ctl.py"):
        if "from control_log import shown" not in (ROOT / "scripts" / name).read_text():
            bad.append(f"{name} does not use control_log.shown")
    for name, text in (("docker/Dockerfile", None), ("scripts/package-release.sh", None)):
        if "control_log.py" not in (ROOT / name).read_text():
            bad.append(f"{name} copies drive.py without control_log.py")
    setup = (ROOT / "scripts" / "gms-real-setup.py").read_text()
    jar = re.search(r'^NAME = "(.*-(\d+)\.jar)"', setup, re.M)
    made = re.search(r'^MADE_BY = b"apksim legacy (\d+)"', setup, re.M)
    if not jar or not made or jar[2] != made[1]:
        bad.append("gms-real-setup.py: NAME and MADE_BY do not carry the same version")
    elif f'"$STATE/real/{jar[1]}"' not in (ROOT / "apksim").read_text():
        bad.append(f"apksim does not add {jar[1]}")
    for line in bad:
        print(f"check-control-log: {line}", file=sys.stderr)
    if not bad:
        print(f"check-control-log: {len(HIDDEN)} commands hidden, {len(KEPT)} kept, the library's name agrees")
    return 1 if bad else 0


sys.exit(main())
