package main

import (
	"context"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestApprovalDecisions(t *testing.T) {
	for _, decision := range []string{"allow", "deny"} {
		t.Run(decision, func(t *testing.T) {
			g := accessibilityFixture(t)
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			path := filepath.Join(g.a11yDirectory, "approval.request")
			reply := filepath.Join(g.a11yDirectory, "approval.response")
			if err := writeConsoleRequest(reply, "stale-id\nallow\n"); err != nil {
				t.Fatal(err)
			}
			results := make(chan toolResult, 1)
			go func() {
				result, err := g.requestApproval(ctx, "Delete the selected draft?")
				if err != nil {
					results <- toolResult{IsError: true, Content: []content{{Text: err.Error()}}}
				} else {
					results <- toolResult{Content: []content{result}}
				}
			}()
			data := waitForApproval(t, ctx, path)
			lines := strings.Split(data, "\n")
			if len(lines) != 3 || lines[1] != "Delete the selected draft?" {
				t.Fatalf("unexpected approval request %q", data)
			}
			if id, err := hex.DecodeString(lines[0]); err != nil || len(id) != 16 {
				t.Fatalf("invalid request ID %q (%v)", lines[0], err)
			}
			if _, err := g.call(ctx, "tap", map[string]int{"x": 1, "y": 2}); err == nil {
				t.Fatal("tap was allowed during approval")
			}
			if err := writeConsoleRequest(reply, lines[0]+"\n"+decision+"\n"); err != nil {
				t.Fatal(err)
			}
			result := <-results
			want := "APPROVED:"
			if decision == "deny" {
				want = "DENIED:"
			}
			if result.IsError || !strings.HasPrefix(result.Content[0].Text, want) {
				t.Fatalf("expected %q result, got %#v", want, result)
			}
			if _, err := os.Stat(path); !os.IsNotExist(err) {
				t.Fatalf("approval request was retained: %v", err)
			}
		})
	}
}

func TestMCPApprovalCancellation(t *testing.T) {
	g := accessibilityFixture(t)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	in, client := io.Pipe()
	defer in.Close()
	defer client.Close()
	done := make(chan error, 1)
	go func() { done <- serve(ctx, in, io.Discard, g) }()
	for _, line := range []string{
		`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}`,
		`{"jsonrpc":"2.0","id":"approval","method":"tools/call","params":{"name":"request_approval","arguments":{"operation":"Send this draft?"}}}`,
	} {
		if _, err := fmt.Fprintln(client, line); err != nil {
			t.Fatal(err)
		}
	}
	path := filepath.Join(g.a11yDirectory, "approval.request")
	waitForApproval(t, ctx, path)
	if _, err := fmt.Fprintln(client, `{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"approval"}}`); err != nil {
		t.Fatal(err)
	}
	client.Close()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("approval did not stop after cancellation")
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("cancelled approval request was retained: %v", err)
	}
}

func TestApprovalRequiresConnectedService(t *testing.T) {
	g := accessibilityFixture(t)
	if err := os.Remove(filepath.Join(g.a11yDirectory, "a11y.enabled")); err != nil {
		t.Fatal(err)
	}
	result, err := g.requestApproval(context.Background(), "Approve a change")
	if err != nil || !strings.HasPrefix(result.Text, "DENIED:") {
		t.Fatalf("approval from disconnected service: %q, %v", result.Text, err)
	}
	if _, err := os.Stat(filepath.Join(g.a11yDirectory, "approval.request")); !os.IsNotExist(err) {
		t.Fatalf("wrote an approval with a disconnected service: %v", err)
	}
}

func TestApprovalOperationValidation(t *testing.T) {
	tool := findTool("request_approval")
	for _, input := range []string{`{}`, `{"operation":""}`, `{"operation":"line\nbreak"}`, `{"operation":"\u202Etext"}`, `{"operation":21}`} {
		if _, err := tool.parseArguments([]byte(input)); err == nil {
			t.Fatalf("accepted invalid operation %s", input)
		}
	}
	if args, err := tool.parseArguments([]byte(`{"operation":"确认删除这条草稿？"}`)); err != nil || args.operation == "" {
		t.Fatalf("rejected valid operation %q: %v", args.operation, err)
	}
}

func waitForApproval(t *testing.T, ctx context.Context, path string) string {
	t.Helper()
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for {
		data, err := os.ReadFile(path)
		if err == nil {
			return string(data)
		}
		if !os.IsNotExist(err) {
			t.Fatal(err)
		}
		select {
		case <-ctx.Done():
			t.Fatal("no approval request was published")
			return ""
		case <-ticker.C:
		}
	}
}
