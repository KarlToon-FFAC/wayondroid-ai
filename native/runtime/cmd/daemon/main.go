package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
)

type command struct {
	Op   string `json:"op"`
	Text string `json:"text"`
}

type event struct {
	Op    string `json:"op"`
	State string `json:"state"`
	Code  string `json:"code"`
	Text  string `json:"text,omitempty"`
}

const (
	// 30 s of 24 kHz mono PCM16 is 1.44 MB, 1.92 MB as base64, up to 3.84 MB
	// if every "/" is JSON-escaped; the line cap leaves room for that.
	maxCommandLine = 4 << 20
	maxDictateText = 1_920_000
	maxInputBytes  = 8192
	codexVersion   = "codex-cli 0.179.0"
	mcpName        = "agentos_native"
	mcpTool        = "native_status"
)

func success(op, code string) event { return event{Op: op, State: "ok", Code: code} }
func failure(op, code string) event { return event{Op: op, State: "error", Code: code} }

func main() {
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer cancel()
	opts := flag.NewFlagSet("agentos-native", flag.ContinueOnError)
	opts.SetOutput(io.Discard)
	nativeDir := opts.String("native-dir", "", "")
	guide := opts.Bool("guide", false, "")
	output := json.NewEncoder(os.Stdout)
	if opts.Parse(os.Args[1:]) != nil || opts.NArg() != 0 {
		_ = output.Encode(failure("runtime", "invalid_runtime_environment"))
		return
	}
	settings, valid := loadSettings(*nativeDir)
	if !valid {
		_ = output.Encode(failure("runtime", "invalid_runtime_environment"))
		return
	}
	settings.guide = *guide
	lock, err := lockDirectory(settings.root)
	if err != nil {
		_ = output.Encode(failure("runtime", "runtime_lock_unavailable"))
		return
	}
	defer lock.Close()
	if settings.guide {
		// Leave the shared CODEX_HOME with the regular config, never the guide one.
		defer func() {
			normal := settings
			normal.guide = false
			_ = atomicWrite(normal.codexHome, "config.toml", []byte(normal.codexConfigText()))
		}()
	}
	var outputMu sync.Mutex
	state := daemon{settings: settings, emit: func(ev event) {
		outputMu.Lock()
		defer outputMu.Unlock()
		if output.Encode(ev) != nil {
			cancel()
		}
	}}
	state.run(ctx, readCommands(ctx, os.Stdin))
}

func readCommands(ctx context.Context, input io.Reader) <-chan command {
	commands := make(chan command)
	go func() {
		defer close(commands)
		reader := bufio.NewReaderSize(input, 64*1024)
		for {
			line, ok := readBoundedLine(reader, maxCommandLine)
			if !ok {
				return
			}
			var request command
			// An oversized line (nil) or bad JSON becomes an empty command, which the
			// loop reports as unsupported_operation instead of ending the session.
			if line == nil || json.Unmarshal(line, &request) != nil {
				request = command{}
			}
			select {
			case commands <- request:
			case <-ctx.Done():
				return
			}
		}
	}()
	return commands
}

type daemon struct {
	settings
	emit   func(event)
	server *rpc
	thread string
}

