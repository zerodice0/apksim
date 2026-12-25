#!/usr/bin/env python3
"""Drives a running instance over its --control port. Usage: drive.py PORT 'cmd' ['cmd' ...] ; 'wait MS' sleeps.
APKSIM_CONTROL_TOKEN_FILE names the token file of an instance started with --control-token-file."""
import os, socket, sys, time

def shown(cmd):
    """CMD as it is printed: not what it types or puts on the clipboard (passwords, pasted tokens), only its length."""
    w = cmd.split()
    for head in ("type", "type64", "clipboard set"):
        n = len(head.split())
        if w[:n] == head.split() and len(w) > n:
            return f"{head} ({len(cmd) - len(head) - 1} characters)"
    if w[:1] == ["key"] and len(w) > 1 and not {"ctrl", "alt", "meta"} & set(w[2:]) and (len(w[1]) == 1 or w[1].upper() in (
            "AT", "PERIOD", "COMMA", "MINUS", "PLUS", "EQUALS", "SLASH", "BACKSLASH", "SEMICOLON", "APOSTROPHE",
            "LEFT_BRACKET", "RIGHT_BRACKET", "GRAVE", "STAR", "POUND", "SPACE")):
        return "key (a character)"
    return cmd

port = int(sys.argv[1])
tries = max(1, int(os.environ.get("APKSIM_DRIVE_TRIES", "400")))
for i in range(tries):
    try:
        s = socket.create_connection(("127.0.0.1", port), timeout=1); break
    except OSError:
        if i + 1 < tries:
            time.sleep(0.05)
else:
    sys.exit(f"drive.py: nothing is listening on 127.0.0.1:{port} (is the instance running?)")
f = s.makefile("rw")
s.settimeout(30)
token_file = os.environ.get("APKSIM_CONTROL_TOKEN_FILE")  # an instance started with --control-token-file
if token_file:
    f.write("auth " + open(token_file).read().strip() + "\n"); f.flush()
    if f.readline().strip() != "ok":
        sys.exit("drive.py: the instance refused the token in " + token_file)
for cmd in sys.argv[2:]:
    if cmd.startswith("wait ") and cmd.split()[1].isdigit():  # not `wait until`, an instance command
        time.sleep(int(cmd.split()[1]) / 1000); continue
    # Allow the full 60 s condition wait plus time for the reply.
    s.settimeout(65 if cmd.split()[:2] == ["wait", "until"] else 30)
    f.write(cmd + "\n"); f.flush()
    print(shown(cmd), "->", f.readline().strip())
