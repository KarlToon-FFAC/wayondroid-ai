package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"
)

const (
	guestRoot  = "/data/local/tmp/agentos"
	consoleDir = "/data/data/ai.agentos.console/files"
	maxRequest = 32 * 1024
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	if err := run(ctx); err != nil {
		fmt.Fprintln(os.Stderr, "agentosd:", err)
		os.Exit(1)
	}
}

func run(ctx context.Context) error {
	if err := checkGuest(ctx); err != nil {
		return err
	}
	lock, err := os.OpenFile(guestRoot+"/.daemon.lock", os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return fmt.Errorf("acquire daemon lock: %w", err)
	}
	if err := refreshGuestInstructions(filepath.Join(guestRoot,"codex-home")); err != nil {
		fmt.Fprintln(os.Stderr,"agentosd: cannot refresh managed system input instructions")
	}

	var active *codexJob
	var accountCheck *codexJob
	var discardAccountCheck bool
	var ready bool
	var chat *transcript
	var refreshAccount bool
	var deferredSteers []steeringInput
	failDeferredSteers := func() {
		for _, input := range deferredSteers {
			publishVoiceReceipt(consoleDir, input.receipt, "failed")
		}
		deferredSteers = nil
	}
	models := loadModels(guestRoot)
	quota := quotaRefresh{dir: consoleDir, replies: make(chan quotaResult, 1)}
	history := newSessionHistory(guestRoot)
	type historyResult struct {
		imports  map[string]indexedSession
		archives map[string]sessionInfo
		finished bool
	}
	historyReplies := make(chan historyResult, 2)
	refreshingHistory := false
	refreshHistory := func() {
		if refreshingHistory {
			return
		}
		refreshingHistory = true
		go func() {
			historyReplies <- historyResult{archives: history.readArchives()}
			historyReplies <- historyResult{imports: history.scanRollouts(ctx), finished: true}
		}()
	}
	publishHistory := func() {
		if err := history.publish(chat); err != nil {
			fmt.Fprintln(os.Stderr, "agentosd: cannot publish saved conversations")
		}
	}
	modelReplies := make(chan modelRefresh, 1)
	refreshingModels := false
	refreshModels := func() {
		if refreshingModels {
			return
		}
		refreshingModels = true
		go func() {
			models, err := refreshCodexModels(ctx)
			modelReplies <- modelRefresh{models: models, err: err}
		}()
	}
	updateAccount := func(job *codexJob, err error, automatic bool) {
		account := job.accountStatus(err)
		publishAccount(account)
		quota.account(account)
		if account == "signed_in" &&
			(!automatic || len(models.Models) == 0 || len(models.currentModel().ServiceTiers) == 0 || !recentModelCatalog(guestRoot, time.Now())) {
			refreshModels()
		}
	}
	var refreshStartupHistory bool
	var maintenanceAt time.Time
	ticker := time.NewTicker(250 * time.Millisecond)
	defer ticker.Stop()
	voiceWake := make(chan struct{}, 1)
	var watcher *os.File
	defer func() {
		if watcher != nil {
			watcher.Close()
		}
	}()
	dispatchVoice := func() {
		if id := readRTID(consoleDir + "/rt.start"); id != "" && (active == nil || active.cancelRealtime == nil) {
			if active != nil || len(deferredSteers) > 0 {
				finishRT(id, rtBusy)
			} else {
				active = startRT(ctx, id, chat, models)
				publish("RUNNING realtime", "")
			}
		}
	}
	for {
		var done <-chan error
		if active != nil {
			done = active.done
		}
		var accountDone <-chan error
		if accountCheck != nil {
			accountDone = accountCheck.done
		}
		select {
		case <-ctx.Done():
			failDeferredSteers()
			if active != nil {
				publish("STOPPED", "")
				_ = active.stop()
				err := <-active.done
				if active.events != nil {
					active.events.finish(true, err)
					_ = history.save(chat)
				}
			}
			if refreshingModels {
				<-modelReplies
			}
			if quota.running {
				<-quota.replies
			}
			if accountCheck != nil {
				_ = accountCheck.stop()
				<-accountCheck.done
			}
			return nil
		case err := <-accountDone:
			if ready && !discardAccountCheck {
				updateAccount(accountCheck, err, true)
			}
			accountCheck = nil
			discardAccountCheck = false
		case result := <-quota.replies:
			quota.complete(result)
		case result := <-historyReplies:
			if result.finished {
				refreshingHistory = false
				history.imports = result.imports
			}
			for id, saved := range result.archives {
				if current, exists := history.archives[id]; !exists || saved.UpdatedAt > current.UpdatedAt {
					history.archives[id] = saved
				}
			}
			if ready {
				publishHistory()
			}
		case result := <-modelReplies:
			refreshingModels = false
			updated := models
			if result.err == nil && updated.replaceCatalog(result.models) == nil {
				if err := updated.save(guestRoot); err == nil {
					models = updated
					if ready && models.publish(consoleDir) != nil {
						fmt.Fprintln(os.Stderr, "agentosd: cannot publish the model catalog")
					}
				} else {
					fmt.Fprintln(os.Stderr, "agentosd: cannot save the model catalog")
				}
			}
		case err := <-done:
			if active.cancelRealtime != nil {
				active.cancelRealtime()
				_ = history.save(chat)
				publishHistory()
			}
			if errors.Is(err, errSteeringStopped) {
				active.stopping = true
			}
			if active.events != nil {
				active.events.finish(active.stopping, err)
				if saveErr := history.save(chat); saveErr != nil {
					fmt.Fprintln(os.Stderr, "agentosd: cannot save the current conversation")
				}
				if ready {
					publishHistory()
				}
			}
			state, detail := active.completion(err)
			switch active.name {
			case "status":
				updateAccount(active, err, false)
			case "login":
				refreshAccount = true
			case "task", "realtime":
				quota.request(false)
			}
			publish(state, detail)
			active = nil
		case <-voiceWake:
			if ready && regularDirectory(consoleDir) {
				dispatchVoice()
			}
		case now := <-ticker.C:
			if !regularDirectory(consoleDir) {
				if watcher != nil {
					watcher.Close()
					watcher = nil
				}
				ready = false
				discardAccountCheck = accountCheck != nil
				if active != nil && !active.stopping && active.stop() == nil {
					active.stopping = true
				}
				continue
			}
			if !ready {
				// Never resume microphone streaming across a daemon restart.
				if id := readRTID(consoleDir + "/rt.start"); id != "" {
					finishRT(id, rtDaemonRestarted)
				} else if id := realtimeID(consoleDir); id != "" {
					finishRT(id, rtDaemonRestarted)
				} else {
					for _, file := range []string{"rt.pcm", "rt.out", "rt.status", "rt.stop", "rt.audio", "rt.caption", "rt.interrupt"} {
						os.Remove(consoleDir + "/" + file)
					}
				}
				var err error
				chat, err = loadTranscript(consoleDir)
				if err != nil {
					fmt.Fprintln(os.Stderr, "agentosd: cannot load the prior chat transcript")
					chat = &transcript{dir: consoleDir}
				}
				publishAccount("unknown")
				quota.account("unknown")
				publishHistory()
				if err := initializeContextUsage(consoleDir); err != nil {
					fmt.Fprintln(os.Stderr, "agentosd: cannot initialize context usage")
				}
				if err := models.publish(consoleDir); err != nil {
					fmt.Fprintln(os.Stderr, "agentosd: cannot publish the model catalog")
				}
				if err := writeResponse(consoleDir, "READY", "Guest Codex is available."); err != nil {
					continue
				}
				refreshAccount = true
				refreshStartupHistory = true
				maintenanceAt = now.Add(500 * time.Millisecond)
				ready = true
				watcher, _ = watchVoiceStart(consoleDir, voiceWake)
			}
			dispatchVoice()
			if active != nil && !active.stopping && active.name == "login" {
				if detail := active.output.text(); detail != active.lastOutput {
					active.lastOutput = detail
					publish("RUNNING login", detail)
				}
			}
			name, prompt, receipt, err := takeRequest(consoleDir)
			if err == nil && active == nil && len(deferredSteers) > 0 {
				switch name {
				case "task", "steer":
					deferredSteers = append(deferredSteers, steeringInput{Type: "text", Text: prompt, receipt: receipt})
					fallthrough
				case "":
					name, prompt, receipt = "task", deferredSteers[0].Text, deferredSteers[0].receipt
					deferredSteers = deferredSteers[1:]
				}
			}
			if name == "steer" && active == nil {
				name = "task"
			}
			switch {
			case err != nil:
				publishVoiceReceipt(consoleDir, receipt, "failed")
				publish("ERROR", err.Error())
			case name == "":
				if !now.Before(maintenanceAt) {
					if refreshAccount && accountCheck == nil &&
						(active == nil || (active.name != "login" && active.name != "status")) {
						refreshAccount = false
						job, err := startCodex("status", "", "", chat, models)
						if err != nil {
							publishAccount("unknown")
							quota.account("unknown")
						} else {
							accountCheck = job
						}
					}
					if refreshStartupHistory {
						refreshStartupHistory = false
						refreshHistory()
					}
				}
				quota.poll(ctx, now)
				continue
			case name == "models":
				refreshModels()
				if active == nil {
					publish("DONE models", "正在刷新模型列表。")
				}
			case name == "quota":
				quota.request(true)
				quota.poll(ctx, now)
				if active == nil {
					publish("DONE quota", "")
				}
			case name == "sessions":
				refreshStartupHistory = false
				refreshHistory()
				if active == nil {
					publish("DONE sessions", "正在刷新会话记录。")
				}
			case name == "stop":
				failDeferredSteers()
				if active == nil {
					publish("STOPPED", "No Codex operation is running.")
				} else if err := active.stop(); err != nil {
					publish("ERROR", "Could not stop Codex: "+err.Error())
				} else {
					active.stopping = true
					publish("STOPPING", "")
				}
			case name == "steer" && active != nil && active.steering != nil && !active.stopping:
				input := steeringInput{Type: "text", Text: prompt, receipt: receipt}
				accepted, err := active.steering.enqueue(input)
				if err != nil {
					publishVoiceReceipt(consoleDir, receipt, "failed")
					_ = chat.publish(chatRecord{Role: "error", Text: err.Error(), Status: "failed"})
				} else if !accepted {
					if len(deferredSteers) < steeringQueueSize {
						deferredSteers = append(deferredSteers, input)
					} else {
						publishVoiceReceipt(consoleDir, receipt, "failed")
						_ = chat.publish(chatRecord{Role: "error", Text: "有多条调整正在等待发送，请稍后再试。", Status: "failed"})
					}
				}
				publish("RUNNING task", "")
			case active != nil:
				publishVoiceReceipt(consoleDir, receipt, "failed")
				if name == "status" && accountCheck == nil {
					refreshAccount = true
				}
				state := "RUNNING " + active.name
				if active.stopping {
					state = "STOPPING"
				}
				publish(state, active.detail("Wait for the current operation or select Stop."))
			case name == "status" && accountCheck != nil && !discardAccountCheck:
				active, accountCheck = accountCheck, nil
				refreshAccount = false
				publish("RUNNING status", "Checking Codex.")
			case name == "model" || name == "effort" || name == "speed":
				updated := models
				var selectionErr error
				if name == "model" {
					selectionErr = updated.selectModel(prompt)
				} else if name == "speed" {
					selectionErr = updated.selectSpeed(prompt)
				} else {
					selectionErr = updated.selectEffort(prompt)
				}
				if selectionErr != nil {
					publish("ERROR", selectionErr.Error())
				} else if err := updated.save(guestRoot); err != nil {
					publish("ERROR", "无法保存模型设置，请重试。")
				} else {
					changed := updated.Selected != models.Selected
					models = updated
					if err := models.publish(consoleDir); err != nil {
						publish("ERROR", "无法显示模型设置，请刷新模型列表。")
					} else {
						if changed && clearContextOnModelChange(consoleDir, models.forTask("resume")) != nil {
							fmt.Fprintln(os.Stderr, "agentosd: cannot clear the prior model's context usage")
						}
						publish("DONE "+name, "")
					}
				}
			case name == "newchat":
				failDeferredSteers()
				if err := history.save(chat); err != nil {
					publish("ERROR", "无法保存当前对话，请重试。")
				} else if err := chat.reset(); err != nil {
					publish("ERROR", "无法创建新对话，请重试。")
				} else {
					publishHistory()
					publish("DONE newchat", "")
				}
			case name == "session":
				if err := history.open(chat, prompt); err != nil {
					publish("ERROR", "无法打开该对话，请刷新会话记录后重试。")
				} else {
					failDeferredSteers()
					publishHistory()
					publish("DONE session", "")
				}
			default:
				if err := checkGuest(ctx); err != nil {
					publishVoiceReceipt(consoleDir, receipt, "failed")
					publish("ERROR", "Guest verification failed.")
					return err
				}
				if name == "task" {
					owner := conversationOwner(guestRoot + "/codex-home/auth.json")
					if err := chat.bindOwner(owner); err != nil {
						publishVoiceReceipt(consoleDir, receipt, "failed")
						publish("ERROR", "当前对话属于其他 Codex 账号，请新建对话。")
						continue
					}
					if err := chat.publish(chatRecord{Role: "user", Text: prompt}); err != nil {
						publishVoiceReceipt(consoleDir, receipt, "failed")
						publish("ERROR", "无法保存消息，请重试。")
						continue
					}
				}
				active, err = startCodex(name, prompt, receipt, chat, models)
				if err != nil {
					publishVoiceReceipt(consoleDir, receipt, "failed")
					publish("ERROR", err.Error())
					if name == "task" {
						_ = chat.publish(chatRecord{Role: "error", Text: err.Error(), Status: "failed"})
					}
				} else {
					if active.name == "login" {
						discardAccountCheck = accountCheck != nil
						quota.account("unknown")
					}
					publish("RUNNING "+active.name, "Starting Codex.")
				}
			}
		}
	}
}

