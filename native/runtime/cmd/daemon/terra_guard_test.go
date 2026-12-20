package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

const secretText = "SECRET-TOKEN-sk-live-123 private-account@example.invalid"

// forbidTurn waits for the next client request (or EOF) and reports whether it was turn/start.
func forbidTurn(f fixtureRPC, sawTurn *bool) {
	if f.read.Scan() {
		var p packet
		if json.Unmarshal(f.read.Bytes(), &p) == nil && p.Method == "turn/start" {
			*sawTurn = true
		}
	}
}

func runRejected(t *testing.T, models any, tier any, model string) (event, bool) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var sawTurn bool
	work := t.TempDir()
	d := daemon{settings: settings{root: t.TempDir(), work: work}, emit: func(event) {}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": models})
		if _, ok := models.([]map[string]string); ok && len(models.([]map[string]string)) > 0 &&
			models.([]map[string]string)[0]["model"] == probeModel {
			p := f.expect("thread/start")
			f.reply(p, map[string]any{
				"model": model, "serviceTier": tier,
				"thread": map[string]string{"id": fixtureThread}, "cwd": work, "modelProvider": "openai",
				"approvalPolicy": "never", "sandbox": map[string]any{"type": "readOnly", "networkAccess": false},
			})
		}
		forbidTurn(f, &sawTurn)
	})
	ev := d.chat(ctx, "hello", nil)
	d.closeServer()
	return ev, sawTurn
}

func TestOnlyTerraModelListAllowsTurn(t *testing.T) {
	for name, models := range map[string][]map[string]string{
		"missing":   {{"model": "gpt-5"}},
		"prefix":    {{"model": "gpt-6.1-terra-pro"}},
		"suffix":    {{"model": "x-gpt-6.1-terra"}},
		"id-lookup": {{"id": "gpt-6.1"}},
	} {
		t.Run(name, func(t *testing.T) {
			ev, sawTurn := runRejected(t, models, nil, probeModel)
			if ev.Code != "terra_unavailable" || sawTurn || ev.Text != "" {
				t.Fatalf("got %+v turn=%v", ev, sawTurn)
			}
		})
	}
}

func TestThreadStartMismatchRejectsTurn(t *testing.T) {
	terra := []map[string]string{{"model": probeModel}}
	fast, flex := "fast", "flex"
	for name, c := range map[string]struct {
		model string
		tier  any
	}{
		"other-model": {"gpt-5", nil},
		"empty-model": {"", nil},
		"fast-tier":   {probeModel, fast},
		"flex-tier":   {probeModel, flex},
	} {
		t.Run(name, func(t *testing.T) {
			ev, sawTurn := runRejected(t, terra, c.tier, c.model)
			if ev.Code != "terra_standard_not_confirmed" || sawTurn {
				t.Fatalf("got %+v turn=%v", ev, sawTurn)
			}
		})
	}
}

func TestAuthErrorsDoNotLeakSensitiveText(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var sawTurn bool
	d := daemon{emit: func(event) {}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		p := f.expect("account/read")
		if f.write.Encode(map[string]any{"id": p.ID, "error": map[string]any{"code": 401, "message": secretText}}) != nil {
			t.Error("write error")
		}
		forbidTurn(f, &sawTurn)
	})
	ev := d.chat(ctx, "hello", nil)
	raw, _ := json.Marshal(ev)
	if ev.State != "error" || ev.Text != "" || sawTurn || strings.Contains(string(raw), "SECRET") ||
		strings.Contains(string(raw), "private-account") {
		t.Fatalf("auth error leaked or proceeded: %s", raw)
	}
	d.closeServer()
}

func TestLoginFailureDoesNotLeakSensitiveText(t *testing.T) {
	if code := loginFailure(secretText); code != "device_login_unsuccessful" {
		t.Fatalf("unexpected code %q", code)
	}
	if code := loginFailure("403 " + secretText); strings.Contains(code, "SECRET") || strings.Contains(code, "private") {
		t.Fatalf("leaked %q", code)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var events []event
	d := daemon{emit: func(e event) { events = append(events, e) }}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("")
		p := f.expect("account/login/start")
		f.reply(p, map[string]string{"type": "chatgptDeviceCode", "loginId": fixtureThread,
			"verificationUrl": deviceLoginURL, "userCode": "ABCD-1234"})
		f.notice("account/login/completed", map[string]any{"loginId": fixtureThread, "success": false, "error": secretText})
		f.account("")
	})
	ev := d.login(ctx)
	all, _ := json.Marshal(append(events, ev))
	if ev.State != "error" || ev.Text != "" || strings.Contains(string(all), "SECRET") ||
		strings.Contains(string(all), "private-account") {
		t.Fatalf("login failure leaked: %s", all)
	}
	d.closeServer()
}
