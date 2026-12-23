#!/usr/bin/env python3
"""Checks the real-FCM protocol code (dev.apksim.gms.fcm) against Google's servers. Run by hand, never in CI: it
registers an anonymous Android device with Google on every run and depends on their servers.

    scripts/build.sh && python3 scripts/gms-fcm-real-check.py [pixel|robolectric]

Needs no Firebase project: a device checkin and a refresh of it, the MCS login, a heartbeat, a reconnect, going
offline and back, close(), a refused login, and what register3 answers to a request with no Firebase Installations
token for a sender that does not exist. The profile is what the server is told the device is (Robolectric's Build
values, or a phone's).
Credentials go to a temporary folder that is removed, and are never printed.
"""
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

HARNESS = r"""
package dev.apksim.gms.fcm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public final class RealCheck {
  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0], "private");
    Checkin.Device device = args[1].equals("robolectric")
        ? new Checkin.Device("robolectric", "robolectric", "Android", "", "unknown", 1791779392L, "robolectric",
            "robolectric", 37, "robolectric", "unknown", "unknown", "en_US", "UTC")
        : new Checkin.Device("google/husky/husky:14/UD1A.230803.041/10808477:user/release-keys", "husky", "google",
            "", "unknown", 1696000000L, "husky", "husky", 34, "Pixel 8 Pro", "Google", "UD1A.230803.041", "en_US",
            "UTC");

    Credentials store = new Credentials(dir);
    Checkin.Result first = Checkin.ensure(store, device);
    check(first.androidId() != 0 && first.securityToken() != 0, "checkin: android_id and security_token received");
    check(store.device().equals(first), "checkin saved and read back");
    check(Checkin.ensure(store, device).equals(first), "a second ensure() does not check in again");
    Checkin.Result refreshed = Checkin.request(device, first);
    check(refreshed.androidId() == first.androidId(), "refresh keeps the android_id");
    store.saveDevice(refreshed);
    check(mode(dir).equals("rwx------") && mode(dir.resolve("checkin.properties")).equals("rw-------"),
        "folder 0700, checkin.properties 0600");

    AtomicBoolean online = new AtomicBoolean(true);
    int[] logins = {0};
    Mcs mcs = new Mcs(store, new Mcs.Listener() {
      @Override public void message(Mcs.Message message) {
        System.out.println("     message for " + message.category());
      }

      @Override public void connected() {
        logins[0]++;
      }

      @Override public void disconnected(String reason, long retryInMillis) {
        System.out.println("     disconnected: " + reason + " (retry in " + retryInMillis + " ms)");
      }
    }, online::get, 5_000, 20_000);
    mcs.start();
    check(await(() -> logins[0] == 1), "MCS login accepted (LoginResponse without error)");
    check(threads() == 1, "one apksim-gms-mcs thread");
    check(await(() -> mcs.heartbeatsAcked() > 0), "heartbeat ping answered");
    mcs.reconnect();
    check(await(() -> logins[0] == 2), "reconnect() logs in again");
    online.set(false);
    mcs.reconnect();
    check(await(() -> !mcs.connected()), "offline: the connection is dropped");
    Thread.sleep(2_000);
    check(logins[0] == 2, "offline: no new attempt succeeds");
    online.set(true);
    check(await(() -> logins[0] == 3), "online again: logs in");
    mcs.close();
    check(!mcs.connected() && threads() == 0, "close() ends the thread");

    Credentials wrong = new Credentials(Path.of(args[0], "wrong"));
    wrong.saveDevice(new Checkin.Result(refreshed.androidId(), refreshed.securityToken() ^ 1, refreshed.digest(), 0));
    int[] refusals = {0};
    try (Mcs refused = new Mcs(wrong, new Mcs.Listener() {
      @Override public void message(Mcs.Message message) {}

      @Override public void loginRefused(int consecutive) {
        refusals[0] = consecutive;
      }

      @Override public void disconnected(String reason, long retryInMillis) {
        System.out.println("     disconnected: " + reason + " (retry in " + retryInMillis + " ms)");
      }
    })) {
      refused.start();
      check(await(() -> refusals[0] == 2), "a wrong security token is refused, and retried after the delay");
      check(!refused.connected(), "refused: not connected");
    }
    check(threads() == 0, "close() during the retry delay ends the thread");

    Register.App app = new Register.App("dev.apksim.gmsfixture", Register.certSha1(new byte[] {1}), 1, "1.0", 36);
    String sender = "1234567890";
    Map<String, String> extras = Map.of("scope", "*", "subtype", sender);
    try {
      Register.register(store.device(), device, app, sender, extras);
      System.out.println("     register3 (no FIS token, unknown sender): a token was issued");
      Register.unregister(store.device(), device, app, sender, extras);
      System.out.println("     register3 delete: confirmed");
    } catch (Register.Rejected e) {
      System.out.println("     register3 (no FIS token, unknown sender): Error=" + e.code());
    }

    Credentials.Registration r = new Credentials.Registration("a.b", sender, "fid:APA91bexample", 1);
    store.saveRegistration(r);
    check(store.registrations().equals(java.util.List.of(r)) && !r.toString().contains("APA91")
        && mode(dir.resolve("fcm-real.properties")).equals("rw-------"), "registration saved 0600, not printed");
    store.removeRegistration("a.b", sender);
    check(store.registrations().isEmpty(), "registration removed");
  }

  private static void check(boolean ok, String what) {
    System.out.println((ok ? "ok   " : "FAIL ") + what);
    if (!ok) System.exit(1);
  }

  private static boolean await(BooleanSupplier condition) throws InterruptedException {
    for (int i = 0; i < 600 && !condition.getAsBoolean(); i++) Thread.sleep(50);
    return condition.getAsBoolean();
  }

  private static long threads() {
    return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("apksim-gms-")).count();
  }

  private static String mode(Path path) throws Exception {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }
}
"""


def main():
    profile = sys.argv[1] if len(sys.argv) > 1 else "pixel"
    if profile not in ("pixel", "robolectric"):
        sys.exit(__doc__)
    jar = ROOT / "work" / "apksim.jar"
    recorded = ROOT / "work" / "jdk.path"
    bin_dir = (ROOT / recorded.read_text().strip() / "bin") if recorded.exists() else None
    javac, java = (str(bin_dir / n) if bin_dir else n for n in ("javac", "java"))
    with tempfile.TemporaryDirectory(prefix="apksim-gms-fcm-") as tmp:
        source = Path(tmp) / "RealCheck.java"
        source.write_text(HARNESS)
        subprocess.run([javac, "-cp", str(jar), "-d", tmp, str(source)], check=True)
        sys.exit(subprocess.run([java, "-cp", f"{jar}:{tmp}", "dev.apksim.gms.fcm.RealCheck", tmp, profile],
                                timeout=240).returncode)


if __name__ == "__main__":
    main()