// The active operation owns the app-server pipe. Chat can also consume turn
// controls while listening to streaming notifications.
func (d *daemon) run(parent context.Context, commands <-chan command) {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	complete := make(chan event, 1)
	var active string
	var controls chan command
	var callAudio chan command
	var callStop chan struct{}
	// Dictation never touches d.server: it owns an isolated app-server, so it
	// runs beside the active operation. One at a time.
	dictDone := make(chan event, 1)
	dictating := false
	var dictCancel context.CancelFunc
	stop := func() {
		cancel()
		if active != "" {
			<-complete
		}
		if dictating {
			<-dictDone
			dictating = false
		}
		d.closeServer()
	}
	for {
		select {
		case <-ctx.Done():
			stop()
			return
		case reply := <-complete:
			active = ""
			for len(controls) != 0 {
				d.emit(failure((<-controls).Op, "turn_inactive"))
			}
			controls, callAudio, callStop = nil, nil, nil
			d.emit(reply)
		case reply := <-dictDone:
			dictating = false
			if dictCancel != nil {
				dictCancel()
				dictCancel = nil
			}
			d.emit(reply)
		case request, ok := <-commands:
			if !ok || request.Op == "stop" {
				stop()
				if ok {
					d.emit(success("stop", "runtime_stopped"))
				}
				return
			}
			if !d.validOp(request.Op) {
				d.emit(failure("runtime", "unsupported_operation"))
				continue
			}
			if request.Op == "chat" || request.Op == "guide" || request.Op == "steer" {
				request.Text = strings.TrimSpace(request.Text)
				if request.Text == "" || len(request.Text) > maxInputBytes {
					d.emit(failure(request.Op, "invalid_text"))
					continue
				}
			}
			switch request.Op {
			case "dictate":
				switch {
				case request.Text == "" || len(request.Text) > maxDictateText:
					d.emit(failure("dictate", "invalid_text"))
				case dictating:
					d.emit(failure("dictate", "dictate_busy"))
				case active == "call_start":
					d.emit(failure("dictate", "call_active"))
				default:
					dictating = true
					dctx, cancelDictation := context.WithCancel(ctx)
					dictCancel = cancelDictation
					go func(text string) {
						defer cancelDictation()
						dictDone <- d.dictate(dctx, text)
					}(request.Text)
				}
				continue
			case "dictate_stop":
				if dictCancel != nil {
					dictCancel() // revoked or cancelled: dictation reports its own terminal event
				}
				continue
			case "call_audio":
				// No acknowledgement. Dropped silently outside a call.
				if callAudio != nil {
					if len(request.Text) > maxCallTextBytes {
						d.emit(failure("call_audio", "invalid_audio"))
					} else {
						select {
						case callAudio <- request:
						default: // consumer is behind; real-time audio is lossy by design
						}
					}
				}
				continue
			case "call_stop":
				if callStop != nil {
					select {
					case callStop <- struct{}{}:
					default:
					}
				}
				continue
			case "call_start":
				if request.Text != "" {
					d.emit(failure("call_start", "invalid_text"))
					continue
				}
				if dictating {
					d.emit(failure("call_start", "dictate_active"))
					continue
				}
			}
			if request.Op == "interrupt" || request.Op == "steer" {
				if controls == nil {
					d.emit(failure(request.Op, "turn_inactive"))
				} else {
					select {
					case controls <- request:
					default:
						d.emit(failure(request.Op, "turn_controls_busy"))
					}
				}
				continue
			}
			if active != "" {
				d.emit(failure(request.Op, "runtime_busy"))
				continue
			}
			active = request.Op
			if active == "chat" || active == "guide" {
				controls = make(chan command, 4)
			}
			if active == "call_start" {
				callAudio, callStop = make(chan command, 64), make(chan struct{}, 1)
				go func(audio <-chan command, stop <-chan struct{}) {
					complete <- d.call(ctx, audio, stop)
				}(callAudio, callStop)
				continue
			}
			go func(request command, controls <-chan command) {
				complete <- d.execute(ctx, request, controls)
			}(request, controls)
		}
	}
}

// A guide daemon never serves regular chat or the stored thread, and a regular
// daemon never serves guide, so the guide tools cannot reach normal chat.
func (d *daemon) validOp(op string) bool {
	switch op {
	case "chat", "resume":
		return !d.guide
	case "guide":
		return d.guide
	case "call_start", "call_audio", "call_stop", "dictate", "dictate_stop":
		return true
	case "selftest", "version", "network", "server", "mcp", "registry",
		"account", "login", "models", "steer", "interrupt":
		return true
	default:
		return false
	}
}

func (d *daemon) execute(ctx context.Context, request command, controls <-chan command) event {
	switch request.Op {
	case "selftest":
		return d.selftest()
	case "version":
		return d.version(ctx)
	case "network":
		return d.network(ctx)
	case "mcp":
		return d.directMCP(ctx)
	}
	if code := d.startServer(ctx); code != "" {
		return failure(request.Op, code)
	}
	switch request.Op {
	case "server":
		return success("server", "app_server_initialized")
	case "registry":
		return d.registry(ctx)
	case "account":
		code, authenticated := d.account(ctx)
		if authenticated || code == "login_required" {
			return success("account", code)
		}
		return failure("account", code)
	case "login":
		return d.login(ctx)
	case "models":
		return d.models(ctx)
	case "chat":
		return d.chat(ctx, request.Text, controls)
	case "guide":
		return d.guideTurn(ctx, request.Text, controls)
	case "resume":
		return d.resume(ctx)
	}
	return failure("runtime", "unsupported_operation")
}

func lockDirectory(root string) (*os.File, error) {
	lock, err := os.OpenFile(filepath.Join(root, "runtime.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		lock.Close()
		return nil, err
	}
	return lock, nil
}
