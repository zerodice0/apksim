#!/bin/bash
# The GL shader cache's two callbacks (native/shadercache.c), called directly: store and load, the size alone for a small
# buffer, another key, what its watcher is told, damaged files, which library builds share a folder, and a folder that
# cannot be opened. Mac only
# (Linux has no such cache); needs no build, no ANGLE and no app. Part of native-loader-check.sh (ci.yml's `mac-native`).
#   scripts/shadercache-check.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[[ "$(uname -s)" == Darwin ]] || { echo "shadercache-check.sh: the Mac's shader cache, on a Mac only" >&2; exit 1; }
T="$(mktemp -d -t shadercache-check)"
trap 'chmod -R u+rwx "$T" 2>/dev/null || true; rm -rf "$T"' EXIT
clang -O1 -Wall -Werror -I"$ROOT/native" -o "$T/check" "$ROOT/scripts/shadercache-check.c" "$ROOT/native/shadercache.c"
mkdir "$T/a" "$T/moved" "$T/state"  # the state folder is there; the cache makes cache/shaders in it
echo 'int one(void) { return 1; }' | clang -dynamiclib -x c - -o "$T/a/lib.dylib"
echo 'int two(void) { return 2; }' | clang -dynamiclib -x c - -o "$T/rebuilt.dylib"
cp "$T/a/lib.dylib" "$T/moved/lib.dylib"
echo 'not a library' > "$T/a/plain"
cp "$T/a/plain" "$T/moved/plain"
echo 'other bytes' > "$T/changed"
touch -t 200001010000 "$T/moved/lib.dylib" "$T/moved/plain"
APKSIM_SHADER_CACHE_DIR="$T/state/cache/shaders" "$T/check" \
  "$T/a/lib.dylib" "$T/moved/lib.dylib" "$T/rebuilt.dylib" "$T/a/plain" "$T/moved/plain" "$T/changed"
