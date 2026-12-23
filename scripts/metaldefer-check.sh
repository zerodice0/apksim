#!/bin/bash
# The Mac's put-off Metal compiles (native/metaldefer.c), called as ANGLE calls them on the Mac's own Metal device: functions
# from the stand-in library, many programs at once, programs deleted while compiling, refused sources and no working compiler
# (no abort, no functions), and the disk cache's entry of a refused program removed (with native/shadercache.c). Mac only;
# needs no build, no ANGLE and no app. Part of native-loader-check.sh (ci.yml's `mac-native`).
#   scripts/metaldefer-check.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[[ "$(uname -s)" == Darwin ]] || { echo "metaldefer-check.sh: the Mac's Metal compiles, on a Mac only" >&2; exit 1; }
T="$(mktemp -d -t metaldefer-check)"
trap 'rm -rf "$T"' EXIT
for c in metaldefer shadercache; do
  clang -O1 -Wall -Werror -I"$ROOT/native" -c -o "$T/$c.o" "$ROOT/native/$c.c"
done
clang -O1 -Wall -Werror -fobjc-arc -I"$ROOT/native" -c -o "$T/check.o" "$ROOT/scripts/metaldefer-check.m"
clang -o "$T/check" "$T/check.o" "$T/metaldefer.o" "$T/shadercache.o" -framework Foundation -framework Metal -framework CoreFoundation -lobjc
fail=0
for case in compile many released refused cache; do
  APKSIM_SHADER_CACHE_DIR="$T/cache-$case" "$T/check" "$case" > "$T/$case.log" 2>&1 ||
    { echo "metaldefer-check.sh: $case failed (status $?)" >&2; tail -20 "$T/$case.log" >&2; fail=1; }
done
[[ $fail == 0 ]] && echo "metaldefer-check: ok"
exit $fail
