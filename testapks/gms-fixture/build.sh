#!/bin/bash
# Builds build/outputs/apk/debug/gms-fixture-debug.apk with the test app's Gradle wrapper and an Android SDK. The APK
# (several MB of Google's client libraries) is not committed.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
"$HERE/../composeapp/gradlew" -p "$HERE" assembleDebug assembleDebugAndroidTest "$@"
echo "wrote $HERE/build/outputs/apk/debug/gms-fixture-debug.apk"
echo "wrote $HERE/build/outputs/apk/androidTest/debug/gms-fixture-debug-androidTest.apk"
