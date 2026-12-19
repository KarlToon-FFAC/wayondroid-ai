"""Stage only previously absent GApps files. Preserve the existing Android instance."""
import argparse
from pathlib import Path
import shlex
import tarfile
import time

from deploy import Guest, PKG
from gapps_overlay import FILES

parser = argparse.ArgumentParser()
parser.add_argument("--adb", default="adb")
parser.add_argument("-t", type=int, required=True)
parser.add_argument("overlay", type=Path)
args = parser.parse_args()
with tarfile.open(args.overlay) as tar:
    if tar.getnames() != FILES or any(not m.isfile() for m in tar):
        raise RuntimeError("Unexpected overlay layout")
g = Guest(args.adb, args.t)
instance = f"files/instances/{g.instance}"
backup = "before-google-" + time.strftime("%Y%m%d-%H%M%S")


def private(cmd):
    return g.shell(f"run-as {PKG} sh -c " + shlex.quote(f"cd {instance} && {cmd}"))


def idle():
    state = g.run("/system/bin/head", "-1", "/data/data/ai.agentos.console/files/response")
    if state.startswith(("RUNNING", "STOPPING")):
        raise RuntimeError("Wait until the active console operation ends")


idle()
for name in FILES:
    private(f"test ! -e rootless/rootfs/system/{name}")
g.put(args.overlay, "google.tar")
idle()
print("Stopping only the selected instance", flush=True)
print(g.shell(g.helper + " stop " + g.instance + " 8000"))
if "state=stopped" not in g.shell(g.helper + " status " + g.instance):
    raise RuntimeError("Instance still active")
print("Saving private on-device backup", backup, flush=True)
private(f"umask 077 && mkdir -m 700 {backup} && cd rootless && "
        f"tar -cf ../{backup}/instance.tar --exclude data/ssh/empty "
        "--exclude data/system/unsolzygotesocket --exclude data/system/ndebugsocket "
        "--exclude data/local/tmp/agentos/google.tar data rootfs/system/product rootfs/system/system_ext && "
        f"tar -tf ../{backup}/instance.tar >/dev/null")
private('cd rootless && tar -xf "$PWD/data/local/tmp/agentos/google.tar" -C rootfs/system && '
        "rm -f data/local/tmp/agentos/google.tar")
# Some Wayondroid builds lack package mirrors used for GMS module discovery.
# Leave existing binds and directories untouched.
private("cd rootless/rootfs && mkdir -p data_mirror/data_de/null/0 data_mirror/data_ce/null/0 && "
        "for kind in de ce; do "
        "dst=data_mirror/data_$kind/null/0/com.google.android.gms; "
        "if [ ! -e $dst ] && [ ! -L $dst ]; then "
        "src=/data/user_de/0; if [ $kind = ce ]; then src=/data/data; fi; "
        "ln -s $src/com.google.android.gms $dst || exit 1; fi; done")
print("Overlay installed. Starting console through the Wayondroid shortcut.")
print(g.shell(f"am start -n {PKG}/com.hexadecinull.vineos.MainActivity "
              "-a com.hexadecinull.vineos.action.LAUNCH_APP "
              f"--es com.hexadecinull.vineos.extra.INSTANCE_ID {g.instance} "
              "--es com.hexadecinull.vineos.extra.PACKAGE ai.agentos.console"))

time.sleep(4)
if "state=stopped" in g.shell(g.helper + " status " + g.instance):
    # The host UI sometimes retains the state from before the helper stop.
    if "=running" in g.shell(g.helper + " list") or "=booting" in g.shell(g.helper + " list"):
        raise RuntimeError("Another instance is active. Reopen the selected instance from Wayondroid.")
    g.shell(f"am force-stop {PKG}")
    print(g.shell(f"am start -n {PKG}/com.hexadecinull.vineos.MainActivity "
                  "-a com.hexadecinull.vineos.action.LAUNCH_APP "
                  f"--es com.hexadecinull.vineos.extra.INSTANCE_ID {g.instance} "
                  "--es com.hexadecinull.vineos.extra.PACKAGE ai.agentos.console"))
