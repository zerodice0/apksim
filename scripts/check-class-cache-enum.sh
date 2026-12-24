#!/bin/bash
# Checks that a translation kept by the class cache is made again when an enum name it used changed (an annotation's
# enum value is written as the constant's name, read from the enum's DEX file): with the enum in another DEX file of the
# app, and in the app for a test APK's class. Fixture: testapks/translator-fixture/enum-cache (build.sh there). Needs
# work/apksim.jar (scripts/build.sh).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"
CP="$ROOT/work/apksim.jar:$(ls "$ROOT"/work/runtime/lib/*.jar | tr "\n" ":")"
F="$ROOT/testapks/translator-fixture/enum-cache"
S="$(mktemp -d)"
trap 'rm -rf "$S"' EXIT
apk() {  # NAME DEX... : the DEX files as classes.dex, classes2.dex
  local name="$1" n=0 d
  shift
  mkdir -p "$S/$name"
  for d in "$@"; do
    n=$((n + 1))
    cp "$F/$d" "$S/$name/classes$([[ $n == 1 ]] || echo $n).dex"
  done
  (cd "$S/$name" && "$JDK/bin/jar" cfM "$S/$name.apk" classes*.dex)
}
apk app-1 use.dex color-1.dex
apk app-2 use.dex color-2.dex
apk lib-1 color-1.dex
apk lib-2 color-2.dex
apk test use.dex
run() {  # CACHE EXPECTED FROM APP [TEST]
  local cache="$1"
  shift
  "$JDK/bin/java" -Dapksim.cacheRoot="$S/$cache" -cp "$CP" dev.apksim.ClassCacheEnumCheck "$@"
}
run one RED translated "$S/app-1.apk"
run one RED cached "$S/app-1.apk"
run one BLUE translated "$S/app-2.apk"
run pair RED translated "$S/lib-1.apk" "$S/test.apk"
run pair RED cached "$S/lib-1.apk" "$S/test.apk"
run pair BLUE translated "$S/lib-2.apk" "$S/test.apk"
echo "class cache enum names: ok"
