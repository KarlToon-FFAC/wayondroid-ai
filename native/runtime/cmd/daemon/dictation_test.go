package main

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

const fakeBearer = "fake.bearer-token.synthetic"

func pcmClip(n int) string { return base64.StdEncoding.EncodeToString(make([]byte, n)) }

func TestDictationWAV(t *testing.T) {
	wav, ok := dictationWAV(pcmClip(480))
	if !ok || len(wav) != 44+480 || string(wav[:4]) != "RIFF" || string(wav[8:12]) != "WAVE" {
		t.Fatal("valid clip rejected or malformed header")
	}
	if binary.LittleEndian.Uint32(wav[24:]) != 24000 || binary.LittleEndian.Uint16(wav[22:]) != 1 ||
		binary.LittleEndian.Uint16(wav[34:]) != 16 || binary.LittleEndian.Uint32(wav[40:]) != 480 {
		t.Fatal("wrong WAV format fields")
	}
	if _, ok := dictationWAV(pcmClip(dictationMaxPCM)); !ok {
		t.Fatal("30s clip should be accepted")
	}
	for name, clip := range map[string]string{
		"empty":            "",
		"odd":              pcmClip(3),
		"too long":         pcmClip(dictationMaxPCM + 2),
		"not b64":          "!!!!",
		"url alpha":        "_-_-",
		"unpadded":         strings.TrimRight(pcmClip(4), "="),
		"newline":          pcmClip(4) + "\n",
		"space":            " " + pcmClip(4),
		"trailing":         "AAAA" + "AAAA" + "=",
		"huge":             strings.Repeat("A", dictationMaxBase64+4),
		"nonzero pad bits": "AAB=",
	} {
		if _, ok := dictationWAV(clip); ok {
			t.Errorf("%s clip accepted", name)
		}
	}
}

func TestDictateRejectsBadClipBeforeAuth(t *testing.T) {
	d := &daemon{} // no server config: must fail before touching anything
	ev := d.dictate(context.Background(), "###")
	if ev.State != "error" || ev.Code != "dictation_audio_invalid" || ev.Op != "dictate" || ev.Text != "" {
		t.Fatalf("unexpected event %+v", ev)
	}
}

func TestAuthTokenStrictness(t *testing.T) {
	cases := []struct {
		name    string
		account string
		status  map[string]any
		token   string
		code    string
	}{
		{"ok", "chatgpt", map[string]any{"authMethod": "chatgpt", "authToken": fakeBearer}, fakeBearer, ""},
		{"api key account", "apiKey", nil, "", "dictation_login_required"},
		{"logged out", "", nil, "", "dictation_login_required"},
		{"status api key", "chatgpt", map[string]any{"authMethod": "apikey", "authToken": fakeBearer}, "", "dictation_login_required"},
		{"no token", "chatgpt", map[string]any{"authMethod": "chatgpt"}, "", "dictation_login_required"},
		{"bad token", "chatgpt", map[string]any{"authMethod": "chatgpt", "authToken": "a b\r\nX: y"}, "", "dictation_auth_unavailable"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			ctx := context.Background()
			srv := newFixture(t, ctx, func(f fixtureRPC) {
				f.account(c.account)
				if c.status == nil {
					return
				}
				p := f.expect("getAuthStatus")
				var params map[string]bool
				if string(p.Params) != `{"includeToken":true,"refreshToken":false}` {
					t.Errorf("unexpected getAuthStatus params %s", p.Params)
				}
				_ = params
				f.reply(p, c.status)
			})
			token, code := authToken(ctx, &daemon{server: srv})
			if token != c.token || code != c.code {
				t.Fatalf("got token-match=%v code=%q", token == c.token, code)
			}
			if code != "" && strings.Contains(code, fakeBearer) {
				t.Fatal("code leaks token")
			}
		})
	}
}

