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
	maxInputBytes = 8192
	codexVersion  = "codex-cli 0.179.0"
	mcpName       = "agentos_native"
	mcpTool       = "native_status"
)

func success(op, code string) event { return event{Op: op, State: "ok", Code: code} }
func failure(op, code string) event { return event{Op: op, State: "error", Code: code} }

func main() {
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer cancel()
	opts := flag.NewFlagSet("agentos-native", flag.ContinueOnError)
	opts.SetOutput(io.Discard)
	nativeDir := opts.String("native-dir", "", "")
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
	lock, err := lockDirectory(settings.root)
	if err != nil {
		_ = output.Encode(failure("runtime", "runtime_lock_unavailable"))
		return
	}
	defer lock.Close()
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
		scanner := bufio.NewScanner(input)
		scanner.Buffer(make([]byte, 4096), 64*1024)
		for scanner.Scan() {
			var request command
			if json.Unmarshal(scanner.Bytes(), &request) != nil {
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
	stop := func() {
		cancel()
		if active != "" {
			<-complete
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
			controls = nil
			d.emit(reply)
		case request, ok := <-commands:
			if !ok || request.Op == "stop" {
				stop()
				if ok {
					d.emit(success("stop", "runtime_stopped"))
				}
				return
			}
			if !validOp(request.Op) {
				d.emit(failure("runtime", "unsupported_operation"))
				continue
			}
			if request.Op == "chat" || request.Op == "steer" {
				request.Text = strings.TrimSpace(request.Text)
				if request.Text == "" || len(request.Text) > maxInputBytes {
					d.emit(failure(request.Op, "invalid_text"))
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
			if active == "chat" {
				controls = make(chan command, 4)
			}
			go func(request command, controls <-chan command) {
				complete <- d.execute(ctx, request, controls)
			}(request, controls)
		}
	}
}

func validOp(op string) bool {
	switch op {
	case "selftest", "version", "network", "server", "mcp", "registry",
		"account", "login", "models", "chat", "resume", "steer", "interrupt":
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
