"""Read-only on-device smoke test. Never print or retain screen data."""
import argparse
import base64
import json
import struct
from deploy import Guest, ROOT, PKG

parser = argparse.ArgumentParser()
parser.add_argument("--adb", default="adb")
parser.add_argument("-t", type=int, required=True)
parser.add_argument("--codex", action="store_true")
args = parser.parse_args()
guest = Guest(args.adb, args.t)
requests = [
    ("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                    "clientInfo": {"name": "probe", "version": "1"}}),
    ("notifications/initialized", {}),
    ("tools/list", {}),
    ("tools/call", {"name": "screenshot", "arguments": {}}),
    ("tools/call", {"name": "ui_dump", "arguments": {}}),
]
lines = []
for i, (method, params) in enumerate(requests):
    msg = {"jsonrpc": "2.0", "method": method, "params": params}
    if i != 1:
        msg["id"] = i
    lines.append(json.dumps(msg))
encoded = base64.b64encode(("\n".join(lines) + "\n").encode()).decode()
try:
    guest.run("/system/bin/sh", "-c",
              f"cd {ROOT} && umask 077 && echo {encoded} | base64 -d | ./agentos-mcp > probe.jsonl", timeout=45000)
    raw = guest.shell(f"run-as {PKG} cat {guest.data}/probe.jsonl")
finally:
    guest.run("/system/bin/rm", "-f", ROOT + "/probe.jsonl")
results = {v["id"]: v["result"] for v in map(json.loads, raw.splitlines())}
print("MCP", results[0]["protocolVersion"], [t["name"] for t in results[2]["tools"]])
for i in (3, 4):
    item = results[i]["content"][0]
    if results[i].get("isError"):
        raise RuntimeError(item["text"][:300])
    if i == 3:
        png = base64.b64decode(item["data"], validate=True)
        if not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise ValueError("Invalid screenshot")
        print("PNG", struct.unpack(">II", png[16:24]))
    else:
        print("UI characters", len(item["text"]))
if args.codex:
    print(guest.run("/system/bin/sh", ROOT + "/run-codex.sh", "mcp", "list"))
