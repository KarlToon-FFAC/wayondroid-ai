package main

import (
	"encoding/json"
	"fmt"
	"os"
	"regexp"
)

var voiceReceiptID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,80}$`)

func publishVoiceReceipt(dir, id, status string) {
	if !voiceReceiptID.MatchString(id) {
		return
	}
	data, err := json.Marshal(struct {
		ID     string `json:"id"`
		Status string `json:"status"`
	}{id, status})
	if err != nil || writePrivateFile(dir, "voice-receipt.json", append(data, '\n')) != nil {
		fmt.Fprintln(os.Stderr, "agentosd: cannot publish voice command receipt")
	}
}
