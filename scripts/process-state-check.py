#!/usr/bin/env python3
"""What the system says about an app as it goes to the background and comes back, on the test app's apksim://process
screen (ProcessStateActivity): the importance ActivityManager reports (as time goes and in the callbacks), the callbacks'
order, the keyguard, getRunningServices, the other processes, getUidImportance, lastTrimLevel and UsageStatsManager's
events; with started, foreground, stopped, bound and android:process services, a running job, and the services an idle
app has stopped. The importance and the order of `home` and `lock` are those read on an Android 16 device with such a
screen (the screen going off on one without a PIN); the rest follows AOSP's OomAdjuster and ActiveServices.
Usage: process-state-check.py PORT, an instance of the test app (e.g. --headless --control PORT). Its screen is closed
again at the end. Exits non-zero with the reason on the first failure.
"""
import re
import socket
import sys
import time

for attempt in range(400):  # the instance may still be starting
    try:
        sock = socket.create_connection(("127.0.0.1", int(sys.argv[1])), timeout=30)
        break
    except ConnectionRefusedError:
        if attempt == 399:
            raise
        time.sleep(0.05)
stream = sock.makefile("rw")


def send(cmd):
    stream.write(cmd + "\n")
    stream.flush()
    line = stream.readline()
    assert line, "connection closed during " + cmd
    return line.rstrip("\n")


def screen():
    """The screen's lines by their names, or {} when it is not up."""
    # `nodes` gives a text's line breaks as the two characters backslash and n.
    shown = re.search(r'text="(at start: [^"]*)"', send("nodes"))
    if not shown:
        return {}
    return dict(line.split(":", 1) for line in shown.group(1).split("\\n"))


def until(want):
    """Waits for these lines of the screen to be exactly this, and to stay it over a few more readings. A wanted value
    that begins with "..." is the end of the line."""
    end = time.monotonic() + 15
    matched = 0
    while matched < 2:
        shown = {name: value.strip() for name, value in screen().items()}
        wrong = {name: shown.get(name) for name, value in want.items()
                 if not (shown.get(name, "").endswith(value[3:]) if value.startswith("...") else shown.get(name) == value)}
        if not wrong:
            matched += 1
        else:
            matched = 0
            if time.monotonic() > end:
                sys.exit(f"process state check FAILED: wanted {({n: want[n] for n in wrong})}, got {wrong}")
        time.sleep(0.3 if matched else 0.1)


intents = 0


def intent(query=""):
    """A new intent to the screen, which starts its history again."""
    global intents
    intents += 1
    answer = send("open apksim://process" + query)
    assert answer.startswith("opening"), answer
    until({"intent": str(intents)})
    if query:
        print(query[1:])
        time.sleep(1)  # a started service runs, and stops, on the loop's next slow tick (300 ms)


def away(command, back, want, wait=0.6):
    """Sends the app away with [command], brings it back, and checks what it read meanwhile."""
    assert send(command) == "ok", command
    time.sleep(wait)
    assert send(back) == "ok", back
    until(want)
    print(f"{command}/{back}: {want.get('history', want)}")


RETURNED = "onRestart onStart onResume focused"
UNLOCKED = "SCREEN_ON onRestart onStart onResume USER_PRESENT focused"


def left_home(value, trim=True):
    trimmed = f"onTrimMemory {value}, activityTrim {value}, " if trim else ""
    return f"onPause 100, unfocused, {trimmed}onStop {value}, onSaveInstanceState {value}"


def left_lock(value, screen_off, trim=True):
    trimmed = f"onTrimMemory {value}, activityTrim {value}, " if trim else ""
    return f"onPause 100, {trimmed}onStop {value}, onSaveInstanceState {value}, unfocused, SCREEN_OFF {screen_off}"


HOME = "keyguard=false,false,true"
LOCKED = "keyguard=true,false,false"  # no PIN, so the device itself is not locked

intent()
until({"history": "100", "left": "", "shared": "false"})  # queryEvents needs usage access
away("home", "resume", {"history": "100 400 100", "left": left_home(400), "back": RETURNED,
                        "away": f"{HOME} services= processes= uid=400", "usage": "...paused stopped resumed"})
intent()
# No screen broadcast reaches a manifest receiver of an app targeting 26 or later.
away("lock", "unlock", {"history": "100 325 100", "left": left_lock(325, 300), "back": UNLOCKED,
                        "away": f"{LOCKED} services= processes= uid=325", "manifest": ""})

