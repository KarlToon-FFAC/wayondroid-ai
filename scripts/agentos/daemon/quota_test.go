package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestWeeklyQuotaWindows(t *testing.T) {
	now := time.Unix(1797557632, 0)
	tests := []struct {
		name  string
		reply string
		want  float64
	}{
		{
			name:  "weekly primary",
			reply: `{"rateLimits":{"primary":{"usedPercent":16,"windowDurationMins":10080,"resetsAt":1798162432},"secondary":null}}`,
			want:  16,
		},
		{
			name:  "weekly secondary",
			reply: `{"rateLimits":{"primary":{"usedPercent":99,"windowDurationMins":300,"resetsAt":1797560000},"secondary":{"usedPercent":0,"windowDurationMins":10080,"resetsAt":1798162432}}}`,
			want:  0,
		},
		{
			name:  "codex bucket preferred",
			reply: `{"rateLimits":{"primary":{"usedPercent":99,"windowDurationMins":10080,"resetsAt":1798162432}},"rateLimitsByLimitId":{"codex":{"primary":{"usedPercent":4.5,"windowDurationMins":10080,"resetsAt":1798162432}}}}`,
			want:  4.5,
		},
		{
			name:  "five-hour window has no weekly quota",
			reply: `{"rateLimits":{"primary":{"usedPercent":16,"windowDurationMins":300,"resetsAt":1797560000}}}`,
			want:  -1,
		},
		{
			name:  "weekly window needs percentage",
			reply: `{"rateLimits":{"primary":{"windowDurationMins":10080,"resetsAt":1798162432}}}`,
			want:  -1,
		},
		{
			name:  "weekly window needs reset timestamp",
			reply: `{"rateLimits":{"primary":{"usedPercent":16,"windowDurationMins":10080,"resetsAt":null}}}`,
			want:  -1,
		},
		{
			name:  "model-specific limits excluded",
			reply: `{"rateLimits":{"limitId":"another_bucket","primary":{"usedPercent":16,"windowDurationMins":10080,"resetsAt":1798162432}}}`,
			want:  -1,
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			var reply quotaReply
			if err := json.Unmarshal([]byte(tt.reply), &reply); err != nil {
				t.Fatal(err)
			}
			got := reply.weekly(now)
			if tt.want < 0 {
				if got != nil {
					t.Fatalf("unexpected weekly quota %+v", got)
				}
				return
			}
			want := weeklyQuota{tt.want, 1798162432, now.Unix()}
			if got == nil || *got != want {
				t.Fatalf("weekly quota %+v, want %+v", got, want)
			}
		})
	}
}

func TestReadWeeklyQuotaRPC(t *testing.T) {
	packets := make(chan steeringPacket, 2)
	packets <- steeringPacket{ID: json.RawMessage(`1`), Result: json.RawMessage(`{}`)}
	packets <- steeringPacket{
		ID:     json.RawMessage(`2`),
		Result: json.RawMessage(`{"rateLimits":{"primary":{"usedPercent":16,"windowDurationMins":10080,"resetsAt":1798162432}}}`),
	}
	close(packets)
	var requests bytes.Buffer
	quota, err := readWeeklyQuota(context.Background(), steeringRPC{in: &requests, packets: packets})
	if err != nil || quota == nil || quota.UsedPercent != 16 {
		t.Fatalf("read weekly quota = %+v, %v", quota, err)
	}
	for _, part := range []string{`"method":"initialize"`, `"method":"initialized"`, `"method":"account/rateLimits/read"`, `"excludeResetCreditDetails":true`} {
		if !strings.Contains(requests.String(), part) {
			t.Fatalf("rate-limit request missing %s: %s", part, &requests)
		}
	}
}

func TestQuotaClearsOnSignOutAndIgnoresStaleReply(t *testing.T) {
	refresh := quotaRefresh{dir: t.TempDir()}
	path := filepath.Join(refresh.dir, weeklyQuotaFile)
	refresh.account("signed_in")
	result := quotaResult{quota: &weeklyQuota{16, 1798162432, 1797557632}}
	refresh.complete(result)
	if _, err := os.Stat(path); err != nil {
		t.Fatal(err)
	}
	refresh.complete(quotaResult{err: errors.New("temporary connection issue")})
	if _, err := os.Stat(path); err != nil {
		t.Fatalf("cached quota lost on transient failure: %v", err)
	}
	refresh.account("signed_out")
	refresh.account("signed_in")
	refresh.complete(result)
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("stale quota visible after account change: %v", err)
	}
}
