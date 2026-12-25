#!/bin/bash
# APKSIM_QUERY_TRACE (native/nativetrace.c, QueryTrace) on the test app's loader fixtures: what a library asks through
# libc, its own system calls and JNI, and what the package manager is asked, is reported with the answer it got, the tests
# it runs in still pass, and without the variable not a line is. native-loader-check.sh runs it.
#   scripts/native-trace-check.sh [APP.apk TEST.apk]   (default: the test app's debug build and its androidTest APK)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[[ "$(uname -s)" == Darwin ]] || { echo "native-trace-check.sh: the Mac's loader, on a Mac only" >&2; exit 1; }
OUTS="$ROOT/testapks/composeapp/app/build/outputs/apk"
APP="${1:-$OUTS/debug/app-debug.apk}" TEST="${2:-$OUTS/androidTest/debug/app-debug-androidTest.apk}"
OUT="${NATIVE_CHECK_OUT:-$ROOT/work/native-check}"
mkdir -p "$OUT"
C=dev.apksim.composeapp.NativeLoaderTest
TESTS="$C#systemPropertiesFindAndReadBack,$C#systemFontListAndFontsAreThere,$C#rawFileCallsAnswerAsTheKernel,$C#dlopenFailsForALibraryThatIsNotThere,$C#tailCallFromNativeToClassLoader"
export APKSIM_STANDBY=0
fail=0
run() {  # LOG [VALUE]
  APKSIM_QUERY_TRACE="${2:-}" "$ROOT/apksim" --instrument "$TEST" -e class "$TESTS" "$APP" > "$1" 2>&1 || true
  grep -q '^OK (5 tests)' "$1" || { echo "FAIL: the five tests did not pass ($1)"; fail=1; }
}
expect() {  # WHAT PATTERN
  if grep -Eq "^\[apksim\] query-trace lib[a-z]+fixture\.so\+0x[0-9a-f]+ $2" "$OUT/trace.log"; then echo "ok: $1"
  else echo "FAIL: $1: no line matching '$2' ($OUT/trace.log)"; fail=1; fi
}
run "$OUT/trace.log" 1
expect "a system property, by name" '__system_property_get\("ro\.build\.version\.sdk"\) = '
expect "an environment variable" 'getenv\("ANDROID_ROOT"\) = "/system"'
expect "a library loaded at run time" 'dlopen\("libdoesnotexist\.so", 0x2\) = 0x0'
expect "a symbol looked up" 'dlsym\(0x0, "no_such_symbol_here"\) = NULL'
expect "a system call of the library's own, with its path" 'syscall 56 \("[^"]+", '
# The offset is the place in the library that asked: after an `svc #0` of its code.
so="$ROOT/testapks/composeapp/app/src/main/jniLibs/arm64-v8a/librawfixture.so"
python3 - "$so" "$OUT/trace.log" <<'PY' || fail=1
import re, struct, sys
so = open(sys.argv[1], "rb").read()
phoff, phnum = struct.unpack_from("<Q", so, 32)[0], struct.unpack_from("<H", so, 56)[0]
code = [(va, off, size) for kind, flags, off, va, _, size, _, _ in (struct.unpack_from("<IIQQQQQQ", so, phoff + 56 * i) for i in range(phnum)) if kind == 1 and flags & 1]
at = [int(m, 16) for m in re.findall(r"query-trace librawfixture\.so\+0x([0-9a-f]+) syscall ", open(sys.argv[2]).read())]
svc = lambda a: any(va <= a - 4 < va + size and so[off + a - 4 - va:off + a - va] == b"\x01\x00\x00\xd4" for va, off, size in code)
if not at or not all(map(svc, at)):
    sys.exit("FAIL: a system call's offset is not after an svc of the library: " + ", ".join(hex(a) for a in sorted(set(at))[:5]))
print("ok: a system call's offset is where the library made it")
PY
expect "a string read from Java" 'jni GetStringUTFChars\(\) = "dlopen"'
expect "a Java member asked for" 'jni GetMethodID\(L.* loadClass '
if grep -Eq '^\[apksim\] query-trace java getPackageInfo\(dev\.apksim\.composeapp, 0x[0-9a-f]+\) = found' "$OUT/trace.log"; then
  echo "ok: a package asked about in Java"
else echo "FAIL: no Java getPackageInfo line ($OUT/trace.log)"; fail=1; fi
run "$OUT/quiet.log"
if grep -q 'query-trace' "$OUT/quiet.log"; then echo "FAIL: traced without APKSIM_QUERY_TRACE ($OUT/quiet.log)"; fail=1
else echo "ok: nothing traced without APKSIM_QUERY_TRACE"; fi
exit $fail
