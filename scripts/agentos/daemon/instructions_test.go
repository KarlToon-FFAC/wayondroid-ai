package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestGuestInstructionsUpgrade(t *testing.T) {
	dir := t.TempDir()
	save := func(name, text string) {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
	}
	save("AGENTS.md", "mine\n<!-- AgentOS start -->\nold\n<!-- AgentOS end -->\nalso mine")
	save("config.toml", "[mcp_servers.agentos.tools.tap]\napproval_mode = \"approve\"\n[mcp_servers.agentos.tools.swipe]\napproval_mode = \"approve\"\n[mcp_servers.agentos.tools.drag]\napproval_mode = \"prompt\"\n")
	for i := 0; i < 2; i++ {
		if err := refreshGuestInstructions(dir); err != nil {
			t.Fatal(err)
		}
	}
	doc, _ := os.ReadFile(filepath.Join(dir, "AGENTS.md"))
	cfg, _ := os.ReadFile(filepath.Join(dir, "config.toml"))
	if !strings.HasPrefix(string(doc), "mine\n") || !strings.HasSuffix(string(doc), "also mine") || !strings.Contains(string(doc), "two_finger") || strings.Count(string(cfg), "tools.two_finger]") != 1 || strings.Count(string(cfg), "tools.drag]") != 1 || !strings.Contains(string(cfg), "\"prompt\"") {
		t.Fatal("managed update did not preserve settings")
	}
}
