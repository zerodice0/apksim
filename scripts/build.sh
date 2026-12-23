#!/bin/bash
# Compiles the runtime into work/apksim.jar.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"
# The runtime's class path: work/lib's jars with the runtime's own third-party libraries relocated (Guava answers as
# apksim.relocated.com.google.common), so an app's copy of one is the one its code gets. Per checkout (work/runtime),
# rebuilt only when work/lib or the script changes. docs/internals/translator-and-caches.md "The runtime's libraries".
"$JDK/bin/java" -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -cp "$(ls "$ROOT"/work/lib/asm*.jar | tr '\n' ':')" \
  "$ROOT/scripts/relocate-libs.java" "$ROOT/work/lib" "$ROOT/work/runtime/lib" "$ROOT/scripts/relocate-libs.java"
CP="$(ls "$ROOT"/work/runtime/lib/*.jar | tr '\n' ':')"
rm -rf "$ROOT/work/classes"
mkdir -p "$ROOT/work/classes"
# Signatures of libraries that APKs bring (libwebrtc), compiled against but not packaged.
rm -rf "$ROOT/work/stubs"
mkdir -p "$ROOT/work/stubs"
"$JDK/bin/javac" -nowarn -Xlint:none --release 22 -cp "$CP" -d "$ROOT/work/stubs" $(find "$ROOT/runtime/stubs" -name "*.java")
find "$ROOT/runtime/src/main/java" -name "*.java" | sed "s/.*/\"&\"/" > "$ROOT/work/sources.txt"
"$JDK/bin/javac" -nowarn -Xlint:none --release 22 -cp "$CP:$ROOT/work/stubs" -d "$ROOT/work/classes" @"$ROOT/work/sources.txt"
cp -R "$ROOT/runtime/src/main/resources/." "$ROOT/work/classes/"
# Write beside it and rename, so instances already running keep reading the jar they started with.
"$JDK/bin/jar" cf0 "$ROOT/work/apksim.jar.new" -C "$ROOT/work/classes" .
mv -f "$ROOT/work/apksim.jar.new" "$ROOT/work/apksim.jar"
# Offline framework-jar trampoline flattener (B2): builds work/runtime/android-all-flat.jar when shadows or the jar change.
ALL_JAR="$(ls "$ROOT"/work/runtime/lib/android-all-instrumented-*.jar 2>/dev/null | sort -V | tail -1 || true)"
if [[ -n "$ALL_JAR" && "${APKSIM_SKIP_FLATTEN:-0}" != 1 ]]; then
  mkdir -p "$ROOT/work/runtime"
  "$JDK/bin/java" -XX:+UseSerialGC -Xmx2g -XX:TieredStopAtLevel=1 \
    -cp "$ROOT/work/apksim.jar:$CP" dev.apksim.FrameworkFlattener \
    "$ALL_JAR" "$ROOT/work/runtime/android-all-flat.jar" "$ROOT/work/apksim.jar" "$ROOT/work/runtime/lib"
  # MimeMap reads these as class resources from the flat jar (issue 599): dropping them breaks MimeTypeMap.
  for f in android debian vendor; do
    unzip -Z1 "$ROOT/work/runtime/android-all-flat.jar" "res/$f.mime.types" >/dev/null \
      || { echo "build.sh: res/$f.mime.types missing from android-all-flat.jar" >&2; exit 1; }
  done
fi
# The root certificates an app's native TLS reads at Android's paths (devicepaths.c): the JDK's trust store as an Android
# cacerts folder, rebuilt only when the generator or the store changes. Not at a launch: this is where the cost goes.
# The stamp (SHA-256 of the generator and the store) is compared here first: a no-op run does not start a Java program.
CERT_SCRIPT="$ROOT/scripts/gen-cacerts.java"
CERT_STORE="$JDK/lib/security/cacerts"
if command -v sha256sum >/dev/null; then CERT_STAMP="$(cat "$CERT_SCRIPT" "$CERT_STORE" | sha256sum)"; else CERT_STAMP="$(cat "$CERT_SCRIPT" "$CERT_STORE" | shasum -a 256)"; fi
CERT_STAMP="${CERT_STAMP%% *}"
if [[ "$(cat "$ROOT/work/runtime/cacerts/.stamp" 2>/dev/null || true)" != "$CERT_STAMP" ]]; then
  "$JDK/bin/java" -XX:+UseSerialGC -XX:TieredStopAtLevel=1 "$CERT_SCRIPT" "$ROOT/work/runtime/cacerts" "$CERT_SCRIPT" "$CERT_STORE" >/dev/null
fi
# Conscrypt's native library for this Mac, unpacked once here for org.conscrypt.NativeCryptoJni (apksim's copy): Conscrypt
# would unpack a new copy in every JVM, and macOS checks a new file's code signature on its first load (~100 ms a launch).
# Renamed over, never rewritten in place, and left alone when unchanged, so the check stays cached.
if [[ "$(uname -s)" == Darwin ]]; then
  CONSCRYPT_LIB="libconscrypt_openjdk_jni-osx-$([[ "$(uname -m)" == arm64 ]] && echo aarch_64 || echo x86_64).dylib"
  unzip -p "$ROOT"/work/runtime/lib/conscrypt-openjdk-uber-*.jar "META-INF/native/$CONSCRYPT_LIB" > "$ROOT/work/runtime/$CONSCRYPT_LIB.new"
  if cmp -s "$ROOT/work/runtime/$CONSCRYPT_LIB.new" "$ROOT/work/runtime/$CONSCRYPT_LIB"; then
    rm "$ROOT/work/runtime/$CONSCRYPT_LIB.new"
  else
    mv -f "$ROOT/work/runtime/$CONSCRYPT_LIB.new" "$ROOT/work/runtime/$CONSCRYPT_LIB"
  fi
fi
# The launcher runs the JDK it was built with (it reads this with a builtin: no fork per launch).
# A JDK inside this folder (setup's work/jdk-24) is recorded relative to it, so moving the folder keeps it.
if [[ "$(uname -s)" == Darwin ]]; then printf '%s\n' "${JDK#"$ROOT/"}" > "$ROOT/work/jdk.path"; fi
