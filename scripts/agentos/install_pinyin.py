"""Install the pinned Fcitx5 Android release inside Wayondroid only."""
import argparse
import hashlib
from pathlib import Path
from deploy import Guest, ROOT

EXPECTED = "8e5de1036aea1f55895b39b4fc25a2d563e7b0663fa2708c86598f81768b106d"
IME = "org.fcitx.fcitx5.android/.input.FcitxInputMethodService"
parser = argparse.ArgumentParser()
parser.add_argument("--adb", default="adb")
parser.add_argument("-t", type=int, required=True)
parser.add_argument("apk", type=Path)
args = parser.parse_args()
with args.apk.open("rb") as stream:
    if hashlib.file_digest(stream, "sha256").hexdigest() != EXPECTED:
        raise RuntimeError("Expected the official Fcitx5 0.1.3 ARM64 release")
g = Guest(args.adb, args.t)
g.put(args.apk, "fcitx.apk")
try:
    print(g.run("/system/bin/sh", "-c",
                f"cd {ROOT} && cat fcitx.apk | pm install -r -S $(wc -c <fcitx.apk)", timeout=90000))
finally:
    g.run("/system/bin/rm", "-f", ROOT + "/fcitx.apk")
for action in ("enable", "set"):
    print(g.run("/system/bin/ime", action, IME))
if g.run("/system/bin/settings", "get", "secure", "default_input_method") != IME:
    raise RuntimeError("The keyboard has not been selected")
print("Fcitx5 selected")
