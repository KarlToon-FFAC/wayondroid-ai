"""Apply the signed GmsCore patch after the first successful Android 13 boot."""
from pathlib import Path
import argparse
import hashlib
from deploy import Guest, ROOT

SHA256 = "dfca71b10a2d5c99a36fb7b15436f2e6b529a439caf500aa7ff855bfa1aaa0a8"
parser = argparse.ArgumentParser()
parser.add_argument("--adb", default="adb")
parser.add_argument("-t", type=int, required=True)
parser.add_argument("apk", type=Path)
args = parser.parse_args()
with args.apk.open("rb") as stream:
    if hashlib.file_digest(stream, "sha256").hexdigest() != SHA256:
        raise RuntimeError("Expected the verified Google-signed 23.25.18 ARM64 APK")
guest = Guest(args.adb, args.t)
if not guest.run("/system/bin/pm", "path", "com.google.android.gms").startswith("package:/system/"):
    raise RuntimeError("Expected preinstalled GmsCore with no subsequent user update")
guest.put(args.apk, "gms-update.apk")
try:
    print(guest.run("/system/bin/sh", "-c",
                    f"cd {ROOT} && cat gms-update.apk | pm install -r -S $(wc -c <gms-update.apk)",
                    timeout=90000))
finally:
    guest.run("/system/bin/rm", "-f", ROOT + "/gms-update.apk")
