package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"image"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const regularIME = "org.fcitx.fcitx5.android/.input.FcitxInputMethodService"
const ordinaryWindow = "  mCurrentFocus=Window{e1234 u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}\n"

func TestInterruptedKeyboardSwitch(t *testing.T) {
	g := accessibilityFixture(t)
	current, enabled := systemEditor, true
	g.run = func(ctx context.Context, limit int, name string, args ...string) ([]byte, error) {
		switch name + " " + strings.Join(args, " ") {
		case "settings --user 0 get secure default_input_method":
			return []byte(current), nil
		case "ime set --user 0 " + regularIME:
			current = regularIME
		case "ime disable --user 0 " + systemEditor:
			enabled = false
		default:
			t.Fatal("unexpected recovery action")
		}
		return nil, nil
	}
	if err := os.WriteFile(filepath.Join(g.directory, restoreMarker), []byte(regularIME+"\nfalse"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := g.restoreKeyboard(); err != nil || current != regularIME || enabled {
		t.Fatal("keyboard recovery failed", err)
	}
	if err := g.restoreKeyboard(); err != nil {
		t.Fatal(err)
	}
}

func TestSystemEditorTransactions(t *testing.T) {
	for _, mode := range []string{"success", "no-accessibility", "cancel", "changed", "changed-window", "already-enabled", "refused", "enable-error", "timeout"} {
		t.Run(mode, func(t *testing.T) {
			g := accessibilityFixture(t)
			if mode == "no-accessibility" {
				os.Remove(filepath.Join(g.a11yDirectory, "a11y.enabled"))
			}
			current := regularIME
			enabled := mode == "already-enabled"
			ctx, cancel := context.WithTimeout(context.Background(), time.Second*3)
			defer cancel()
			if mode == "timeout" {
				var stop context.CancelFunc
				ctx, stop = context.WithTimeout(ctx, 130*time.Millisecond)
				defer stop()
			}
			want := "你好，世界 🌏\nsecond line\tשלום"
			encoded := base64.StdEncoding.EncodeToString([]byte(want))
			req := filepath.Join(g.a11yDirectory, "system_editor.request")
			response := filepath.Join(g.a11yDirectory, "system_editor.response")
			submits := 0
			g.run = func(c context.Context, _ int, cmd string, args ...string) ([]byte, error) {
				if c.Err() != nil {
					return nil, c.Err()
				}
				all := strings.Join(args, " ")
				if strings.Contains(all, encoded) || strings.Contains(all, "你好") {
					t.Fatal("text leaked into process arguments")
				}
				switch cmd {
				case "getprop":
					return []byte(guestProduct), nil
				case "dumpsys":
					if mode == "changed-window" && submits > 0 {
						return []byte(strings.Replace(ordinaryWindow, "e1234", "eeee", 1)), nil
					}
					return []byte(ordinaryWindow), nil
				case "settings":
					switch all {
					case "--user 0 get secure default_input_method":
						return []byte(current + "\n"), nil
					case "--user 0 get secure enabled_input_methods":
						list := regularIME + ";12345"
						if enabled {
							list += ":" + systemEditor
						}
						return []byte(list), nil
					}
				case "ime":
					switch all {
					case "enable --user 0 " + systemEditor:
						if mode == "enable-error" {
							return nil, errors.New("failed")
						}
						enabled = true
					case "disable --user 0 " + systemEditor:
						if current == systemEditor || mode == "already-enabled" {
							t.Fatal("unsafe disable")
						}
						enabled = false
					case "set --user 0 " + regularIME:
						if current != systemEditor {
							t.Fatal("overwrote user's keyboard")
						}
						if _, err := os.Stat(req); !os.IsNotExist(err) {
							t.Fatal("request not revoked before recovery")
						}
						current = regularIME
					case "set --user 0 " + systemEditor:
						if !enabled {
							t.Fatal("IME disabled")
						}
						current = systemEditor
						submits++
						data, err := os.ReadFile(req)
						lines := strings.Split(string(data), "\n")
						if err != nil || len(lines) != 5 || len(lines[0]) != 32 || lines[2] != "com.tencent.mm" || lines[3] != encoded {
							t.Fatal("incorrect system editor framing")
						}
						if st, err := os.Stat(req); err != nil || st.Mode().Perm() != 0600 {
							t.Fatal("payload must be private")
						}
						switch mode {
						case "cancel":
							cancel()
						case "timeout":
							return nil, os.WriteFile(response, []byte("OK\nstale\nsystem_editor"), 0600)
						case "changed":
							current = "user.picked/.Keyboard"
							cancel()
						case "refused":
							return nil, os.WriteFile(response, []byte("ERROR\n"+lines[0]+"\nEditor refused"), 0600)
						default:
							return nil, os.WriteFile(response, []byte("OK\n"+lines[0]+"\nsystem_editor"), 0600)
						}
					default:
						t.Fatal("unexpected keyboard command")
					}
					return nil, nil
				}
				return nil, fmt.Errorf("unexpected command %s", cmd)
			}
			result, err := g.callWithText(ctx, "input_text", nil, want)
			success := mode == "success" || mode == "no-accessibility" || mode == "already-enabled"
			if (err == nil) != success || success && !strings.Contains(result.Text, "verified") {
				t.Fatal("unexpected result", err)
			}
			if submits > 1 || enabled != (mode == "already-enabled") {
				t.Fatal("extra write or incorrect IME state")
			}
			if mode == "changed" && current != "user.picked/.Keyboard" || mode != "changed" && current != regularIME {
				t.Fatal("wrong restored keyboard")
			}
			for _, path := range []string{req, response, filepath.Join(g.a11yDirectory, "a11y.request"), filepath.Join(g.directory, restoreMarker)} {
				if _, err = os.Stat(path); !os.IsNotExist(err) {
					t.Fatal("transient file retained or action used accessibility")
				}
			}
		})
	}
}

func TestSystemWindowRejectsStaleAndAmbiguousFocus(t *testing.T) {
	g := accessibilityFixture(t)
	for _, bad := range []string{"", "mCurrentFocus=null\nmFocusedApp=App{u0 com.example/.A}", ordinaryWindow + ordinaryWindow,
		strings.Replace(ordinaryWindow, "u0", "u10", 1), "mCurrentFocus=Window{bb u0 com.android.permissioncontroller/.GrantPermissionsActivity}"} {
		g.run = func(context.Context, int, string, ...string) ([]byte, error) { return []byte(bad), nil }
		if _, e := g.systemForeground(context.Background()); e == nil {
			t.Fatal("unsafe foreground accepted")
		}
	}
}

func TestSystemGestureMapping(t *testing.T) {
	f := screenFrame{source: image.Rect(0, 0, 200, 400), view: image.Pt(100, 200)}
	for _, test := range []struct {
		name, fields string
		end          string
	}{
		{"long_press", `{"x":0,"y":199}`, "y"},
		{"double_tap", `{"x":0,"y":199}`, "y"},
		{"drag", `{"x1":0,"y1":0,"x2":99,"y2":199}`, "y2"},
		{"two_finger", `{"x1":0,"y1":0,"x2":99,"y2":199,"x3":99,"y3":0,"x4":0,"y4":199}`, "y4"},
	} {
		mapped, err := f.mapActions(test.name, toolArguments(t, test.name, test.fields))
		if err != nil || mapped.numbers[test.end] != 399 {
			t.Fatalf("%v %v", mapped.numbers, err)
		}
	}
}
