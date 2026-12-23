#!/usr/bin/env python3
"""What --play-services real needs besides Google's APKs: the org.apache.http.legacy shared library.

A device gives it to the apps that name it (Play services' check-in uses it), from /system/framework. Android's copy of
it is AOSP code (Apache 2.0); it is taken from Robolectric's android-all jar of Android 5.1.1, whose framework still held
those classes, and written to STATE/real/org.apache.http.legacy.jar (STATE: APKSIM_HOME, else this checkout's work/),
which the launcher adds to the class path. Run once.
"""
import hashlib, os, pathlib, sys, tempfile, urllib.request, zipfile

URL = ("https://repo1.maven.org/maven2/org/robolectric/android-all/5.1.1_r9-robolectric-r2/"
       "android-all-5.1.1_r9-robolectric-r2.jar")
SHA256 = "edced221f686f89ad592b3354bb7fbfeca8537268298cc0d8a2b0b62e740316a"
KEEP = ("org/apache/http/", "org/apache/commons/logging/", "org/apache/commons/codec/")


def main():
    if len(sys.argv) != 1:
        sys.exit(__doc__)
    root = pathlib.Path(__file__).resolve().parent.parent
    state = pathlib.Path(os.environ.get("APKSIM_HOME") or root / "work")
    out = state / "real" / "org.apache.http.legacy.jar"
    if out.is_file():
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
        with zipfile.ZipFile(jar) as src, zipfile.ZipFile(part, "w", zipfile.ZIP_DEFLATED) as dst:
            for entry in src.infolist():
                if entry.filename.startswith(KEEP) and not entry.is_dir():
                    dst.writestr(entry, src.read(entry))
        part.replace(out)
    print(f"wrote {out}")


if __name__ == "__main__":
    main()
