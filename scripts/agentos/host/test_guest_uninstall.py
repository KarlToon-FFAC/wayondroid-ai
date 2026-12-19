"""Exercise UID_REMOVED in one running Android 13 instance (Python 3.11+).

    py -3.12 test_guest_uninstall.py -t 1 INSTANCE_UUID --sdk SDK_PATH --rounds 3

Only installs and removes fresh, component-free packages signed by a temporary key.
"""
import argparse
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from deploy import Guest, ROOT


def build_probe(sdk, work):
    tools = max((p for p in (sdk / "build-tools").iterdir()
                 if re.fullmatch(r"\d+\.\d+\.\d+", p.name)),
                key=lambda p: tuple(map(int, p.name.split("."))))
    platform = max((p for p in (sdk / "platforms").glob("android-*")
                    if p.name[8:].isdigit()), key=lambda p: int(p.name[8:]))
    signer = ["java", "-jar", tools / "lib/apksigner.jar"]
    key = work / "probe.p12"
    if not key.exists():
        subprocess.run(["keytool", "-genkeypair", "-keystore", key, "-storetype", "PKCS12",
                        "-storepass", "android", "-keypass", "android", "-alias", "probe",
                        "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                        "-dname", "CN=Disposable Uninstall Probe"], check=True)
    package = "ai.agentos.uninstalltest.p" + uuid.uuid4().hex
    manifest = work / "AndroidManifest.xml"
    manifest.write_text(f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{package}" android:versionCode="1">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="33"/>
    <application android:hasCode="false" android:allowBackup="false"/>
</manifest>""", encoding="utf-8")
    apk = work / (package + ".apk")
    aapt = tools / ("aapt.exe" if sys.platform == "win32" else "aapt")
    subprocess.run([aapt, "package", "-M", manifest, "-I", platform / "android.jar",
                    "-F", apk], check=True)
    subprocess.run([*signer, "sign", "--ks", key, "--ks-pass", "pass:android", apk], check=True)
    subprocess.run([*signer, "verify", apk], check=True)
    return package, apk


def snapshot(guest):
    names = ("system_server", "zygote64", "surfaceflinger")
    output = guest.run("/system/bin/sh", "-ec", "for p in " + " ".join(names) +
                       '; do pidof "$p"; done')
    pids = [line for line in output.splitlines() if line.isdigit()]
    if len(pids) != len(names):
        raise RuntimeError("Missing or ambiguous system process")
    events = guest.run("/system/bin/logcat", "-b", "events", "-d", "-v", "epoch",
                       "-s", "am_crash:I")
    return dict(zip(names, pids)), {line for line in events.splitlines()
                                   if re.search(r"\bam_crash\s*:", line)}


def run_probe(guest, package, apk):
    def installed():
        return "package:" + package in guest.run(
            "/system/bin/pm", "list", "packages", "-u", package).splitlines()

    if installed():
        raise RuntimeError("Probe package already exists")
    path = ROOT + "/" + apk.name
    guest.put(apk, apk.name)
    try:
        result = guest.run("/system/bin/sh", "-c",
                           f"cat {path} | pm install -R -S {apk.stat().st_size}", timeout=60000)
        if "Success" not in result.splitlines():
            raise RuntimeError("Probe install failed: " + result)
        result = guest.run("/system/bin/pm", "uninstall", package, timeout=60000)
        if "Success" not in result.splitlines():
            raise RuntimeError("Probe uninstall failed: " + result)
    finally:
        guest.run("/system/bin/rm", "-f", path)
    time.sleep(5)  # UID_REMOVED is dispatched asynchronously after pm returns.
    if installed():
        raise RuntimeError("Probe still installed after uninstall")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("-t", type=int, required=True)
    parser.add_argument("instance", type=uuid.UUID)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--rounds", type=int, default=1)
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    if sys.version_info < (3, 11) or args.rounds < 1:
        parser.error("Use Python 3.11+ and a positive round count")
    guest = Guest(args.adb, args.t)
    if guest.instance != str(args.instance) or guest.run("/system/bin/getprop", "ro.build.version.sdk") != "33":
        raise RuntimeError("Expected the specified Android 13 instance")
    guest.prepare()
    before, events = snapshot(guest)
    print("Before", before, flush=True)
    with tempfile.TemporaryDirectory() as tmp:
        for number in range(1, args.rounds + 1):
            package, apk = build_probe(args.sdk, Path(tmp))
            print(f"Round {number}/{args.rounds}", package, flush=True)
            run_probe(guest, package, apk)
            after, current = snapshot(guest)
            print("After", after, "new am_crash:", len(current - events), flush=True)
            if before != after or current - events:
                raise RuntimeError("System processes changed or a new crash was recorded")


if __name__ == "__main__":
    main()
