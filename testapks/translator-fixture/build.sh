#!/bin/bash
# Rebuilds fixture.dex from src/ with R8 (release mode), as a minified app's code is built, and fixture-d8-debug.dex
# with D8 (debug): see src/fixture/Checks.java and scripts/check-translator.sh. The .dex files are committed so the
# check needs no Android SDK.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
ANDROID_JAR="$(ls -d "$SDK"/platforms/android-* | sort -V | tail -1)/android.jar"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
javac --release 11 -nowarn -d "$OUT/classes" $(find "$HERE/src" -name "*.java")
javac --release 11 -nowarn -d "$OUT/multiclasses" $(find "$HERE/src-multi" -name "*.java")
java -cp "$HERE/../../work/lib/*" "$HERE/RetargetSuper.java" "$OUT/classes"
java -cp "$HERE/../../work/lib/*" "$HERE/RetargetSuper.java" "$OUT/multiclasses"
(cd "$OUT/classes" && jar cf "$OUT/in.jar" .)
# The multi-DEX fixture: the superclass and its interface in classes2.dex, the class calling through them in classes.dex.
(cd "$OUT/multiclasses" && jar cf "$OUT/lib.jar" fixture/MultiLib*.class && jar cf "$OUT/multi.jar" fixture/MultiImpl*.class)
mkdir -p "$OUT/m1" "$OUT/m2"
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --classpath "$OUT/lib.jar" --output "$OUT/m1" "$OUT/multi.jar"
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/m2" "$OUT/lib.jar"
cp "$OUT/m1/classes.dex" "$HERE/multidex/classes.dex"
cp "$OUT/m2/classes.dex" "$HERE/multidex/classes2.dex"
# The class cache's enum fixture (scripts/check-class-cache-enum.sh): the class using an enum, and two builds of the
# enum, each a DEX file of its own.
for v in v1 v2; do javac --release 11 -nowarn -d "$OUT/cache-$v" "$HERE/src-cache/$v/fixture/CacheColor.java"; done
javac --release 11 -nowarn -d "$OUT/cache-use" -cp "$OUT/cache-v1" "$HERE/src-cache/use/fixture/CacheColorUse.java"
for d in cache-v1 cache-v2 cache-use; do java -cp "$HERE/../../work/lib/*" "$HERE/RetargetSuper.java" "$OUT/$d"; done
mkdir -p "$HERE/enum-cache"
dex() {  # OUTPUT CLASSES...
  local to="$1" one="$OUT/one"
  shift
  rm -rf "$one" && mkdir -p "$one"
  java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --classpath "$OUT/cache-v1" \
    --output "$one" "$@"
  cp "$one/classes.dex" "$HERE/enum-cache/$to"
}
dex color-1.dex "$OUT/cache-v1/fixture/"*.class
dex color-2.dex "$OUT/cache-v2/fixture/"*.class
dex use.dex "$OUT/cache-use/fixture/"*.class
mkdir -p "$OUT/dex"
java -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 26 --lib "$ANDROID_JAR" \
  --pg-conf "$HERE/rules.pro" --output "$OUT/dex" "$OUT/in.jar"
cp "$OUT/dex/classes.dex" "$HERE/fixture.dex"
# The same code through D8 in debug mode, as a debug app or test APK dexes its libraries: paths share one return inside
# a try range (the shape of AndroidX's LocationManagerCompat), which R8 and D8's release mode duplicate.
mkdir -p "$OUT/d8"
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --debug --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/d8" "$OUT/in.jar"
cp "$OUT/d8/classes.dex" "$HERE/fixture-d8-debug.dex"
echo "wrote fixture.dex (R8) and fixture-d8-debug.dex (D8 debug), build-tools $(basename "$BT")"
