#!/usr/bin/env python3
"""The importance ActivityManager reports as the app goes to the background and comes back, with and without a
service, on the test app's apksim://process screen (ProcessStateActivity). Usage: process-state-check.py PORT, an
instance of the test app (e.g. --headless --control PORT). Exits non-zero with the reason on the first failure.
"""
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


def until(text):
    end = time.monotonic() + 15
    while True:
        nodes = send("nodes")
        if text in nodes:
            return
        if time.monotonic() > end:
            sys.exit(f"process state check FAILED: no {text!r} on screen: {nodes[:600]}")
        time.sleep(0.1)


def away(command, back, expected):
    """Sends the app away with [command], brings it back, and checks what it read meanwhile."""
    assert send(command) == "ok", command
    time.sleep(0.6)
    assert send(back) == "ok", back
    until(f"history: {FOREGROUND} {expected} {FOREGROUND}")
    print(f"{command}: {expected}, {back}: {FOREGROUND}")


def open_screen(query=""):
    answer = send("open apksim://process" + query)
    assert answer.startswith("opening"), answer
    until(f"history: {FOREGROUND}")
    time.sleep(1)  # a started service runs, and stops, on the loop's next slow tick (300 ms)


open_screen()
until(f"at start: {FOREGROUND}")
# Each case starts a fresh history (a new intent); the service started by one stays for the next.
for query, command, back, expected in (
        ("", "home", "resume", CACHED),
        ("", "lock", "unlock", TOP_SLEEPING),
        ("?service=start", "home", "resume", SERVICE),
        ("?service=foreground", "home", "resume", FOREGROUND_SERVICE),
        ("", "lock", "unlock", FOREGROUND_SERVICE),
        ("?service=stop", "home", "resume", CACHED)):
    open_screen(query)
    if query:
        print("service " + query.split("=")[1])
    away(command, back, expected)
print("process state check passed")