# Locked from the home screen: the screen's broadcasts, and the app stays where it was until it is brought back.
intent()
assert send("home") == "ok"
assert send("lock") == "ok"
assert send("lock") == "already lock"
time.sleep(0.6)  # the screen's traversal, which the broadcasts after it wait for
assert send("unlock") == "ok"
time.sleep(0.6)
assert send("resume") == "ok"
until({"left": left_home(400) + ", SCREEN_OFF 300", "back": "SCREEN_ON USER_PRESENT " + RETURNED, "manifest": ""})
print("home/lock/unlock/resume")
assert send("permission grant android.permission.PACKAGE_USAGE_STATS") == "ok"
intent()
away("home", "resume", {"shared": "true"})
assert send("permission revoke android.permission.PACKAGE_USAGE_STATS") == "ok"

intent("?service=start")
started = "ProcessStateService+started"
away("home", "resume", {"history": "100 300 100", "left": left_home(300), "back": RETURNED,
                        "away": f"{HOME} services={started} processes= uid=300", "services": started})

intent("?service=foreground")
foreground = "ProcessStateService+started+foreground"
away("home", "resume", {"history": "100 125 100", "left": left_home(125, trim=False),
                        "away": f"{HOME} services={foreground} processes= uid=125", "usage": "...paused stopped resumed"})
until({"services": foreground, "trimmed": ""})
assert "fgStart" in screen().get("usage", ""), screen()
intent()
away("lock", "unlock", {"history": "100 125 100", "left": left_lock(125, 125, trim=False), "back": UNLOCKED})

intent("?service=stop")
away("home", "resume", {"history": "100 400 100", "away": f"{HOME} services= processes= uid=400", "services": ""})

intent("?service=start")
until({"services": started})
intent("?service=stopService")
until({"services": ""})
away("home", "resume", {"history": "100 400 100", "away": f"{HOME} services= processes= uid=400"})

# An android:process: its own process's importance, and the uid's is the more important of the two.
remote = "ProcessStateRemoteService+started"
intent("?service=remote")
away("home", "resume", {"history": "100 400 100", "away": f"{HOME} services={remote} processes=remote:300 uid=300"})
intent("?service=remoteStop")
away("home", "resume", {"history": "100 400 100", "away": f"{HOME} services= processes=remote:400 uid=400"})
# Bound from the main process, the other one has what the main one's state hands it.
intent("?service=bind")
until({"processes": "remote:100", "services": "ProcessStateRemoteService+bound"})
away("home", "resume", {"history": "100 400 100",
                        "away": f"{HOME} services=ProcessStateRemoteService+bound processes=remote:400 uid=400"})
intent("?service=unbind")
until({"services": ""})

intent("?job=schedule")
assert send("jobs run 4242") == "ran job 4242"
away("home", "resume", {"history": "100 230 100", "left": left_home(230),
                        "away": f"{HOME} services=ProcessStateJob+bound processes=remote:400 uid=230"})
intent("?job=cancel")
until({"services": "", "stopped": "1"})  # STOP_REASON_CANCELLED_BY_APP

intent("?job=schedule&service=start")
assert send("jobs run 4242") == "ran job 4242"
assert send("memory moderate") == "ok"
until({"trim": "5", "trimmed": "job service"})
print("memory moderate: lastTrimLevel 5, the service and the job told")
intent("?job=cancel&service=stop")
until({"services": ""})

# Idle in the background for background_settle_time (60 s unless set; 3 s here), the started service is stopped.
intent("?settle=3000&service=start")
until({"services": started})
away("home", "resume", {"history": "100 300 400 100", "services": ""}, wait=6)
intent("?settle=reset")

# process-death behind the home screen restores what onStop saved, without saving again.
intent()
saves = int(screen()["saves"])
assert send("home") == "ok"
assert send("process-death").startswith("ok")
assert send("resume") == "ok"
until({"saves": str(saves + 1)})
print("process-death: saved once")

# The Application's startIntentSender merges its flags into a mutable PendingIntent's intent, as an activity's does.
assert send("open apksim://process?send=flags").startswith("opening")
time.sleep(1)  # the activity it sends for comes up over the screen
assert send("back") == "ok"
until({"sent": "true"})
print("startIntentSender flags")

# A PendingIntent the app sends starts nothing for a result: a singleTop one on top takes it again, and another's
# finishing tells nobody.
intents = int(screen()["intent"]) + 2  # the link's intent and the one it sends
assert send("open apksim://process?send=top").startswith("opening")
until({"intent": str(intents), "results": "0"})
assert send("open apksim://process?send=other").startswith("opening")
time.sleep(1)  # the activity it sends for comes up over the screen
assert send("back") == "ok"
until({"intent": str(intents + 1), "results": "0"})
print("PendingIntent.send")

assert send("back") == "ok"
print("process state check passed")
