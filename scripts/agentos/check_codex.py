"""Ask the embedded Codex app-server for actual MCP tools, without login."""
import argparse
import base64
import json

from deploy import Guest, ROOT, PKG


def send(seq, method, params):
    data = dict(jsonrpc="2.0", method=method, params=params)
    if seq:
        data["id"] = seq
    payload = base64.b64encode((json.dumps(data) + "\n").encode()).decode()
    return "echo " + payload + " | base64 -d"


def verify(g):
    messages = "; ".join([
        send(1, "initialize", dict(clientInfo=dict(name="agentos_test", title="AgentOS", version="1.0"),
                                   capabilities=dict(experimentalApi=True))),
        "sleep 1", send(None, "initialized", {}), send(2, "mcpServerStatus/list", {}), "sleep 18",
    ])
    try:
        g.run("/system/bin/sh", "-c", f"cd {ROOT} && umask 077 && "
              f"({messages}) | timeout 28 sh run-codex.sh app-server --stdio >status.jsonl 2>status.err",
              timeout=35000)
        raw = g.shell(f"run-as {PKG} cat {g.data}/status.jsonl")
        for line in raw.splitlines():
            data = json.loads(line)
            if data.get("id") != 2:
                continue
            for server in data.get("result", {}).get("data", []):
                if server["name"] == "agentos":
                    tools = set(server.get("tools", {}))
                    if {"screenshot", "tap", "swipe", "key", "ui_dump", "input_text", "request_approval",
                        "run_ui_script", "annotate_screen", "end_voice_session",
                        "double_tap", "long_press", "drag", "two_finger"} <= tools:
                        print("Codex discovered", sorted(tools))
                        return
        raise RuntimeError("Codex did not discover the expected AgentOS tools")
    finally:
        g.run("/system/bin/rm", "-f", ROOT + "/status.jsonl", ROOT + "/status.err")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("-t", type=int, required=True)
    args = parser.parse_args()
    verify(Guest(args.adb, args.t))
