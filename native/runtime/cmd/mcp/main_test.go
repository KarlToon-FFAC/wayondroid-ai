package main

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"
)

func TestStandby(t *testing.T) {
	var in, out bytes.Buffer
	enc := json.NewEncoder(&in)
	req := func(m string, p object) { enc.Encode(object{"jsonrpc": "2.0", "id": "test", "method": m, "params": p}) }
	req("tools/list", nil)
	req("initialize", object{"protocolVersion": "2025-06-18"})
	enc.Encode(object{"jsonrpc": "2.0", "method": "notifications/initialized"})
	req("tools/list", nil)
	req("tools/call", object{"name": "native_status", "arguments": object{}})
	req("tools/call", object{"name": "native_status", "arguments": object{"shell": "PRIVATE"}})
	for _, name := range append(reserved, "exec", "shell") {
		req("tools/call", object{"name": name})
	}
	if err := serve(&in, &out); err != nil || strings.Contains(out.String(), "PRIVATE") {
		t.Fatal(err)
	}
	dec := json.NewDecoder(&out)
	for i := 0; i < 21; i++ {
		var r object
		if err := dec.Decode(&r); err != nil {
			t.Fatal(err)
		}
		if (r["error"] == nil) != (i >= 1 && i <= 3) {
			t.Fatalf("response %d", i)
		}
		if i == 2 && len(r["result"].(object)["tools"].([]any)) != 1 {
			t.Fatal("unexpected authority")
		}
	}
}
