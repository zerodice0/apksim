#!/bin/bash
# Builds build/outputs/apk/debug/gms-fixture-debug.apk and its androidTest APK with the test app's Gradle wrapper and an
# Android SDK, or with --release the R8-minified build/outputs/apk/release/gms-fixture-release.apk. The APKs (several MB
# of Google's client libraries) are not committed.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [[ "${1:-}" == --release ]]; then
  shift
  "$HERE/../composeapp/gradlew" -p "$HERE" assembleRelease "$@"
  echo "wrote $HERE/build/outputs/apk/release/gms-fixture-release.apk"
else
  "$HERE/../composeapp/gradlew" -p "$HERE" assembleDebug assembleDebugAndroidTest "$@"
  echo "wrote $HERE/build/outputs/apk/debug/gms-fixture-debug.apk"
  echo "wrote $HERE/build/outputs/apk/androidTest/debug/gms-fixture-debug-androidTest.apk"
fi
