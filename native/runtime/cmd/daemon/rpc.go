package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"strconv"
	"sync"
	"time"
)

type packet struct {
	ID     json.RawMessage `json:"id"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params"`
	Result json.RawMessage `json:"result"`
	Error  json.RawMessage `json:"error"`
}

type rpc struct {
	*child
	cancel   context.CancelFunc
	packets  chan packet
	readDone chan struct{}
	writeMu  sync.Mutex
	id       int
}

const rpcTimeout = 18 * time.Second

// A 6 MiB screenshot is 8 MiB of base64, and app-server may repeat it in a
// notification, so allow generous headroom. Longer lines are skipped, never fatal.
const maxServerLine = 24 << 20

// readBoundedLine returns one newline-terminated line. A line longer than max is
// consumed without being buffered and reported as (nil, true). ok=false means
// the stream ended or failed.
func readBoundedLine(r *bufio.Reader, max int) (line []byte, ok bool) {
	var buf []byte
	over := false
	for {
		chunk, err := r.ReadSlice('\n')
		if !over {
			if len(buf)+len(chunk) > max {
				over, buf = true, nil
			} else {
				buf = append(buf, chunk...)
			}
		}
		switch err {
		case nil:
			if over {
				return nil, true
			}
			return bytes.TrimRight(buf, "\r\n"), true
		case bufio.ErrBufferFull:
		case io.EOF:
			if over || len(buf) == 0 {
				return nil, false
			}
			return bytes.TrimRight(buf, "\r\n"), true // final unterminated line
		default:
			return nil, false
		}
	}
}

func newRPC(ctx context.Context, child *child) *rpc {
	ctx, cancel := context.WithCancel(ctx)
	r := &rpc{child: child, cancel: cancel, packets: make(chan packet, 64), readDone: make(chan struct{})}
	go r.read(ctx)
	return r
}

func (r *rpc) close() {
	r.cancel()
	r.stop()
}

func (r *rpc) read(ctx context.Context) {
	defer close(r.readDone)
	defer close(r.packets)
	reader := bufio.NewReaderSize(r.out, 64*1024)
	for {
		line, ok := readBoundedLine(reader, maxServerLine)
		if !ok {
			return
		}
		if line == nil {
			continue // oversized line discarded; the connection stays up
		}
		var p packet
		if json.Unmarshal(line, &p) != nil {
			return
		}
		if p.Method != "" && len(p.ID) != 0 {
			if !r.reject(p) {
				return
			}
			continue
		}
		if !p.relevant() {
			continue
		}
		select {
		case r.packets <- p:
		case <-ctx.Done():
			return
		}
	}
}

func (p packet) relevant() bool {
	switch p.Method {
	case "turn/started", "turn/completed", "item/agentMessage/delta", "item/completed",
		"thread/tokenUsage/updated", "account/login/completed":
		return true
	case "thread/realtime/started", "thread/realtime/outputAudio/delta", "thread/realtime/transcript/done",
		"thread/realtime/error", "thread/realtime/closed":
		return true
	default:
		return p.Method == "" && len(p.ID) > 0
	}
}

func (r *rpc) reject(p packet) bool {
	reply := map[string]any{"jsonrpc": "2.0", "id": p.ID}
	switch p.Method {
	case "item/commandExecution/requestApproval", "item/fileChange/requestApproval":
		reply["result"] = map[string]string{"decision": "decline"}
	case "mcpServer/elicitation/request":
		reply["result"] = map[string]string{"action": "decline"}
	default:
		reply["error"] = map[string]any{"code": -32601, "message": "Request unavailable in Native P0-A"}
	}
	return r.write(reply)
}

func (r *rpc) write(msg any) bool {
	r.writeMu.Lock()
	defer r.writeMu.Unlock()
	_ = r.in.SetWriteDeadline(time.Now().Add(2 * time.Second))
	return json.NewEncoder(r.in).Encode(msg) == nil
}

func (r *rpc) notify(method string, params any) bool {
	return r.write(map[string]any{"jsonrpc": "2.0", "method": method, "params": params})
}

func (r *rpc) send(method string, params any) (int, bool) {
	r.id++
	return r.id, r.write(map[string]any{"jsonrpc": "2.0", "id": r.id, "method": method, "params": params})
}

func (r *rpc) call(parent context.Context, method string, params, dest any, onPacket func(packet)) string {
	if parent.Err() != nil {
		return "rpc_cancelled"
	}
	id, ok := r.send(method, params)
	if !ok {
		return r.exitCode()
	}
	ctx, cancel := context.WithTimeout(parent, rpcTimeout)
	defer cancel()
	for {
		select {
		case <-ctx.Done():
			return "rpc_timeout"
		case p, ok := <-r.packets:
			if !ok {
				return r.exitCode()
			}
			if string(p.ID) == strconv.Itoa(id) {
				return decodeResult(p, dest)
			}
			if onPacket != nil {
				onPacket(p)
			}
		}
	}
}

func decodeResult(p packet, dest any) string {
	if len(p.Error) != 0 && !bytes.Equal(p.Error, []byte("null")) {
		return "rpc_rejected"
	}
	if len(p.Result) == 0 || bytes.Equal(p.Result, []byte("null")) {
		return "rpc_invalid_response"
	}
	if dest != nil && json.Unmarshal(p.Result, dest) != nil {
		return "rpc_invalid_response"
	}
	return ""
}

func (d *daemon) startServer(ctx context.Context) string {
	if d.server != nil {
		select {
		case <-d.server.done:
			d.closeServer()
		case <-d.server.readDone:
			d.closeServer()
		default:
			return ""
		}
	}
	if atomicWrite(d.codexHome, "config.toml", []byte(d.codexConfigText())) != nil {
		return "codex_config_write_failed"
	}
	c, err := d.spawn(d.codex, "app-server", "--strict-config", "--listen", "stdio://")
	if err != nil {
		return execError(err)
	}
	r := newRPC(ctx, c)
	var init struct {
		UserAgent string `json:"userAgent"`
		CodexHome string `json:"codexHome"`
	}
	initParams := map[string]any{"clientInfo": map[string]string{
		"name": "agentos_native", "title": "AgentOS Native", "version": "0.1.0",
	}}
	// thread/realtime/* is experimental and needs this capability, in both modes.
	initParams["capabilities"] = map[string]any{"experimentalApi": true}
	code := r.call(ctx, "initialize", initParams, &init, nil)
	if code != "" {
		r.close()
		return "app_server_init_" + code
	}
	if init.UserAgent == "" || init.CodexHome != d.codexHome {
		r.close()
		return "app_server_identity_mismatch"
	}
	if !r.notify("initialized", struct{}{}) {
		r.close()
		return "app_server_initialized_write_failed"
	}
	d.server = r
	return ""
}

func (d *daemon) closeServer() {
	if d.server != nil {
		d.server.close()
		d.server = nil
		d.thread = ""
	}
}
