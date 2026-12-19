package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

const (
	weeklyQuotaFile     = "weekly.json"
	weeklyWindowMinutes = 7 * 24 * 60
	quotaRefreshDelay   = time.Minute
	quotaReadTimeout    = 12 * time.Second
)

type weeklyQuota struct {
	UsedPercent float64 `json:"usedPercent"`
	ResetsAt    int64   `json:"resetsAt"`
	UpdatedAt   int64   `json:"updatedAt"`
}

type rateLimitWindow struct {
	UsedPercent *float64 `json:"usedPercent"`
	Duration    int      `json:"windowDurationMins"`
	ResetsAt    int64    `json:"resetsAt"`
}

type rateLimitBucket struct {
	LimitID   string           `json:"limitId"`
	Primary   *rateLimitWindow `json:"primary"`
	Secondary *rateLimitWindow `json:"secondary"`
}

type quotaReply struct {
	Limits  rateLimitBucket            `json:"rateLimits"`
	Buckets map[string]rateLimitBucket `json:"rateLimitsByLimitId"`
}

func (reply quotaReply) weekly(now time.Time) *weeklyQuota {
	bucket, found := reply.Buckets["codex"]
	if !found {
		bucket = reply.Limits
		if bucket.LimitID != "" && bucket.LimitID != "codex" {
			return nil
		}
	}
	for _, window := range []*rateLimitWindow{bucket.Primary, bucket.Secondary} {
		if window != nil && window.Duration == weeklyWindowMinutes &&
			window.UsedPercent != nil && *window.UsedPercent >= 0 && window.ResetsAt > 0 {
			return &weeklyQuota{*window.UsedPercent, window.ResetsAt, now.Unix()}
		}
	}
	return nil
}

func fetchWeeklyQuota(ctx context.Context) (*weeklyQuota, error) {
	if err := checkTaskAuth(guestRoot + "/codex-home/auth.json"); err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, quotaReadTimeout)
	defer cancel()
	rpc, closeServer, err := startSteeringRPC()
	if err != nil {
		return nil, err
	}
	defer closeServer()
	return readWeeklyQuota(ctx, rpc)
}

func readWeeklyQuota(ctx context.Context, rpc steeringRPC) (*weeklyQuota, error) {
	params := map[string]any{
		"clientInfo": map[string]string{"name": "agentos_console", "title": "AgentOS Console", "version": "0.1.0"},
	}
	if err := rpc.request(1, "initialize", params); err != nil {
		return nil, err
	}
	var initialized struct{}
	if err := rpc.waitSetup(1, ctx.Done(), &initialized); err != nil {
		return nil, err
	}
	if err := rpc.send(modelRPCRequest{"2.0", 0, "initialized", struct{}{}}); err != nil {
		return nil, err
	}
	if err := rpc.request(2, "account/rateLimits/read", map[string]bool{"excludeResetCreditDetails": true}); err != nil {
		return nil, err
	}
	var reply quotaReply
	if err := rpc.waitSetup(2, ctx.Done(), &reply); err != nil {
		return nil, err
	}
	return reply.weekly(time.Now()), nil
}

type quotaResult struct {
	quota      *weeklyQuota
	err        error
	generation uint64
}

// The daemon's main loop owns the refresh state and publishes completed reads.
type quotaRefresh struct {
	dir        string
	replies    chan quotaResult
	signedIn   bool
	running    bool
	pending    bool
	next       time.Time
	generation uint64
}

func (refresh *quotaRefresh) account(state string) {
	if state != "signed_in" {
		refresh.signedIn = false
		refresh.pending = false
		refresh.next = time.Time{}
		refresh.generation++
		refresh.publish(nil)
		return
	}
	refresh.signedIn = true
	refresh.request(false)
}

func (refresh *quotaRefresh) request(explicit bool) {
	if !refresh.signedIn || (explicit && refresh.running) {
		return
	}
	refresh.pending = true
	if explicit {
		refresh.next = time.Time{}
	}
}

func (refresh *quotaRefresh) poll(ctx context.Context, now time.Time) {
	if !refresh.pending || refresh.running || now.Before(refresh.next) {
		return
	}
	refresh.running = true
	refresh.pending = false
	refresh.next = now.Add(quotaRefreshDelay)
	generation := refresh.generation
	go func() {
		quota, err := fetchWeeklyQuota(ctx)
		refresh.replies <- quotaResult{quota, err, generation}
	}()
}

func (refresh *quotaRefresh) complete(result quotaResult) {
	refresh.running = false
	if refresh.signedIn && result.generation == refresh.generation && result.err == nil {
		refresh.publish(result.quota)
	}
}

func (refresh *quotaRefresh) publish(quota *weeklyQuota) {
	if quota == nil {
		if err := os.Remove(filepath.Join(refresh.dir, weeklyQuotaFile)); err != nil && !os.IsNotExist(err) {
			fmt.Fprintln(os.Stderr, "agentosd: cannot clear weekly quota")
		}
		return
	}
	data, err := json.Marshal(quota)
	if err == nil {
		err = writePrivateFile(refresh.dir, weeklyQuotaFile, append(data, '\n'))
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "agentosd: cannot publish weekly quota")
	}
}
