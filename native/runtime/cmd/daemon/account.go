package main

import (
	"context"
	"encoding/json"
	"regexp"
	"strings"
	"time"
)

const deviceLoginURL = "https://auth.openai.com/codex/device"
const loginTimeout = 15 * time.Minute

var deviceCode = regexp.MustCompile(`^[A-Z0-9-]{4,16}$`)
var modelID = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,95}$`)

func (d *daemon) account(ctx context.Context) (string, bool) {
	var result struct {
		Account *struct {
			Type string `json:"type"`
		} `json:"account"`
		RequiresAuth *bool `json:"requiresOpenaiAuth"`
	}
	if code := d.server.call(ctx, "account/read", map[string]bool{"refreshToken": false}, &result, nil); code != "" {
		return "account_" + code, false
	}
	if result.RequiresAuth == nil {
		return "account_response_invalid", false
	}
	if result.Account == nil {
		return "login_required", false
	}
	if result.Account.Type != "chatgpt" {
		return "non_chatgpt_auth_rejected", false
	}
	return "chatgpt_authenticated", true
}

type loginCompleted struct {
	ID      string `json:"loginId"`
	Success bool   `json:"success"`
	Error   string `json:"error"`
}

func loginFailure(msg string) string {
	msg = strings.ToLower(msg)
	for _, tag := range []string{"401", "403", "404", "429", "500", "502", "503", "expired", "denied", "certificate", "timeout", "timed out", "dns", "connection", "token exchange", "sending request", "permission", "save", "persist"} {
		if strings.Contains(msg, tag) {
			return "device_login_" + strings.ReplaceAll(tag, " ", "_")
		}
	}
	return "device_login_unsuccessful"
}

func (d *daemon) login(ctx context.Context) event {
	const op = "login"
	if code, authenticated := d.account(ctx); authenticated {
		return success(op, code)
	} else if code != "login_required" {
		return failure(op, code)
	}
	var started struct {
		Type string `json:"type"`
		ID   string `json:"loginId"`
		URL  string `json:"verificationUrl"`
		Code string `json:"userCode"`
	}
	var complete loginCompleted
	observe := func(p packet) {
		if p.Method == "account/login/completed" {
			var notice loginCompleted
			if json.Unmarshal(p.Params, &notice) == nil {
				complete = notice
			}
		}
	}
	code := d.server.call(ctx, "account/login/start", map[string]string{"type": "chatgptDeviceCode"}, &started, observe)
	if code != "" {
		d.closeServer()
		return failure(op, "device_login_start_"+code)
	}
	if started.Type != "chatgptDeviceCode" || !threadID.MatchString(started.ID) ||
		started.URL != deviceLoginURL || !deviceCode.MatchString(started.Code) {
		d.closeServer()
		return failure(op, "device_login_response_invalid")
	}
	d.emit(event{Op: op, State: "private", Code: "device_login_url", Text: started.URL})
	d.emit(event{Op: op, State: "private", Code: "device_login_code", Text: started.Code})
	d.emit(event{Op: op, State: "info", Code: "login_pending"})
	wait, cancel := context.WithTimeout(ctx, loginTimeout)
	defer cancel()
	for complete.ID != started.ID {
		select {
		case <-wait.Done():
			if ctx.Err() == nil {
				_ = d.server.call(ctx, "account/login/cancel", map[string]string{"loginId": started.ID}, nil, nil)
			}
			d.closeServer()
			return failure(op, "device_login_timeout_or_stopped")
		case p, ok := <-d.server.packets:
			if !ok {
				return failure(op, d.server.exitCode())
			}
			observe(p)
		}
	}
	if !complete.Success {
		if _, ok := d.account(ctx); ok {
			return success(op, "chatgpt_authenticated")
		}
		return failure(op, loginFailure(complete.Error))
	}
	if code, authenticated := d.account(ctx); !authenticated {
		return failure(op, code)
	}
	return success(op, "chatgpt_authenticated")
}

func (d *daemon) models(ctx context.Context) event {
	const op = "models"
	var names []string
	included := make(map[string]bool)
	cursors := make(map[string]bool)
	params := map[string]any{"limit": 25, "includeHidden": false}
	for range 5 {
		var page struct {
			Data []struct {
				ID    string `json:"id"`
				Model string `json:"model"`
			} `json:"data"`
			Cursor string `json:"nextCursor"`
		}
		if code := d.server.call(ctx, "model/list", params, &page, nil); code != "" {
			return failure(op, "model_list_"+code)
		}
		for _, model := range page.Data {
			name := model.Model
			if name == "" {
				name = model.ID
			}
			if modelID.MatchString(name) && !included[name] {
				names = append(names, name)
				included[name] = true
			}
		}
		if page.Cursor == "" {
			if len(names) == 0 {
				return failure(op, "model_catalog_empty")
			}
			return event{Op: op, State: "ok", Code: "model_list_ok", Text: strings.Join(names, "\n")}
		}
		if cursors[page.Cursor] || len(page.Cursor) > 512 {
			break
		}
		cursors[page.Cursor] = true
		params["cursor"] = page.Cursor
	}
	return failure(op, "model_list_pagination_invalid")
}
