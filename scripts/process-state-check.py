#!/usr/bin/env python3
"""The importance ActivityManager reports as the app goes to the background and comes back, with and without a
service, on the test app's apksim://process screen (ProcessStateActivity), in onPause, onStop and
onTrimMemory(UI_HIDDEN) too. Usage: process-state-check.py PORT, an instance of the test app (e.g. --headless
--control PORT). Its screen is closed again at the end. Exits non-zero with the reason on the first failure.
"""
import re
import socket
import sys
import time

FOREGROUND, FOREGROUND_SERVICE, SERVICE, TOP_SLEEPING, CACHED = 100, 125, 300, 325, 400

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


def until(intent, history, left):
    """Waits for the screen's whole text to be exactly this, and to stay it over a few more readings."""
    # `nodes` gives a text's line breaks as the two characters backslash and n.
    want = f"at start: {FOREGROUND}\\nintent: {intent}\\nhistory: {history}\\nleft: {left}"
    end = time.monotonic() + 15
    matched = 0
    while matched < 2:
        nodes = send("nodes")
        shown = re.search(r'text="(at start: [^"]*)"', nodes)
        if shown and shown.group(1) == want:
            matched += 1
        else:
            matched = 0
            if time.monotonic() > end:
                sys.exit(f"process state check FAILED: wanted {want!r} on screen: {nodes[:600]}")
        time.sleep(0.3 if matched else 0.1)


def away(intent, command, back, expected):
    """Sends the app away with [command], brings it back, and checks what it read meanwhile."""
    assert send(command) == "ok", command
    time.sleep(0.6)
    assert send(back) == "ok", back
    left = f"onPause {FOREGROUND}, onStop {expected}" + (f", onTrimMemory {expected}" if command == "home" else "")
    until(intent, f"{FOREGROUND} {expected} {FOREGROUND}", left)
    print(f"{command}: {expected}, {back}: {FOREGROUND}")


# Each case starts a fresh history (a new intent); the service started by one stays for the next.
for intent, (query, command, back, expected) in enumerate((
        ("", "home", "resume", CACHED),
        ("", "lock", "unlock", TOP_SLEEPING),
        ("?service=start", "home", "resume", SERVICE),
        ("?service=foreground", "home", "resume", FOREGROUND_SERVICE),
        ("", "lock", "unlock", FOREGROUND_SERVICE),
        ("?service=stop", "home", "resume", CACHED)), start=1):
    answer = send("open apksim://process" + query)
    assert answer.startswith("opening"), answer
    until(intent, FOREGROUND, "")
    if query:
        print("service " + query.split("=")[1])
        time.sleep(1)  # a started service runs, and stops, on the loop's next slow tick (300 ms)
    away(intent, command, back, expected)
assert send("back") == "ok"
print("process state check passed")
