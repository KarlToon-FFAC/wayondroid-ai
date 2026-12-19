package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
)

func (g guest) endVoice(ctx context.Context) (content, error) {
	if err := g.check(ctx); err != nil {
		return content{}, err
	}
	if g.a11yDirectory == "" {
		return content{}, fmt.Errorf("guest console missing")
	}
	if directory, err := os.Lstat(g.a11yDirectory); err != nil || !directory.IsDir() {
		return content{}, fmt.Errorf("guest console directory is required")
	}
	id, err := requestID()
	if err != nil {
		return content{}, err
	}
	if err = ctx.Err(); err != nil {
		return content{}, err
	}
	if err = writeConsoleRequest(filepath.Join(g.a11yDirectory, "voice.end"), id+"\n"); err != nil {
		return content{}, err
	}
	return content{Type: "text", Text: "The current voice session was asked to end."}, nil
}
