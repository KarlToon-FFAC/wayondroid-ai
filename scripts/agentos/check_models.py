"""Compare the on-device model picker with Codex's signed-in catalog, without new turns."""
import argparse
import json
import re
from check_codex import send
from deploy import Guest, ROOT, PKG


def verify(guest):
    commands = [
        send(1, "initialize", dict(clientInfo=dict(name="agentos_models", title="AgentOS", version="1"))),
        "sleep 1", send(None, "initialized", {}), send(2, "model/list", {"limit": 100}), "sleep 8",
    ]
    try:
        guest.run("/system/bin/sh", "-c",
                  f"cd {ROOT} && umask 077 && ({'; '.join(commands)}) | "
                  "timeout 24 sh run-codex.sh app-server --stdio >picker-test.jsonl 2>/dev/null",
                  timeout=29000)
        raw = guest.shell(f"run-as {PKG} cat {guest.data}/picker-test.jsonl")
        result = next(json.loads(line)["result"] for line in raw.splitlines() if json.loads(line).get("id") == 2)
        if result.get("nextCursor"):
            raise RuntimeError("This catalog needs more than one page")
        available = {m["id"] for m in result["data"] if not m.get("hidden")}
        path = guest.data.removesuffix("/local/tmp/agentos") + "/data/ai.agentos.console/files/models.json"
        state = json.loads(guest.shell(f"run-as {PKG} cat {path}"))
        groups = {}
        keep = set()
        for mid in available:
            match = re.fullmatch(r"gpt-([0-9.]+)-(astra|sol|terra|luna)", mid)
            if not match:
                keep.add(mid)
                continue
            version = tuple(map(int, match.group(1).split(".")))
            family = match.group(2)
            groups[family] = max(groups.get(family, ((), "")), (version, mid))
        available = keep | {item[1] for item in groups.values()}
        visible = {m["id"] for m in state["models"]}
        if not available or available != visible:
            raise RuntimeError(f"Catalog and picker differ: {sorted(available ^ visible)}")
        if state.get("selected") not in (*visible, None, "", "auto"):
            raise RuntimeError("Picker has an unavailable selection")
        defaults = {m["id"] for m in result["data"] if m.get("isDefault")}
        actual = {m["id"] for m in state["models"] if m.get("isDefault")}
        if actual != defaults or len(defaults) != 1:
            raise RuntimeError("The app default does not match Codex")
        print("Verified", len(visible), "models. Selected", state.get("selected") or "auto",
              "Default", next(iter(defaults)))
    finally:
        guest.run("/system/bin/rm", "-f", ROOT + "/picker-test.jsonl")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("-t", type=int, required=True)
    args = parser.parse_args()
    verify(Guest(args.adb, args.t))
