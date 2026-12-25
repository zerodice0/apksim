#!/usr/bin/env python3
"""What --play-services real needs besides Google's APKs: the org.apache.http.legacy shared library.

A device gives it to the apps that name it (Play services' check-in and the Play Store use it), from /system/framework.
Android's copy of it is AOSP code (Apache 2.0); it is taken from Robolectric's android-all jar of Android 5.1.1, whose
framework still held those classes, with the calls OpenJDK has no method for rewritten (scripts/GmsRealLegacy.java), and
written to STATE/real/org.apache.http.legacy-2.jar (STATE: APKSIM_HOME, else this checkout's work/), which the launcher adds
to the class path. Run once; again when the launcher says the library is missing after an apksim update (the file
name has the version of what GmsRealLegacy.java does).
"""
import hashlib, os, pathlib, shutil, subprocess, sys, tempfile, urllib.request, zipfile

URL = ("https://repo1.maven.org/maven2/org/robolectric/android-all/5.1.1_r9-robolectric-r2/"
       "android-all-5.1.1_r9-robolectric-r2.jar")
SHA256 = "edced221f686f89ad592b3354bb7fbfeca8537268298cc0d8a2b0b62e740316a"
KEEP = ("org/apache/http/", "org/apache/commons/logging/", "org/apache/commons/codec/")
NAME = "org.apache.http.legacy-2.jar"  # change the number (here and in apksim) with what GmsRealLegacy.java does
MADE_BY = b"apksim legacy 2"  # the jar's comment


def java(root):
    """The JDK the launcher runs apps with (its find_java), for scripts/GmsRealLegacy.java."""
    if os.environ.get("APKSIM_JAVA"):
        return os.environ["APKSIM_JAVA"]
    path_file = root / "work" / "jdk.path"
    homes = [root / path_file.read_text().strip()] if path_file.is_file() else []
    homes += [root / "work/jdk-24/Contents/Home",
              pathlib.Path("/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home")]
    if os.environ.get("JAVA_HOME"):
        homes.append(pathlib.Path(os.environ["JAVA_HOME"]))
    for home in homes:
        if (home / "bin/java").is_file():
            return str(home / "bin/java")
    return shutil.which("java") or sys.exit("gms-real-setup: no JDK (scripts/setup.sh fetches one)")


def current(jar):
    try:
        with zipfile.ZipFile(jar) as z:
            return z.comment == MADE_BY
    except (OSError, zipfile.BadZipFile):
        return False


def main():
    if len(sys.argv) != 1:
        sys.exit(__doc__)
    root = pathlib.Path(__file__).resolve().parent.parent
    state = pathlib.Path(os.environ.get("APKSIM_HOME") or root / "work")
    out = state / "real" / NAME
    if current(out):
        print(f"{out} is there")
        return
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
        jar = pathlib.Path(tmp, "android-all.jar")
        print(f"downloading {URL} (55 MB)")
        urllib.request.urlretrieve(URL, jar)
        digest = hashlib.sha256(jar.read_bytes()).hexdigest()
        if digest != SHA256:
            sys.exit(f"gms-real-setup: the download's SHA-256 is {digest}, not {SHA256}")
        part = pathlib.Path(tmp, out.name)
        subprocess.run([java(root), str(root / "scripts" / "GmsRealLegacy.java"), str(jar), str(part),
                        MADE_BY.decode(), *KEEP], check=True)
        part.replace(out)
    print(f"wrote {out}")


if __name__ == "__main__":
    main()
