#!/usr/bin/env python3
"""Checks real FCM (--fcm real, dev.apksim.gms.fcm) against Google's servers. Run by hand, never in CI: it registers
anonymous Android devices with Google on every run and depends on their servers.

    scripts/build.sh && python3 scripts/gms-fcm-real-check.py [pixel|robolectric] [--apk PATH] [--wait-message SECONDS]

First the protocol classes, with no app and no Firebase project: a device checkin and a refresh of it, the MCS login,
a heartbeat, a reconnect, going offline and back, close(), a refused login, and what register3 answers to a request
with no Firebase Installations token for a sender that does not exist. The profile is what the server is told the device
is (Robolectric's Build values, or a phone's). Those credentials go to a temporary folder that is removed.

Then testapks/gms-fixture (build it first, or name it with --apk) under --play-services sim --fcm real, in the data slot
gmsreal-0: its token request checks in and connects, `network offline` and `online`, `gms fcm disconnect` and `connect`,
and the credential files' modes. With a Firebase project's values for an Android app dev.apksim.gmsfixture in
GMS_FIXTURE_PROJECT_ID, GMS_FIXTURE_APP_ID, GMS_FIXTURE_API_KEY and GMS_FIXTURE_SENDER_ID, a token is issued and a
relaunch connects without asking for one; with --wait-message as well, a message you send to that token (the Firebase
console, or your server) must arrive. Without the values those steps are skipped. Credentials and tokens are never
printed.
"""
import argparse
import importlib.util
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APK = ROOT / "testapks/gms-fixture/build/outputs/apk/debug/gms-fixture-debug.apk"
SLOT = ROOT / "work/cache/data/dev.apksim.gmsfixture/gmsreal-0"
DEVICE = SLOT.with_name(SLOT.name + ".device")
PROJECT = {"projectId": "GMS_FIXTURE_PROJECT_ID", "appId": "GMS_FIXTURE_APP_ID", "apiKey": "GMS_FIXTURE_API_KEY",
           "senderId": "GMS_FIXTURE_SENDER_ID"}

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

    Credentials store = new Credentials(dir, System.out::println);
    Checkin.Result first = Checkin.ensure(Https.GOOGLE, store, device);
    check(first.androidId() != 0 && first.securityToken() != 0, "checkin: android_id and security_token received");
    check(store.device().equals(first), "checkin saved and read back");
    check(Checkin.ensure(Https.GOOGLE, store, device).equals(first), "a second ensure() does not check in again");
    Checkin.Result refreshed = Checkin.request(Https.GOOGLE, device, first);
    check(refreshed.androidId() == first.androidId(), "refresh keeps the android_id");
    store.saveDevice(refreshed);
    check(mode(dir).equals("rwx------") && mode(dir.resolve("device/checkin.properties")).equals("rw-------"),
        "folder 0700, device/checkin.properties 0600");

    AtomicBoolean online = new AtomicBoolean(true);
    int[] logins = {0};
    Mcs mcs = new Mcs(Https.GOOGLE, store, new Mcs.Listener() {
      @Override public void message(Mcs.Message message) {
        System.out.println("     message for " + message.category());
      }

      @Override public void connected() {
        logins[0]++;
      }

      @Override public void disconnected(String reason, long retryInMillis) {
        System.out.println("     disconnected: " + reason + " (retry in " + retryInMillis + " ms)");
      }
    }, online::get, 5_000, 20_000, 5_000);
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
    check(!mcs.connected() && await(() -> threads() == 0), "close() ends the thread");

    Credentials wrong = new Credentials(Path.of(args[0], "wrong"), System.out::println);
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
    }, () -> true)) {
      refused.start();
      check(await(() -> refusals[0] == 2), "a wrong security token is refused, and retried after the delay");
      check(!refused.connected(), "refused: not connected");
    }
    check(await(() -> threads() == 0), "close() during the retry delay ends the thread");

    Register.App app = new Register.App("dev.apksim.gmsfixture", Register.certSha1(new byte[] {1}), 1, "1.0", 36);
    String sender = "1234567890";
    Map<String, String> extras = Map.of("scope", "*", "subtype", sender);
    try {
      Register.register(Https.GOOGLE, store.device(), device, app, sender, extras);
      System.out.println("     register3 (no FIS token, unknown sender): a token was issued");
      Register.unregister(Https.GOOGLE, store.device(), device, app, sender, extras);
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


def protocol_check(profile):
    jar = ROOT / "work" / "apksim.jar"
    recorded = ROOT / "work" / "jdk.path"
    bin_dir = (ROOT / recorded.read_text().strip() / "bin") if recorded.exists() else None
    javac, java = (str(bin_dir / n) if bin_dir else n for n in ("javac", "java"))
    with tempfile.TemporaryDirectory(prefix="apksim-gms-fcm-") as tmp:
        source = Path(tmp) / "RealCheck.java"
        source.write_text(HARNESS)
        subprocess.run([javac, "-cp", str(jar), "-d", tmp, str(source)], check=True)
        return subprocess.run([java, "-cp", f"{jar}:{tmp}", "dev.apksim.gms.fcm.RealCheck", tmp, profile],
                              timeout=240).returncode


def status(app, word, timeout=60):
    """`gms fcm`'s answer once it has word in it, or the last one after timeout seconds."""
    end = time.time() + timeout
    while True:
        answer = app.command("gms fcm")
        if word in answer or time.time() > end:
            return answer
        time.sleep(1)


def fixture_check(apk, wait_message):
    sys.dont_write_bytecode = True
    spec = importlib.util.spec_from_file_location("gms_check", ROOT / "scripts/gms-check.py")
    gms_check = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gms_check)  # its launcher and control connection
    gms_check.OUT.mkdir(parents=True, exist_ok=True)
    project = {key: os.environ.get(name) for key, name in PROJECT.items()}
    ctx = gms_check.Context(apk, "sim", True, "fcm-real")
    options = ["--fcm", "real", "--permissions", "grant", "--data-slots", "gmsreal"]
    try:
        app = ctx.launch(options)
        if all(project.values()):  # in a file of /sdcard the fixture reads: not on a command line or in the log
            (DEVICE / "sdcard/gms-fixture.properties").write_text("".join(f"{k}={v}\n" for k, v in project.items()))
        app.open("gmsfixture://fcm")
        line = app.wait_line("fcm.token ", 90)
        answer = status(app, ", connected")
        ctx.expect("checked in" in answer and ", connected" in answer,
                   "the app's token request checks in and connects: " + answer)
        for command, word in (("network offline", ", connecting"), ("network online", ", connected"),
                              ("gms fcm disconnect", "disconnected by command"), ("gms fcm connect", ", connected")):
            app.command(command)
            answer = status(app, word)
            ctx.expect(word in answer, f"after `{command}`: {answer}")
        private = DEVICE / "gms/private"
        modes = sorted(f"{f.relative_to(private)} {f.stat().st_mode & 0o777:o}" for f in private.rglob("*"))
        ctx.expect(private.stat().st_mode & 0o777 == 0o700
                   and all(m.endswith(" 700" if m.startswith("device ") else " 600") for m in modes),
                   "credentials only their owner reads: " + ", ".join(modes))
        if not all(project.values()):
            ctx.expect(line is not None and line.startswith("fcm.token failure"), f"no project, no token: {line}")
            print("skip token, relaunch and message: set " + ", ".join(PROJECT.values()))
        elif ctx.expect(line is not None and line.startswith("fcm.token ok"), f"a token is issued: {line}"):
            app.quit()
            app = ctx.launch(options, fresh=False)
            answer = status(app, ", connected")
            ctx.expect(", connected" in answer and "binds: none" in app.command("gms"),
                       "a relaunch connects with no token request: " + answer)
            if wait_message:
                print(f"send a message to the token in {SLOT / 'files/fcm-token.txt'} within {wait_message} s", flush=True)
                message = app.wait_line("fcm.message ", wait_message)
                ctx.expect(message is not None, f"a message arrives: {message}")
            else:
                print("skip message: run with --wait-message SECONDS and send one to the token")
        ctx.expect(not any("APA91" in each for a in ctx.apps for each in a.output), "no token in the output")
    finally:
        for app in ctx.apps:
            app.quit()
    return ctx.failures


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("profile", nargs="?", default="pixel", choices=["pixel", "robolectric"])
    parser.add_argument("--apk", type=Path, default=APK)
    parser.add_argument("--wait-message", type=int, default=0, metavar="SECONDS")
    args = parser.parse_args()
    if protocol_check(args.profile):
        sys.exit(1)
    if not args.apk.is_file():
        sys.exit(f"no fixture APK at {args.apk}: build it with testapks/gms-fixture/build.sh, or name it with --apk")
    sys.exit(1 if fixture_check(args.apk.resolve(), args.wait_message) else 0)


if __name__ == "__main__":
    main()
