package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"syscall"
	"time"
)

type steeringPacket struct {
	ID     json.RawMessage `json:"id"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params"`
	Result json.RawMessage `json:"result"`
	Error  json.RawMessage `json:"error"`

	observedAt time.Time
}

func (packet steeringPacket) answerTo(id int) bool {
	var number int
	return id > 0 && json.Unmarshal(packet.ID, &number) == nil && id == number
}

func (packet steeringPacket) failed() bool {
	return len(packet.Error) > 0 && !bytes.Equal(packet.Error, []byte("null"))
}

type steeringRPC struct {
	in      io.Writer
	packets <-chan steeringPacket
}

func startSteeringRPC() (steeringRPC, func(), error) {
	cmd := exec.Command("/system/bin/sh", guestRoot+"/run-codex.sh",
		"-c", `cli_auth_credentials_store="file"`, "-c", "features.shell_tool=false",
		"app-server", "--stdio")
	cmd.Env = androidEnvironment()
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Stderr = io.Discard
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return steeringRPC{}, nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		stdin.Close()
		return steeringRPC{}, nil, err
	}
	if err := cmd.Start(); err != nil {
		stdin.Close()
		stdout.Close()
		return steeringRPC{}, nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	messages := readSteeringPackets(ctx, stdout)
	closeServer := func() {
		cancel()
		_ = syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM)
		done := make(chan struct{})
		go func() {
			_ = cmd.Wait()
			close(done)
		}()
		timer := time.NewTimer(time.Second)
		defer timer.Stop()
		select {
		case <-done:
		case <-timer.C:
			_ = syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
			<-done
		}
	}
	return steeringRPC{in: stdin, packets: messages}, closeServer, nil
}

func readSteeringPackets(ctx context.Context, out io.Reader) <-chan steeringPacket {
	packets := make(chan steeringPacket, 8)
	go func() {
		defer close(packets)
		reader := bufio.NewReaderSize(out, 32*1024)
		var line []byte
		var discard bool
		for {
			part, err := reader.ReadSlice('\n')
			if len(line)+len(part) > maxEventBytes {
				discard = true
				line = line[:0]
			}
			if !discard {
				line = append(line, part...)
			}
			if errors.Is(err, bufio.ErrBufferFull) {
				continue
			}
			message := steeringPacket{observedAt: time.Now()}
			if !discard && json.Unmarshal(line, &message) == nil {
				select {
				case packets <- message:
				case <-ctx.Done():
					return
				}
			}
			line = line[:0]
			discard = false
			if err != nil {
				return
			}
		}
	}()
	return packets
}

func (rpc steeringRPC) send(message any) error {
	if file, ok := rpc.in.(*os.File); ok {
		_ = file.SetWriteDeadline(time.Now().Add(2 * time.Second))
	}
	return json.NewEncoder(rpc.in).Encode(message)
}

func (rpc steeringRPC) request(id int, method string, params any) error {
	return rpc.send(modelRPCRequest{"2.0", id, method, params})
}

func (rpc steeringRPC) rejectServerRequest(packet steeringPacket) error {
	reply := map[string]any{"jsonrpc": "2.0", "id": packet.ID}
	switch packet.Method {
	case "item/commandExecution/requestApproval", "item/fileChange/requestApproval":
		reply["result"] = map[string]string{"decision": "decline"}
	case "mcpServer/elicitation/request":
		reply["result"] = map[string]string{"action": "decline"}
	default:
		reply["error"] = map[string]any{"code": -32601, "message": "Request not supported by AgentOS"}
	}
	return rpc.send(reply)
}

func (rpc steeringRPC) waitSetup(id int, stop <-chan struct{}, dest any) error {
	timer := time.NewTimer(15 * time.Second)
	defer timer.Stop()
	for {
		select {
		case <-stop:
			return errSteeringStopped
		case <-timer.C:
			return fmt.Errorf("Codex app-server startup timed out")
		case packet, ok := <-rpc.packets:
			if !ok {
				return fmt.Errorf("Codex app-server ended during startup")
			}
			if packet.Method != "" && len(packet.ID) != 0 {
				if err := rpc.rejectServerRequest(packet); err != nil {
					return err
				}
			} else if packet.answerTo(id) {
				if packet.failed() || json.Unmarshal(packet.Result, dest) != nil {
					return fmt.Errorf("Codex app-server rejected the startup request")
				}
				return nil
			}
		}
	}
}
