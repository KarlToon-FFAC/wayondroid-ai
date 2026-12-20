package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"os"
	"time"
)

func (d *daemon) network(ctx context.Context) event {
	dnsCtx, cancelDNS := context.WithTimeout(ctx, 4*time.Second)
	defer cancelDNS()
	addresses, err := net.DefaultResolver.LookupIPAddr(dnsCtx, "auth.openai.com")
	dnsCode := "dns_direct_ok"
	if err != nil || len(addresses) == 0 {
		dnsCode = "dns_direct_unavailable"
	}
	d.emit(event{Op: "network", State: "info", Code: dnsCode})

	transport := &http.Transport{TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}}
	defer transport.CloseIdleConnections()
	if d.proxy != nil {
		transport.Proxy = http.ProxyURL(d.proxy)
	}
	if caFile := os.Getenv("SSL_CERT_FILE"); caFile != "" {
		pem, err := os.ReadFile(caFile)
		roots := x509.NewCertPool()
		if err != nil || !roots.AppendCertsFromPEM(pem) {
			return failure("network", "https_ca_unavailable")
		}
		transport.TLSClientConfig.RootCAs = roots
	}
	client := &http.Client{
		Transport: transport,
		Timeout:   14 * time.Second,
		CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	for _, target := range []struct{ url, code string }{
		{deviceLoginURL, "https_auth"},
		{"https://chatgpt.com/", "https_chatgpt"},
	} {
		req, err := http.NewRequestWithContext(ctx, http.MethodHead, target.url, nil)
		if err != nil {
			return failure("network", target.code+"_failed")
		}
		response, err := client.Do(req)
		if err != nil {
			var timeout net.Error
			var cert *tls.CertificateVerificationError
			switch {
			case errors.As(err, &cert):
				return failure("network", target.code+"_certificate_failed")
			case errors.As(err, &timeout) && timeout.Timeout():
				return failure("network", target.code+"_timeout")
			default:
				return failure("network", target.code+"_connect_failed")
			}
		}
		response.Body.Close()
		d.emit(event{Op: "network", State: "info", Code: target.code + "_tls_ok"})
	}
	return success("network", "https_verified")
}

type mcpToolResult struct {
	IsError bool `json:"isError"`
	Content []struct {
		Type string `json:"type"`
		Text string `json:"text"`
	} `json:"content"`
}

func (r mcpToolResult) ready() bool {
	if r.IsError {
		return false
	}
	for _, item := range r.Content {
		if item.Type == "text" && item.Text == "Native P0-A ready" {
			return true
		}
	}
	return false
}

func (d *daemon) directMCP(ctx context.Context) event {
	var mcpArgs []string
	if d.guide {
		mcpArgs = []string{"--guide"}
	}
	c, err := d.spawn(d.mcp, mcpArgs...)
	if err != nil {
		return failure("mcp", execError(err))
	}
	r := newRPC(ctx, c)
	defer r.close()
	const version = "2025-03-26"
	var init struct {
		Version      string                     `json:"protocolVersion"`
		Capabilities map[string]json.RawMessage `json:"capabilities"`
	}
	code := r.call(ctx, "initialize", map[string]any{
		"protocolVersion": version, "capabilities": struct{}{},
		"clientInfo": map[string]string{"name": "agentos-native-probe", "version": "0.1.0"},
	}, &init, nil)
	if code != "" {
		return failure("mcp", "mcp_initialize_"+code)
	}
	if init.Version != version || len(init.Capabilities["tools"]) == 0 || !r.notify("notifications/initialized", struct{}{}) {
		return failure("mcp", "mcp_handshake_invalid")
	}
	d.emit(event{Op: "mcp", State: "info", Code: "mcp_initialized"})
	var list struct {
		Tools []struct {
			Name string `json:"name"`
		} `json:"tools"`
		NextCursor string `json:"nextCursor"`
	}
	if code := r.call(ctx, "tools/list", struct{}{}, &list, nil); code != "" {
		return failure("mcp", "mcp_list_"+code)
	}
	var names []string
	for _, tool := range list.Tools {
		names = append(names, tool.Name)
	}
	if !d.exactTools(names) || list.NextCursor != "" {
		return failure("mcp", "mcp_tools_unexpected")
	}
	d.emit(event{Op: "mcp", State: "info", Code: "mcp_tools_list_ok"})
	var result mcpToolResult
	if code := r.call(ctx, "tools/call", map[string]any{"name": mcpTool, "arguments": struct{}{}}, &result, nil); code != "" {
		return failure("mcp", "mcp_call_"+code)
	}
	if !result.ready() {
		return failure("mcp", "mcp_tool_result_invalid")
	}
	return success("mcp", "mcp_native_status_ok")
}

func (d *daemon) registry(ctx context.Context) event {
	var listed struct {
		Data []struct {
			Name  string `json:"name"`
			Tools map[string]struct {
				Name string `json:"name"`
			} `json:"tools"`
			ToolsError *string `json:"toolsError"`
		} `json:"data"`
		NextCursor string `json:"nextCursor"`
	}
	code := d.server.call(ctx, "mcpServerStatus/list",
		map[string]any{"detail": "toolsAndAuthOnly", "limit": 10}, &listed, nil)
	if code != "" {
		return failure("registry", "codex_mcp_registry_"+code)
	}
	if len(listed.Data) != 1 || listed.NextCursor != "" || listed.Data[0].Name != mcpName {
		return failure("registry", "codex_mcp_servers_unexpected")
	}
	server := listed.Data[0]
	if len(server.Tools) != d.toolCount() || server.ToolsError != nil || server.Tools[mcpTool].Name != mcpTool || !d.knownTools(server.Tools) {
		return failure("registry", "codex_mcp_tools_unexpected")
	}
	d.emit(event{Op: "registry", State: "info", Code: "codex_mcp_registered"})
	thread, code := d.requestThread(ctx, "", true)
	if code != "" {
		return failure("registry", code)
	}
	var result mcpToolResult
	code = d.server.call(ctx, "mcpServer/tool/call", map[string]any{
		"threadId": thread, "server": mcpName, "tool": mcpTool, "arguments": struct{}{},
	}, &result, nil)
	cleanup := d.server.call(ctx, "thread/unsubscribe", map[string]string{"threadId": thread}, nil, nil)
	if cleanup != "" {
		d.closeServer()
	}
	if code != "" {
		return failure("registry", "codex_mcp_call_"+code)
	}
	if !result.ready() {
		return failure("registry", "codex_mcp_tool_result_invalid")
	}
	return success("registry", "codex_mcp_native_status_ok")
}

func (d *daemon) wantedTools() []string {
	if d.guide {
		return guideTools
	}
	return []string{mcpTool}
}

func (d *daemon) toolCount() int { return len(d.wantedTools()) }

// exactTools requires the advertised set to equal the allowed set, no more, no less.
func (d *daemon) exactTools(names []string) bool {
	if len(names) != d.toolCount() {
		return false
	}
	seen := map[string]bool{}
	for _, n := range names {
		seen[n] = true
	}
	for _, want := range d.wantedTools() {
		if !seen[want] {
			return false
		}
	}
	return len(seen) == len(names)
}

func (d *daemon) knownTools(tools map[string]struct {
	Name string `json:"name"`
}) bool {
	for _, want := range d.wantedTools() {
		if tools[want].Name != want {
			return false
		}
	}
	return true
}
