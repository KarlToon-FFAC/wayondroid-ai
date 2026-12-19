from deploy import Guest, ROOT, HERE
import argparse
from pathlib import Path
import ipaddress
import tempfile
import time

parser = argparse.ArgumentParser(description="Install the console in the running Wayondroid Android 13 instance")
parser.add_argument("--adb", default="adb")
parser.add_argument("-t", type=int, required=True)
parser.add_argument("--no-launch", action="store_true")
parser.add_argument("--daemon", type=Path)
parser.add_argument("--apk", type=Path)
parser.add_argument("--system-app", action="store_true", help="Also stage the verified console APK as a privileged guest app for the next guest boot")
parser.add_argument("--dns", type=ipaddress.IPv4Address, help="Guest DNS when /etc/resolv.conf is missing")
args = parser.parse_args()
if args.system_app and not args.apk:
    parser.error("--system-app requires --apk")
g = Guest(args.adb, args.t)
g.prepare()


def shell(command, timeout=15000):
    return g.run("/system/bin/sh", "-c", f"cd {ROOT} && {command}", timeout=timeout)


if args.dns:
    shell(f"test -e /etc/resolv.conf || (set -C; echo nameserver {args.dns} > /etc/resolv.conf)")
if args.daemon:
    g.install_environment()
    g.put(args.daemon, "agentosd")
    for name in ("start.sh", "agentos.rc"):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / name
            src.write_bytes((HERE / name).read_bytes().replace(b"\r\n", b"\n").rstrip() + b"\n")
            g.put(src, name)
    shell("cp agentos.rc /system/etc/init/agentos.rc && chmod 644 /system/etc/init/agentos.rc")
    state = shell("getprop init.svc.agentos_console")
    if state:
        pid = shell("getprop init.svc_debug_pid.agentos_console")
        shell("setprop ctl.restart agentos_console")
        time.sleep(1)
        # On this rootless build init can remain in 'stopping' until the old daemon exits.
        if pid.isdigit() and shell("getprop init.svc.agentos_console") == "stopping":
            shell(f'if [ "$(cat /proc/{pid}/comm)" = agentosd ] && '
                  f'[ "$(getprop init.svc_debug_pid.agentos_console)" = {pid} ]; then kill -TERM {pid}; fi')
        for _ in range(20):
            if (shell("getprop init.svc.agentos_console") == "running"
                    and shell("getprop init.svc_debug_pid.agentos_console") != pid):
                break
            time.sleep(0.5)
        else:
            raise RuntimeError("AgentOS service restart failed")
    else:
        shell("nohup /system/bin/sh start.sh </dev/null >/dev/null 2>&1 &")
    print("Startup service installed. Init state:", state or "available after reboot")
if args.apk:
    g.put(args.apk, "console.apk")
    try:
        result = shell("cat console.apk | pm install -r -S $(wc -c < console.apk)", 60000)
        if "Success" not in result:
            raise RuntimeError(result)
        print(result)
        if args.system_app:
            g.put(HERE / "ui" / "privapp-permissions-agentos.xml", "privapp-agentos.xml")
            shell("""set -e
                dst=/system/priv-app/AgentOS
                perms=/system/etc/permissions/privapp-permissions-agentos.xml
                mkdir -p "$dst"
                chmod 755 "$dst"
                cp privapp-agentos.xml "$perms.new"
                chmod 644 "$perms.new"
                mv "$perms.new" "$perms"
                cp console.apk "$dst/AgentOS.apk.new"
                chmod 644 "$dst/AgentOS.apk.new"
                mv "$dst/AgentOS.apk.new" "$dst/AgentOS.apk"
                """, 60000)
            print("Guest system app staged. Verify after guest restart.")
    finally:
        shell("rm -f console.apk")
    if not args.no_launch:
        print(shell("am start -n ai.agentos.console/.ConsoleActivity"))
