package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRecentModelCatalog(t *testing.T) {
	dir := t.TempDir()
	now := time.Now().Truncate(time.Second)
	path := filepath.Join(dir, modelStateFile)
	if recentModelCatalog(dir, now) {
		t.Fatal("missing catalog was considered fresh")
	}
	if err := os.WriteFile(path, []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, now, now.Add(-time.Minute)); err != nil {
		t.Fatal(err)
	}
	if !recentModelCatalog(dir, now) {
		t.Fatal("recent catalog was considered stale")
	}
	if recentModelCatalog(dir, now.Add(modelCatalogMaxAge)) {
		t.Fatal("expired catalog was considered fresh")
	}
}

func TestModelCatalogRPCAndSelection(t *testing.T) {
	replies := strings.NewReader(`{"jsonrpc":"2.0","id":1,"result":{"userAgent":"fixture"}}
{"jsonrpc":"2.0","method":"account/updated","params":{}}
{"jsonrpc":"2.0","id":2,"result":{"data":[{"id":"default-ui","model":"account-default","displayName":"Default","isDefault":true,"defaultReasoningEffort":"medium","supportedReasoningEfforts":[{"reasoningEffort":"medium","description":"Standard"},{"reasoningEffort":"high","description":"Deep"}]}],"nextCursor":"page-2"}}
{"jsonrpc":"2.0","id":3,"result":{"data":[{"id":"preferred-ui","model":"provider/preferred","displayName":"Preferred","description":"Fast model","isDefault":false,"defaultReasoningEffort":"low","supportedReasoningEfforts":[{"reasoningEffort":"low","description":"Fast"},{"reasoningEffort":"high","description":"Deep"}]},{"id":"hidden","model":"hidden","displayName":"Hidden","hidden":true}],"nextCursor":null}}
`)
	var requests bytes.Buffer
	models, err := listCodexModels(&requests, replies)
	if err != nil {
		t.Fatal(err)
	}
	for _, part := range []string{`"method":"initialize"`, `"method":"initialized"`, `"method":"model/list"`, `"includeHidden":false`, `"cursor":"page-2"`} {
		if !strings.Contains(requests.String(), part) {
			t.Fatalf("model request missing %s", part)
		}
	}
	state := modelState{Selected: automaticModel}
	if err := state.replaceCatalog(models); err != nil {
		t.Fatal(err)
	}
	if len(state.Models) != 2 || state.forTask("") != "" || state.forTask("resumed") != "account-default" {
		t.Fatalf("unexpected automatic behavior or visible catalog: %#v", state)
	}
	if state.effortForTask() != "medium" {
		t.Fatal("auto did not select the default effort")
	}
	if err := state.selectEffort("made-up"); err == nil {
		t.Fatal("unsupported effort was accepted")
	}
	if err := state.selectEffort("high"); err != nil {
		t.Fatal(err)
	}
	if err := state.selectModel("arbitrary"); err == nil || state.Selected != automaticModel {
		t.Fatal("unlisted model ID was accepted")
	}
	if err := state.selectModel("preferred-ui"); err != nil || state.forTask("") != "provider/preferred" {
		t.Fatalf("could not select valid catalog model: %v", err)
	}
	dir := t.TempDir()
	if err := state.save(dir); err != nil {
		t.Fatal(err)
	}
	reloaded := loadModels(dir)
	if reloaded.Selected != "preferred-ui" || reloaded.forTask("resumed") != "provider/preferred" ||
		reloaded.SelectedEffort != "high" || reloaded.effortForTask() != "high" {
		t.Fatalf("model selection was not persisted: %#v", reloaded)
	}
	if err := reloaded.selectEffort("low"); err != nil {
		t.Fatal(err)
	}
	if err := reloaded.selectModel(automaticModel); err != nil || reloaded.forTask("resumed") != "account-default" {
		t.Fatalf("automatic resume did not reset to the default: %v", err)
	}
	if reloaded.SelectedEffort != automaticEffort || reloaded.effortForTask() != "medium" {
		t.Fatal("unsupported effort was not reset to the new model's default")
	}
	if err := reloaded.replaceCatalog(nil); err == nil || len(reloaded.Models) != 2 {
		t.Fatal("invalid refresh replaced the last valid catalog")
	}
	if err := reloaded.publish(dir); err != nil {
		t.Fatal(err)
	}
	public, err := os.ReadFile(filepath.Join(dir, "models.json"))
	if err != nil {
		t.Fatal(err)
	}
	if !json.Valid(public) || strings.Contains(string(public), "provider/preferred") ||
		!strings.Contains(string(public), `"selected":"auto"`) || !strings.Contains(string(public), `"selectedEffort":"auto"`) ||
		!strings.Contains(string(public), `"defaultReasoningEffort":"medium"`) || !strings.Contains(string(public), `"supportedReasoningEfforts"`) {
		t.Fatalf("unexpected picker data: %s", public)
	}
}

func TestModelsRequests(t *testing.T) {
	dir := t.TempDir()
	for _, request := range []struct {
		payload, method, selection string
	}{{"model\nauto\n", "model", "auto"}, {"model\nmodel-id", "model", "model-id"}, {"models\n", "models", ""},
		{"effort\nhigh\n", "effort", "high"}, {"effort\nauto\n", "effort", "auto"}} {
		if err := os.WriteFile(filepath.Join(dir, "request"), []byte(request.payload), 0600); err != nil {
			t.Fatal(err)
		}
		method, selection, _, err := takeRequest(dir)
		if err != nil || method != request.method || selection != request.selection {
			t.Fatalf("request %q parsed as %q %q %v", request.payload, method, selection, err)
		}
	}
}
