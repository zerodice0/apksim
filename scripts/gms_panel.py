"""The patterns serve.html's Play services panel reads `gms` answers with (its GMS_REPLY), for checks of a real
instance's answers: a command whose answer changed shape would break the panel's lists and menus."""
import os
import re

PAGE = os.path.join(os.path.dirname(os.path.realpath(__file__)), "..", "runtime/src/main/resources/dev/apksim/serve/serve.html")


def patterns():
    """By name, compiled; use with search."""
    with open(PAGE) as f:
        block = f.read().split("const GMS_REPLY = {\n")[1].split("\n};")[0]
    return {name: re.compile(p) for name, p in re.findall(r"^\s+(\w+): /(.*)/,$", block, re.M)}
