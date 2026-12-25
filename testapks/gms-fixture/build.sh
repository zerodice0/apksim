#!/bin/bash
# Builds build/outputs/apk/debug/gms-fixture-debug.apk, its androidTest APK, the same without the AD_ID permission
# (build/outputs/apk/noAdId/gms-fixture-noAdId.apk), the same registering for push by installation ID
# (build/outputs/apk/fidRegistration/gms-fixture-fidRegistration.apk), from the legacy module (old location libraries)
# build/outputs/apk/legacy/gms-fixture-legacy-{19,20,21}.apk, from the billing-legacy module (old Play Billing
# libraries) build/outputs/apk/legacy/gms-fixture-billing-{4,5}.apk, from the analytics module (Firebase Analytics)
# build/outputs/apk/analytics/gms-fixture-analytics.apk and, from the legacyfcm module (old FCM libraries,
# debug only), build/outputs/apk/legacyfcm/gms-fixture-legacyfcm-{11,21}.apk, with the test app's Gradle wrapper and an
# Android SDK; or with --release the R8-minified build/outputs/apk/release/gms-fixture-release.apk and
# build/outputs/apk/legacy/gms-fixture-{legacy-{19,20,21},billing-{4,5}}-release.apk. The APKs (several MB of Google's client libraries)
# are not committed.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
# The legacy modules' APKs of build type $1, one per library, under one folder; $2 ends their names.
legacy() {
  local out="$HERE/build/outputs/apk/legacy" v
  mkdir -p "$out"
  for v in 19 20 21; do
    cp "$HERE/legacy/build/outputs/apk/v$v/$1/legacy-v$v-$1.apk" "$out/gms-fixture-legacy-$v$2.apk"
    echo "wrote $out/gms-fixture-legacy-$v$2.apk"
  done
  for v in 4 5; do
    cp "$HERE/billing-legacy/build/outputs/apk/v$v/$1/billing-legacy-v$v-$1.apk" "$out/gms-fixture-billing-$v$2.apk"
    echo "wrote $out/gms-fixture-billing-$v$2.apk"
  done
}
# The legacyfcm module's APKs, one per library.
legacyfcm() {
  local out="$HERE/build/outputs/apk/legacyfcm" v
  mkdir -p "$out"
  for v in 11 21; do
    cp "$HERE/legacyfcm/build/outputs/apk/v$v/debug/legacyfcm-v$v-debug.apk" "$out/gms-fixture-legacyfcm-$v.apk"
    echo "wrote $out/gms-fixture-legacyfcm-$v.apk"
  done
}
if [[ "${1:-}" == --release ]]; then
  shift
  "$HERE/../composeapp/gradlew" -p "$HERE" assembleRelease "$@"
  legacy release -release
  mkdir -p "$HERE/build/outputs/apk/analytics"
  cp "$HERE/analytics/build/outputs/apk/release/analytics-release.apk" "$HERE/build/outputs/apk/analytics/gms-fixture-analytics-release.apk"
  echo "wrote $HERE/build/outputs/apk/analytics/gms-fixture-analytics-release.apk"
  echo "wrote $HERE/build/outputs/apk/release/gms-fixture-release.apk"
else
  "$HERE/../composeapp/gradlew" -p "$HERE" assembleDebug assembleDebugAndroidTest assembleNoAdId assembleFidRegistration "$@"
  legacy debug ""
  legacyfcm
  mkdir -p "$HERE/build/outputs/apk/analytics"
  cp "$HERE/analytics/build/outputs/apk/debug/analytics-debug.apk" "$HERE/build/outputs/apk/analytics/gms-fixture-analytics.apk"
  echo "wrote $HERE/build/outputs/apk/analytics/gms-fixture-analytics.apk"
  echo "wrote $HERE/build/outputs/apk/debug/gms-fixture-debug.apk"
  echo "wrote $HERE/build/outputs/apk/noAdId/gms-fixture-noAdId.apk"
  echo "wrote $HERE/build/outputs/apk/fidRegistration/gms-fixture-fidRegistration.apk"
  echo "wrote $HERE/build/outputs/apk/androidTest/debug/gms-fixture-debug-androidTest.apk"
fi
