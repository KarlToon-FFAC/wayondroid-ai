package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
)

// Host upgrades replace the binaries without rerunning deploy.py. Replace
// only the block it owns, preserving any user instructions around it.
func refreshGuestInstructions(dir string) error {
	if !regularDirectory(dir) {
		return nil
	}
	const start = "<!-- AgentOS start -->"
	const end = "<!-- AgentOS end -->"
	file := filepath.Join(dir, "AGENTS.md")
	raw, err := readConsoleFile(file, 1<<20)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	current := string(raw)
	if current == "" {
		current = start + "\n" + end + "\n"
	}
	if strings.Count(current, start) == 1 && strings.Count(current, end) == 1 {
		prefix, rest, _ := strings.Cut(current, start)
		if _, suffix, ok := strings.Cut(rest, end); ok {
			next := prefix + start + "\n" + strings.TrimSpace(realtimeEnvironment) + "\n" + end + suffix
			if next != current {
				if err = writePrivateFile(dir, "AGENTS.md", []byte(next)); err != nil {
					return err
				}
			}
		}
	}
	data, err := readConsoleFile(filepath.Join(dir, "config.toml"), 1<<20)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	// Follow the shipped tap/swipe policy only on a standard installation.
	// Never overwrite a customized per-tool choice.
	config := string(data)
	standard := strings.ReplaceAll(config, "\r\n", "\n")
	for _, name := range []string{"tap", "swipe"} {
		if !strings.Contains(standard, "[mcp_servers.agentos.tools."+name+"]\napproval_mode = \"approve\"") {
			return nil
		}
	}
	for _, name := range []string{"double_tap", "long_press", "drag", "two_finger"} {
		if strings.Contains(config, "agentos.tools."+name) {
			continue
		}
		config += "\n[mcp_servers.agentos.tools." + name + "]\napproval_mode = \"approve\"\n"
	}
	if config == string(data) {
		return nil
	}
	return writePrivateFile(dir, "config.toml", []byte(config))
}
