"""A control command as drive.py and ctl.py print it: what the instance's own control log hides stays hidden (Host.run;
scripts/check-control-log.py)."""


def shown(cmd):
    """CMD without what it types, fills, puts on the clipboard or delivers (passwords, pasted tokens, extras)."""
    w = cmd.split()
    for head in ("type", "type64", "clipboard set", "autofill fill"):
        n = len(head.split())
        if w[:n] == head.split() and len(w) > n:
            return f"{head} ({len(cmd) - len(head) - 1} characters)"
    if w[:1] == ["key"] and len(w) > 1 and not {"ctrl", "alt", "meta"} & set(w[2:]) and (len(w[1]) == 1 or w[1].upper() in (
            "AT", "PERIOD", "COMMA", "MINUS", "PLUS", "EQUALS", "SLASH", "BACKSLASH", "SEMICOLON", "APOSTROPHE",
            "LEFT_BRACKET", "RIGHT_BRACKET", "GRAVE", "STAR", "POUND", "SPACE")):
        return "key (a character)"
    if w[:1] == ["devpush"] and len(w) > 2:
        return f"devpush {w[1]} ({len(w[2])} characters)"
    if w[:1] == ["system"] and len(w) > 2 and w[1] in ("deliver", "result", "bind", "broadcast"):
        return f"{' '.join(w[:-1])} ({len(w[-1])} characters)"
    if len(w) >= 5 and w[:3] == ["gms", "signin", "password"]:  # as FlightRecorder.withoutPassword
        first = 5 if w[3] == "remove" or w[3] == "add" and len(w) > 5 else 4
        site = w[3] == "add" and len(w) == 7 and w[6].startswith("https://")
        end = 6 if site else len(w)
        if end > first:
            return " ".join(w[:first] + ["*" * len(x) for x in w[first:end]] + w[end:])
    return cmd
