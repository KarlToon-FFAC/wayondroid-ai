package main

import (
	"bufio"
	"context"
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"
)

const (
	fixtureThread = "d96c371a-52e0-41bd-9fd0-757aa617eb00"
	fixtureTurn   = "turn-fixture"
)

type fixtureRPC struct {
	t     *testing.T
	read  *bufio.Scanner
	write *json.Encoder
}

func newFixture(t *testing.T, ctx context.Context, play func(fixtureRPC)) *rpc {
	t.Helper()
	serverRead, clientWrite, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	clientRead, serverWrite, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	t.Cleanup(func() {
		clientWrite.Close()
		serverWrite.Close()
		serverRead.Close()
		clientRead.Close()
		<-done
	})
	go func() {
		defer close(done)
		defer serverWrite.Close()
		play(fixtureRPC{t: t, read: bufio.NewScanner(serverRead), write: json.NewEncoder(serverWrite)})
	}()
	return newRPC(ctx, &child{in: clientWrite, out: clientRead, done: done})
}

func (f fixtureRPC) expect(method string) packet {
	f.t.Helper()
	var p packet
	if !f.read.Scan() || json.Unmarshal(f.read.Bytes(), &p) != nil || p.Method != method {
		f.t.Errorf("expected request %q, got %q", method, p.Method)
	}
	return p
}

func (f fixtureRPC) reply(p packet, result any) {
	f.t.Helper()
	if f.write.Encode(map[string]any{"id": p.ID, "result": result}) != nil {
		f.t.Error("write fixture response")
	}
}

func (f fixtureRPC) account(kind string) {
	var account any
	if kind != "" {
		account = map[string]string{"type": kind, "email": "private-account@example.invalid"}
	}
	f.reply(f.expect("account/read"), map[string]any{"account": account, "requiresOpenaiAuth": true})
}

func (f fixtureRPC) thread(p packet, cwd string) {
	f.reply(p, map[string]any{
		"model": probeModel, "serviceTier": nil,
		"thread": map[string]string{"id": fixtureThread}, "cwd": cwd, "modelProvider": "openai",
		"approvalPolicy": "never", "sandbox": map[string]any{"type": "readOnly", "networkAccess": false},
	})
}

func (f fixtureRPC) notice(method string, fields map[string]any) {
	f.t.Helper()
	fields["threadId"] = fixtureThread
	if f.write.Encode(map[string]any{"method": method, "params": fields}) != nil {
		f.t.Error("write fixture notification")
	}
}

