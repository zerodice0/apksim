#!/bin/bash
# Checks the signers read from APKs whose key was rotated (dev.apksim.serve.ApkRotationCheck): in the v3.1 block, for API
# 33 and later (apksigner's default), and in the v3 block, for every API. Needs work/apksim.jar (scripts/build.sh) and
# the Android SDK's apksigner; skipped without it.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
APKSIGNER="$(ls -d "$SDK"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 || true)"
if [[ -z "$APKSIGNER" ]]; then echo "check-apk-rotation: skipped: no apksigner under $SDK"; exit 0; fi
DIR="$(mktemp -d)"
trap 'rm -rf "$DIR"' EXIT
export PATH="$JDK/bin:$PATH" JAVA_HOME="$JDK"
for key in old new; do
  keytool -genkeypair -keystore "$DIR/$key.p12" -storetype PKCS12 -storepass changeit -alias key -keyalg RSA -keysize 2048 \
    -dname "CN=$key" -validity 2 2>/dev/null
  keytool -exportcert -keystore "$DIR/$key.p12" -storepass changeit -alias key -file "$DIR/$key.der" 2>/dev/null
done
signer() { echo --ks "$DIR/$1.p12" --ks-pass pass:changeit; }
# shellcheck disable=SC2046
"$APKSIGNER" rotate --out "$DIR/lineage" --old-signer $(signer old) --new-signer $(signer new)
echo content >"$DIR/content"
(cd "$DIR" && jar cfM plain.apk content)
for from in 33 28; do
  # shellcheck disable=SC2046
  "$APKSIGNER" sign --min-sdk-version 26 --rotation-min-sdk-version "$from" --lineage "$DIR/lineage" \
    $(signer old) --next-signer $(signer new) --out "$DIR/rotated-$from.apk" "$DIR/plain.apk"
done
java -cp "$ROOT/work/apksim.jar" dev.apksim.serve.ApkRotationCheck "$DIR/old.der" "$DIR/new.der" \
  "$DIR/rotated-33.apk" "$DIR/rotated-28.apk"
