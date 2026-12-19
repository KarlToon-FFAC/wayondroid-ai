package main

import (
	"context"
	"encoding/json"
	"sync"
)

type queuedRequest struct {
	ctx    context.Context
	data   []byte
	id     string
	cancel context.CancelFunc
}

type pendingRequests struct {
	mu    sync.Mutex
	calls map[string]*queuedRequest
}

func newPendingRequests() *pendingRequests {
	return &pendingRequests{calls: make(map[string]*queuedRequest)}
}

func (p *pendingRequests) queue(ctx context.Context, data []byte) (*queuedRequest, bool) {
	var req request
	_ = json.Unmarshal(data, &req)
	if req.JSONRPC == "2.0" && len(req.ID) == 0 && req.Method == "notifications/cancelled" {
		var params struct {
			RequestID json.RawMessage `json:"requestId"`
		}
		if json.Unmarshal(req.Params, &params) == nil {
			p.mu.Lock()
			call := p.calls[requestKey(params.RequestID)]
			p.mu.Unlock()
			if call != nil {
				call.cancel()
			}
		}
		return nil, true
	}
	ctx, cancel := context.WithCancel(ctx)
	call := &queuedRequest{ctx: ctx, data: data, id: requestKey(req.ID), cancel: cancel}
	if call.id != "" {
		p.mu.Lock()
		p.calls[call.id] = call
		p.mu.Unlock()
	}
	return call, false
}

func (p *pendingRequests) finish(call *queuedRequest) {
	call.cancel()
	p.mu.Lock()
	if p.calls[call.id] == call {
		delete(p.calls, call.id)
	}
	p.mu.Unlock()
}

func requestKey(id json.RawMessage) string {
	if len(id) == 0 {
		return ""
	}
	if id[0] == '"' {
		var value string
		if json.Unmarshal(id, &value) == nil {
			return "string:" + value
		}
	}
	if id[0] == '-' || (id[0] >= '0' && id[0] <= '9') {
		return "number:" + string(id)
	}
	return ""
}
