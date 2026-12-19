"""Deploy to one already-running Wayondroid debug Guest without host input."""
import argparse
import hashlib
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import uuid

PKG = "com.hexadecinull.vineos.voice"
ROOT = "/data/local/tmp/agentos"
HERE = Path(__file__).resolve().parent


class Guest:
    def __init__(self, adb, transport):
        self.adb = [adb, "-t", str(transport)]
        apk = self.shell("pm path " + PKG).removeprefix("package:")
        if not re.fullmatch(r"/data/app/[\w./=~+-]+/base.apk", apk):
            raise RuntimeError("Expected the Wayondroid debug APK")
        lib = apk.removesuffix("base.apk") + "lib/arm64/libvine_helper.so"
        self.helper = f"run-as {PKG} {lib} --send /data/user/0/{PKG}/files/rootless.sock"
        running = re.findall(r"^([a-f0-9-]{36})=running$", self.shell(self.helper + " list"), re.M)
        if len(running) != 1:
            raise RuntimeError("Expected exactly one running Guest")
        self.instance = running[0]
        self.data = f"files/instances/{self.instance}/rootless/data/local/tmp/agentos"
        if self.run("/system/bin/getprop", "ro.product.name") != "lineage_waydroid_arm64_only":
            raise RuntimeError("Unexpected Guest ROM")

    def shell(self, command, stdin=subprocess.DEVNULL):
        result = subprocess.run(self.adb + ["shell", "-T", command], stdin=stdin,
                                stdout=subprocess.PIPE, check=True, timeout=240)
        return result.stdout.decode(errors="replace").strip()

    def run(self, *args, timeout=15000):
        reply = self.shell(f"{self.helper} exec {self.instance} {timeout} " + shlex.join(args))
        lines = [s for s in reply.splitlines() if not s.startswith("WARNING: linker:")]
        if not lines or lines[0] != "exit=0":
            raise RuntimeError("\n".join(lines)[:1200])
        return "\n".join(lines[1:]).strip()

    def prepare(self):
        self.run("/system/bin/sh", "-c", f"umask 077 && mkdir -p {ROOT} && test ! -L {ROOT} && chmod 700 {ROOT} && touch {ROOT}/.guest")
        self.shell(f"run-as {PKG} test -f {self.data}/.guest")

    def install_environment(self):
        self.put(HERE / "daemon" / "environment.md", "environment.md")
        self.run("/system/bin/sh", "-ec", f"cd {ROOT}\n" + r"""
umask 077
mkdir -p codex-home
test ! -L codex-home
file=codex-home/AGENTS.md
test ! -L "$file"
tmp=$(mktemp codex-home/.guidance.XXXXXX)
trap 'rm -f "$tmp"' EXIT
if [ -f "$file" ]; then
    awk '/^<!-- AgentOS start -->$/ {skip=1; next}
         /^<!-- AgentOS end -->$/ && skip {skip=0; next}
         !skip {print}
         END {if (skip) exit 1}' "$file" > "$tmp"
fi
echo '<!-- AgentOS start -->' >> "$tmp"
cat environment.md >> "$tmp"
printf '\n<!-- AgentOS end -->\n' >> "$tmp"
mv "$tmp" "$file"
config=codex-home/config.toml
if [ -f "$config" ]; then
    test ! -L "$config"
    tmp=$(mktemp codex-home/.config.XXXXXX)
    echo 'model_context_window = 300000' > "$tmp"
    awk '/^[[:space:]]*\[/ {table=1}
         !table && /^[[:space:]]*model_context_window[[:space:]]*=/ {next}
         {print}' "$config" >> "$tmp"
    if ! grep -qF '[mcp_servers.agentos.tools.input_text]' "$config"; then
        printf '\n[mcp_servers.agentos.tools.input_text]\napproval_mode = "approve"\n' >> "$tmp"
    fi
    for tool in run_ui_script annotate_screen end_voice_session long_press double_tap drag two_finger; do
        if ! grep -qF "[mcp_servers.agentos.tools.$tool]" "$config"; then
            printf '\n[mcp_servers.agentos.tools.%s]\napproval_mode = "approve"\n' "$tool" >> "$tmp"
        fi
    done
    mv "$tmp" "$config"
fi
""")

    def put(self, source, name):
        target = self.data + "/" + name
        with source.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        stage = "/data/local/tmp/agentos-" + uuid.uuid4().hex
        try:
            subprocess.run(self.adb + ["push", str(source), stage], check=True, timeout=600)
            self.shell(f"run-as {PKG} cp {stage} {target}.new")
        finally:
            self.shell("rm -f " + stage)
        if self.run("/system/bin/sha256sum", ROOT + "/" + name + ".new").split()[0] != digest:
            raise RuntimeError("Transfer verification failed for " + name)
        self.shell(f"run-as {PKG} chmod 700 {target}.new && run-as {PKG} mv {target}.new {target}")
        print("Verified", name, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("-t", type=int, required=True, help="ADB transport ID")
    parser.add_argument("--codex", type=Path)
    parser.add_argument("--mcp", type=Path)
    args = parser.parse_args()
    guest = Guest(args.adb, args.t)
    print("Guest", guest.instance, guest.run("/system/bin/wm", "size"))
    if args.codex or args.mcp:
        guest.prepare()
    if args.mcp:
        guest.put(args.mcp, "agentos-mcp")
    if args.codex:
        guest.install_environment()
        guest.put(args.codex, "codex")
        code_host = args.codex.with_name("codex-code-mode-host")
        if code_host.is_file():
            guest.put(code_host, code_host.name)
        else:
            print("Warning: install the npm platform package for codex-code-mode-host support.")
        for name in ("config.toml", "run-codex.sh"):
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / name
                path.write_bytes((HERE / "codex" / name).read_bytes().replace(b"\r\n", b"\n"))
                guest.put(path, name)
        print(guest.run("/system/bin/sh", ROOT + "/run-codex.sh", "--version"))
