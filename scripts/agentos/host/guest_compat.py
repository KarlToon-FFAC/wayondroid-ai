"""Apply a pinned, reversible update to one stopped Voice instance."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import tempfile
import uuid

PKG = "com.hexadecinull.vineos.voice"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def update_guest_file(relative, backup_name, original_digest, patched_digest, plan_update):
    parser = argparse.ArgumentParser()
    parser.add_argument("-t", type=int, required=True)
    parser.add_argument("instance")
    parser.add_argument("--restore", action="store_true")
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    if str(uuid.UUID(args.instance)) != args.instance:
        raise ValueError("Expected canonical instance UUID")
    adb = [args.adb, "-t", str(args.t)]
    base = "files/instances/" + args.instance + "/rootless/"
    target = base + relative
    backup = base + backup_name

    def shell(*cmd):
        return subprocess.check_output(adb + ["shell", "run-as", PKG, *cmd]).decode().strip()

    def stopped():
        apk = subprocess.check_output(adb + ["shell", "pm", "path", PKG]).decode().strip()
        if not re.fullmatch(r"package:/data/app/[\w./=~+-]+/base.apk", apk):
            raise RuntimeError("Unexpected host package")
        helper = apk[8:-8] + "lib/arm64/libvine_helper.so"
        state = shell(helper, "--send", "/data/user/0/" + PKG + "/files/rootless.sock", "list")
        if state != args.instance + "=stopped":
            raise RuntimeError("Expected a single stopped guest")

    def read(name):
        return subprocess.check_output(adb + ["exec-out", "run-as", PKG, "cat", name])

    stopped()
    absolute = shell("realpath", target)
    if absolute != shell("pwd") + "/" + target:
        raise RuntimeError("Unexpected guest file path")
    current = read(target)
    if digest(current) == original_digest:
        if args.restore:
            print("Already original", original_digest)
            return
        shell("cp", "-n", target, backup)
    if shell("realpath", backup) != shell("pwd") + "/" + backup:
        raise RuntimeError("Unexpected backup path")
    original = read(backup)
    data = plan_update(current, original, args.restore)
    if digest(data) != (original_digest if args.restore else patched_digest):
        raise ValueError("Unexpected output digest")
    if data == current:
        print("Already applied", patched_digest)
        return
    token = uuid.uuid4().hex
    stage = "/data/local/tmp/agentos-compat-" + token
    new = target + "." + token
    with tempfile.TemporaryDirectory() as tmp:
        local = Path(tmp) / "payload"
        local.write_bytes(data)
        try:
            subprocess.run(adb + ["push", str(local), stage], check=True)
            shell("cp", stage, new)
            shell("chmod", "644", new)
            if read(new) != data or read(target) != current or read(backup) != original:
                raise RuntimeError("Target or backup changed during transfer")
            stopped()
            shell("mv", new, target)
            if read(target) != data:
                raise RuntimeError("Final verification failed")
            print("Verified", digest(data))
        finally:
            shell("rm", "-f", new)
            subprocess.run(adb + ["shell", "rm", "-f", stage], check=True)