func TestChatStreamingSteeringInterruptAndResume(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	root, work := t.TempDir(), t.TempDir()
	var events []event
	d := daemon{settings: settings{root: root, work: work}, emit: func(e event) {
		events = append(events, e)
	}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		p := f.expect("thread/start")
		var params map[string]any
		if json.Unmarshal(p.Params, &params) != nil || params["sandbox"] != "read-only" ||
			params["approvalPolicy"] != "never" || params["modelProvider"] != "openai" || params["cwd"] != work {
			t.Error("request failed to constrain thread")
		}
		f.thread(p, work)
		p = f.expect("turn/start")
		if !strings.Contains(string(p.Params), `"model":"gpt-6.1-terra"`) || !strings.Contains(string(p.Params), `"serviceTier":null`) {
			t.Error("wrong model or tier")
		}
		turn := map[string]string{"id": fixtureTurn, "status": "inProgress"}
		f.notice("turn/started", map[string]any{"turn": turn})
		f.notice("item/agentMessage/delta", map[string]any{"turnId": fixtureTurn, "itemId": "a1", "delta": "公"})
		f.reply(p, map[string]any{"turn": turn})
		p = f.expect("turn/steer")
		if !strings.Contains(string(p.Params), `"expectedTurnId":"turn-fixture"`) {
			t.Error("steer omitted expected turn id")
		}
		f.reply(p, map[string]string{"turnId": fixtureTurn})
		f.notice("item/agentMessage/delta", map[string]any{"turnId": fixtureTurn, "itemId": "a1", "delta": "开"})
		f.notice("item/agentMessage/delta", map[string]any{"turnId": "prior-turn", "delta": "STALE"})
		f.notice("item/completed", map[string]any{"turnId": fixtureTurn,
			"item": map[string]string{"type": "reasoning", "text": "PRIVATE_REASONING"},
		})
		f.notice("thread/tokenUsage/updated", map[string]any{"turnId": fixtureTurn, "tokenUsage": map[string]any{
			"last": map[string]int{"totalTokens": 5}, "total": map[string]int{"totalTokens": 20},
			"modelContextWindow": 3000,
		}})
		p = f.expect("turn/interrupt")
		if !strings.Contains(string(p.Params), `"turnId":"turn-fixture"`) {
			t.Error("interrupt omitted turn id")
		}
		f.notice("turn/completed", map[string]any{"turn": map[string]string{"id": fixtureTurn, "status": "interrupted"}})
		f.reply(p, struct{}{})
	})
	controls := make(chan command, 2)
	controls <- command{Op: "steer", Text: "update"}
	controls <- command{Op: "interrupt"}
	reply := d.chat(ctx, "hello", controls)
	if reply.Code != "turn_interrupted" {
		t.Fatalf("chat terminal state: %+v", reply)
	}
	var streamed string
	var steered, interrupted, usage bool
	for _, e := range events {
		if e.State == "delta" {
			streamed += e.Text
		}
		steered = steered || e.Code == "turn_steered"
		interrupted = interrupted || e.Code == "turn_interrupt_accepted"
		usage = usage || e.Code == "token_usage"
	}
	if streamed != "公开" || !steered || !interrupted || !usage {
		t.Fatalf("unexpected stream: %q %v %v %v", streamed, steered, interrupted, usage)
	}
	restarted := daemon{settings: d.settings}
	restarted.server = newFixture(t, ctx, func(f fixtureRPC) {
		p := f.expect("thread/resume")
		if !strings.Contains(string(p.Params), `"threadId":"`+fixtureThread+`"`) ||
			!strings.Contains(string(p.Params), `"excludeTurns":true`) {
			t.Error("resume request lost stored thread id")
		}
		f.thread(p, work)
	})
	if ev := restarted.resume(ctx); ev.Code != "thread_resumed" {
		t.Fatalf("resume terminal state: %+v", ev)
	}
}

func TestChatRejectsAPIKeyAccount(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	d := daemon{server: newFixture(t, ctx, func(f fixtureRPC) { f.account("apiKey") })}
	if ev := d.chat(ctx, "hello", nil); ev.Code != "non_chatgpt_auth_rejected" || ev.Text != "" {
		t.Fatalf("account guard: %+v", ev)
	}
}

func TestPrivateLoginAndRejection(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	d := daemon{}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("")
		p := f.expect("account/login/start")
		if string(p.Params) != `{"type":"chatgptDeviceCode"}` {
			t.Error("login did not use official device code")
		}
		if f.write.Encode(map[string]any{"id": "danger", "method": "item/commandExecution/requestApproval"}) != nil {
			t.Error("write fixture approval")
		}
		rejection := f.expect("")
		if string(rejection.ID) != `"danger"` || string(rejection.Result) != `{"decision":"decline"}` {
			t.Error("command approval was not declined")
		}
		f.reply(p, map[string]string{"type": "chatgptDeviceCode", "loginId": fixtureThread,
			"verificationUrl": deviceLoginURL, "userCode": "ABCD-1234"})
		f.notice("account/login/completed", map[string]any{"loginId": fixtureThread, "success": true})
		f.account("chatgpt")
	})
	var events []event
	d.emit = func(ev event) { events = append(events, ev) }
	ev := d.login(ctx)
	if ev.Code != "chatgpt_authenticated" || ev.Text != "" || len(events) != 3 ||
		events[0].State != "private" || events[0].Text != deviceLoginURL ||
		events[1].State != "private" || events[1].Text != "ABCD-1234" || events[2].Text != "" {
		t.Fatal("login control or secret handling differs from contract")
	}
}