func publishAccount(state string) {
	if err := writePrivateFile(consoleDir, "account", []byte(state+"\n")); err != nil {
		fmt.Fprintln(os.Stderr, "agentosd: cannot update account status")
	}
}

func publish(state, detail string) {
	if err := writeResponse(consoleDir, state, detail); err != nil {
		fmt.Fprintln(os.Stderr, "agentosd: cannot write console response:", err)
	}
}

func regularDirectory(path string) bool {
	info, err := os.Lstat(path)
	return err == nil && info.IsDir()
}

func takeRequest(dir string) (string, string, string, error) {
	path := filepath.Join(dir, "request")
	claim := filepath.Join(dir, ".request-processing")
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return "", "", "", nil
	}
	if err != nil {
		return "", "", "", fmt.Errorf("read console request: %w", err)
	}
	if !info.Mode().IsRegular() {
		_ = os.Remove(path)
		return "", "", "", fmt.Errorf("console request must be a regular file")
	}
	if err := os.Rename(path, claim); err != nil {
		return "", "", "", fmt.Errorf("claim console request: %w", err)
	}
	defer os.Remove(claim)
	file, err := os.OpenFile(claim, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return "", "", "", fmt.Errorf("open console request: %w", err)
	}
	defer file.Close()
	info, err = file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return "", "", "", fmt.Errorf("console request must be a regular file")
	}
	data, err := io.ReadAll(io.LimitReader(file, maxRequest+1))
	if err != nil {
		return "", "", "", fmt.Errorf("read console request: %w", err)
	}
	if len(data) > maxRequest || !utf8.Valid(data) || strings.ContainsRune(string(data), '\x00') {
		return "", "", "", fmt.Errorf("console request must be UTF-8 and at most %d bytes", maxRequest)
	}
	name, prompt, _ := strings.Cut(string(data), "\n")
	name = strings.TrimSuffix(name, "\r")
	receipt := ""
	if id, correlated := strings.CutPrefix(name, "steer "); correlated {
		if !voiceReceiptID.MatchString(id) {
			return "", "", "", fmt.Errorf("invalid voice request ID")
		}
		name, receipt = "steer", id
	}
	switch name {
	case "login", "status", "stop", "newchat", "models", "sessions", "quota":
		if strings.TrimSpace(prompt) == "" {
			return name, "", "", nil
		}
	case "model":
		id := strings.TrimSpace(prompt)
		if id == automaticModel || validModelID(id) {
			return name, id, "", nil
		}
	case "speed":
		tier := strings.TrimSpace(prompt)
		if tier == "priority" || tier == "ultrafast" || tier == "default" {
			return name, tier, "", nil
		}
	case "effort":
		effort := strings.TrimSpace(prompt)
		if effort == automaticEffort || validReasoningEffort(effort) {
			return name, effort, "", nil
		}
	case "session":
		id := strings.TrimSpace(prompt)
		if threadIDPattern.MatchString(id) {
			return name, id, "", nil
		}
	case "task", "steer":
		if strings.TrimSpace(prompt) != "" {
			return name, prompt, receipt, nil
		}
	}
	return "", "", receipt, fmt.Errorf("invalid console command or missing task prompt")
}

func writeResponse(dir, state, detail string) error {
	if !regularDirectory(dir) {
		return fmt.Errorf("console directory is unavailable")
	}
	file, err := os.CreateTemp(dir, ".response-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if _, err := io.WriteString(file, state+"\n"+detail); err != nil {
		return err
	}
	if err := file.Chmod(0644); err != nil {
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	return os.Rename(file.Name(), filepath.Join(dir, "response"))
}