func TestPostTranscription(t *testing.T) {
	const secretText = "你好 多多"
	var seen int
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen++
		if r.Method != http.MethodPost || r.Header.Get("Authorization") != "Bearer "+fakeBearer ||
			!strings.HasPrefix(r.Header.Get("User-Agent"), "codex_cli_rs/0.179.0 ") {
			t.Errorf("bad request headers")
		}
		mt, params, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
		if err != nil || mt != "multipart/form-data" {
			t.Fatalf("bad content type")
		}
		part, err := multipart.NewReader(r.Body, params["boundary"]).NextPart()
		if err != nil || part.FormName() != "file" || part.FileName() != "audio.wav" ||
			part.Header.Get("Content-Type") != "audio/wav" {
			t.Fatalf("bad multipart part")
		}
		data, _ := io.ReadAll(part)
		if string(data[:4]) != "RIFF" {
			t.Errorf("body is not WAV")
		}
		_, _ = io.WriteString(w, `{"text":"  `+secretText+` \n"}`)
	}))
	defer server.Close()
	wav, _ := dictationWAV(pcmClip(480))
	text, code := postTranscription(context.Background(), server.Client(), server.URL, fakeBearer, wav)
	if code != "" || text != secretText || seen != 1 {
		t.Fatalf("code=%q seen=%d", code, seen)
	}
}

func TestPostTranscriptionFailuresDoNotLeak(t *testing.T) {
	long := strings.Repeat("a", maxInputBytes+1)
	cases := []struct {
		name   string
		status int
		body   string
		code   string
	}{
		{"unauthorized", 401, fakeBearer, "dictation_unauthorized"},
		{"forbidden", 403, "x", "dictation_unauthorized"},
		{"rate", 429, "x", "dictation_rate_limited"},
		{"server", 503, "x", "dictation_service_unavailable"},
		{"other", 400, fakeBearer, "dictation_rejected"},
		{"redirect", 302, "", "dictation_rejected"},
		{"not json", 200, "plain " + fakeBearer, "dictation_response_invalid"},
		{"missing text", 200, `{}`, "dictation_response_invalid"},
		{"empty", 200, `{"text":"  "}`, "dictation_empty"},
		{"too long", 200, `{"text":"` + long + `"}`, "dictation_response_invalid"},
		{"control", 200, `{"text":"a\u0000b"}`, "dictation_response_invalid"},
		{"oversized body", 200, `{"text":"` + strings.Repeat("a", dictationMaxBody) + `"}`, "dictation_response_invalid"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			var redirected bool
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/followed" {
					redirected = true
				}
				if c.status == 302 {
					w.Header().Set("Location", "/followed")
				}
				w.WriteHeader(c.status)
				_, _ = io.WriteString(w, c.body)
			}))
			defer server.Close()
			client := server.Client()
			client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
			wav, _ := dictationWAV(pcmClip(4))
			text, code := postTranscription(context.Background(), client, server.URL, fakeBearer, wav)
			if text != "" || code != c.code || redirected {
				t.Fatalf("text=%q code=%q redirected=%v", text, code, redirected)
			}
			if strings.Contains(code, fakeBearer) {
				t.Fatal("leak")
			}
		})
	}
}

func TestPostTranscriptionTransportAndCertificate(t *testing.T) {
	server := httptest.NewTLSServer(http.NotFoundHandler())
	url := server.URL
	// Default client does not trust the test CA: system verification must fail.
	d := &daemon{}
	client, code := d.dictationClient()
	if code != "" {
		t.Fatal(code)
	}
	t.Setenv("SSL_CERT_FILE", "")
	_, code = postTranscription(context.Background(), client, url, fakeBearer, nil)
	if code != "dictation_certificate_failed" {
		t.Fatalf("code=%q", code)
	}
	server.Close()
	_, code = postTranscription(context.Background(), client, url, fakeBearer, nil)
	if code != "dictation_connect_failed" {
		t.Fatalf("code=%q", code)
	}
	if client.Transport.(*http.Transport).Proxy != nil {
		t.Fatal("ambient proxy enabled")
	}
	t.Setenv("SSL_CERT_FILE", "Z:/does/not/exist.pem")
	if _, code := d.dictationClient(); code != "dictation_ca_unavailable" {
		t.Fatalf("code=%q", code)
	}
}

func TestAccountClaimAndUserAgent(t *testing.T) {
	payload := base64.RawURLEncoding.EncodeToString([]byte(`{"https://api.openai.com/auth":{"chatgpt_account_id":"acct-fake"}}`))
	if accountClaim("h."+payload+".s") != "acct-fake" || accountClaim("garbage") != "" || accountClaim("a.!!.c") != "" {
		t.Fatal("claim parsing")
	}
	if !strings.HasPrefix(dictationUserAgent(), "codex_cli_rs/0.179.0 (") {
		t.Fatal(dictationUserAgent())
	}
}
