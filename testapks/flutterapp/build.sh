#!/usr/bin/env bash
# Builds the Flutter fixture's six APKs (arm64-v8a and x86_64; release, profile, debug) into
# build/app/outputs/flutter-apk/. FLUTTER is the flutter command (default: the one on PATH); FLUTTER_MODES the modes
# (default "release profile debug"; ci.yml builds release only). The APKs are not committed: libflutter.so alone
# makes each 16-73 MB. docs/internals/flutter.md.
set -euo pipefail
cd "$(dirname "$0")"
FLUTTER="${FLUTTER:-flutter}"
for mode in ${FLUTTER_MODES:-release profile debug}; do
  "$FLUTTER" build apk "--$mode" --target-platform android-arm64,android-x64 --split-per-abi
done
ls -l build/app/outputs/flutter-apk/*.apk
