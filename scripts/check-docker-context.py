#!/usr/bin/env python3
"""Every file the Dockerfile copies from its build context is one scripts/docker-build.sh puts there: the context is
assembled file by file, so a COPY of one it does not fails the image build. No Docker."""
import pathlib, re, sys

ROOT = pathlib.Path(__file__).resolve().parent.parent


def main():
    build = (ROOT / "scripts" / "docker-build.sh").read_text()
    dockerfile = (ROOT / "docker" / "Dockerfile").read_text().replace("\\\n", " ")
    sources = []
    for line in dockerfile.splitlines():
        words = line.split()
        if words[:1] != ["COPY"] or any(w.startswith("--from=") for w in words):
            continue
        sources += [w for w in words[1:-1] if not w.startswith("--")]
    # As docker-build.sh names what it puts in the context: "$ROOT/scripts/NAME", "$ROOT/NAME" or "$CTX/NAME".
    missing = [s for s in sources
               if not re.search(r'(\$CTX|\$ROOT|\$ROOT"?/scripts|\$ROOT/work)/' + re.escape(s) + r'(?=["/\s]|$)', build, re.M)]
    for name in missing:
        print(f"check-docker-context: docker/Dockerfile copies {name}, which scripts/docker-build.sh puts in no context",
              file=sys.stderr)
    if not sources:
        print("check-docker-context: no COPY found in docker/Dockerfile", file=sys.stderr)
    elif not missing:
        print(f"check-docker-context: {len(sources)} sources of docker/Dockerfile are in docker-build.sh's context")
    return 1 if missing or not sources else 0


sys.exit(main())
