package main

import (
	"bytes"
	"encoding/binary"
	"os"
	"syscall"
)

// AgentFiles publishes rt.start by atomic rename. Wake the dispatcher at
// that boundary, leaving the normal polling path as fallback on unsupported ROMs.
func watchVoiceStart(dir string, wake chan<- struct{}) (*os.File, error) {
	fd, err := syscall.InotifyInit1(syscall.IN_CLOEXEC | syscall.IN_NONBLOCK)
	if err != nil {
		return nil, err
	}
	f := os.NewFile(uintptr(fd), "voice-start")
	if _, err = syscall.InotifyAddWatch(fd, dir, syscall.IN_MOVED_TO); err != nil {
		f.Close()
		return nil, err
	}
	go func() {
		var data [4096]byte
		for {
			n, err := f.Read(data[:])
			if err != nil {
				return
			}
			for block := data[:n]; len(block) >= syscall.SizeofInotifyEvent; {
				size := int(binary.NativeEndian.Uint32(block[12:16]))
				block = block[syscall.SizeofInotifyEvent:]
				if size < 0 || size > len(block) {
					break
				}
				if bytes.Equal(bytes.TrimRight(block[:size], "\x00"), []byte("rt.start")) {
					select {
					case wake <- struct{}{}:
					default:
					}
				}
				block = block[size:]
			}
		}
	}()
	return f, nil
}
