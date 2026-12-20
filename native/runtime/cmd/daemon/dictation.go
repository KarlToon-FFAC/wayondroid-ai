package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"mime/multipart"
	"net"
	"net/http"
	"net/textproto"
	"os"
	"runtime"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	transcribeURL      = "https://chatgpt.com/backend-api/transcribe"
	dictationRate      = 24000
	dictationMaxPCM    = dictationRate * 2 * 30
	dictationMaxBase64 = (dictationMaxPCM+2)/3*4 + 4
	dictationTimeout   = 20 * time.Second
	dictationMaxBody   = 64 * 1024
)

// dictate transcribes one raw 24 kHz mono PCM16LE clip with the in-app Codex
// ChatGPT login. The bearer lives only in this call's memory and is sent only
// to the fixed endpoint. Nothing about the clip, token or response is logged.
func (d *daemon) dictate(ctx context.Context, clip string) event {
	const op = "dictate"
	wav, ok := dictationWAV(clip)
	if !ok {
		return failure(op, "dictation_audio_invalid")
	}
	token, code := d.dictationToken(ctx)
	if code != "" {
		return failure(op, code)
	}
	client, code := d.dictationClient()
	if code != "" {
		return failure(op, code)
	}
	defer client.CloseIdleConnections()
	text, code := postTranscription(ctx, client, transcribeURL, token, wav)
	if code != "" {
		return failure(op, code)
	}
	return event{Op: op, State: "ok", Code: "transcript_ready", Text: text}
}

// dictationWAV strictly decodes the clip and wraps it in a RIFF/WAVE header.
func dictationWAV(clip string) ([]byte, bool) {
	if clip == "" || len(clip) > dictationMaxBase64 {
		return nil, false
	}
	pcm, err := base64.StdEncoding.Strict().DecodeString(clip)
	if err != nil || base64.StdEncoding.EncodeToString(pcm) != clip || len(pcm) == 0 || len(pcm)%2 != 0 || len(pcm) > dictationMaxPCM {
		return nil, false
	}
	wav := make([]byte, 44, 44+len(pcm))
	copy(wav[0:], "RIFF")
	binary.LittleEndian.PutUint32(wav[4:], uint32(36+len(pcm)))
	copy(wav[8:], "WAVEfmt ")
	binary.LittleEndian.PutUint32(wav[16:], 16)
	binary.LittleEndian.PutUint16(wav[20:], 1) // PCM
	binary.LittleEndian.PutUint16(wav[22:], 1) // mono
	binary.LittleEndian.PutUint32(wav[24:], dictationRate)
	binary.LittleEndian.PutUint32(wav[28:], dictationRate*2)
	binary.LittleEndian.PutUint16(wav[32:], 2)
	binary.LittleEndian.PutUint16(wav[34:], 16)
	copy(wav[36:], "data")
	binary.LittleEndian.PutUint32(wav[40:], uint32(len(pcm)))
	return append(wav, pcm...), true
}

// dictationToken uses a private ephemeral app-server, never d.server.
func (d *daemon) dictationToken(ctx context.Context) (string, string) {
	tmp := &daemon{settings: d.settings}
	if code := tmp.startServer(ctx); code != "" {
		return "", "dictation_" + code
	}
	defer tmp.closeServer()
	return authToken(ctx, tmp)
}

func authToken(ctx context.Context, tmp *daemon) (string, string) {
	if code, authenticated := tmp.account(ctx); !authenticated {
		if code == "login_required" || code == "non_chatgpt_auth_rejected" {
			return "", "dictation_login_required"
		}
		return "", "dictation_account_unavailable"
	}
	var status struct {
		Method *string `json:"authMethod"`
		Token  *string `json:"authToken"`
	}
	params := map[string]bool{"includeToken": true, "refreshToken": false}
	if tmp.server.call(ctx, "getAuthStatus", params, &status, nil) != "" {
		return "", "dictation_auth_unavailable"
	}
	if status.Method == nil || *status.Method != "chatgpt" || status.Token == nil {
		return "", "dictation_login_required"
	}
	token := *status.Token
	if token == "" || len(token) > 16384 || strings.IndexFunc(token, func(r rune) bool {
		return r <= ' ' || r >= 0x7f
	}) >= 0 {
		return "", "dictation_auth_unavailable"
	}
	return token, ""
}

func (d *daemon) dictationClient() (*http.Client, string) {
	// Proxy stays nil unless the configured loopback proxy applies: no ambient proxy.
	transport := &http.Transport{TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}}
	if d.proxy != nil {
		transport.Proxy = http.ProxyURL(d.proxy)
	}
	if caFile := os.Getenv("SSL_CERT_FILE"); caFile != "" {
		pem, err := os.ReadFile(caFile)
		roots := x509.NewCertPool()
		if err != nil || !roots.AppendCertsFromPEM(pem) {
			return nil, "dictation_ca_unavailable"
		}
		transport.TLSClientConfig.RootCAs = roots
	}
	return &http.Client{
		Transport:     transport,
		Timeout:       dictationTimeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}, ""
}

func dictationUserAgent() string {
	arch := runtime.GOARCH
	switch arch {
	case "arm64":
		arch = "arm64"
	case "amd64":
		arch = "x86_64"
	}
	return "codex_cli_rs/" + strings.TrimPrefix(codexVersion, "codex-cli ") +
		" (Android; " + arch + ") unknown"
}

// accountClaim reads the ChatGPT account id from the bearer in memory only,
// as the upstream client sends it in ChatGPT-Account-ID.
func accountClaim(token string) string {
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return ""
	}
	raw, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return ""
	}
	var claims struct {
		Auth struct {
			Account string `json:"chatgpt_account_id"`
		} `json:"https://api.openai.com/auth"`
	}
	if json.Unmarshal(raw, &claims) != nil {
		return ""
	}
	id := claims.Auth.Account
	if len(id) > 128 || strings.IndexFunc(id, func(r rune) bool { return r <= ' ' || r >= 0x7f }) >= 0 {
		return ""
	}
	return id
}

func postTranscription(ctx context.Context, client *http.Client, url, token string, wav []byte) (string, string) {
	var body bytes.Buffer
	form := multipart.NewWriter(&body)
	header := make(textproto.MIMEHeader)
	header.Set("Content-Disposition", `form-data; name="file"; filename="audio.wav"`)
	header.Set("Content-Type", "audio/wav")
	part, err := form.CreatePart(header)
	if err != nil {
		return "", "dictation_request_failed"
	}
	if _, err = part.Write(wav); err != nil || form.Close() != nil {
		return "", "dictation_request_failed"
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, &body)
	if err != nil {
		return "", "dictation_request_failed"
	}
	req.Header.Set("Authorization", "Bearer "+token)
	if id := accountClaim(token); id != "" {
		req.Header.Set("ChatGPT-Account-ID", id)
	}
	req.Header.Set("User-Agent", dictationUserAgent())
	req.Header.Set("originator", "codex_cli_rs")
	req.Header.Set("Content-Type", form.FormDataContentType())
	response, err := client.Do(req)
	if err != nil {
		var timeout net.Error
		var cert *tls.CertificateVerificationError
		switch {
		case errors.As(err, &cert):
			return "", "dictation_certificate_failed"
		case errors.As(err, &timeout) && timeout.Timeout(), ctx.Err() != nil:
			return "", "dictation_timeout"
		default:
			return "", "dictation_connect_failed"
		}
	}
	defer response.Body.Close()
	switch {
	case response.StatusCode == http.StatusUnauthorized || response.StatusCode == http.StatusForbidden:
		return "", "dictation_unauthorized"
	case response.StatusCode == http.StatusTooManyRequests:
		return "", "dictation_rate_limited"
	case response.StatusCode >= 500:
		return "", "dictation_service_unavailable"
	case response.StatusCode != http.StatusOK:
		return "", "dictation_rejected"
	}
	raw, err := io.ReadAll(io.LimitReader(response.Body, dictationMaxBody+1))
	if err != nil || len(raw) > dictationMaxBody {
		return "", "dictation_response_invalid"
	}
	var result struct {
		Text *string `json:"text"`
	}
	if json.Unmarshal(raw, &result) != nil || result.Text == nil {
		return "", "dictation_response_invalid"
	}
	text := strings.TrimSpace(*result.Text)
	if text == "" {
		return "", "dictation_empty"
	}
	if len(text) > maxInputBytes || !utf8.ValidString(text) ||
		strings.IndexFunc(text, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\t' }) >= 0 {
		return "", "dictation_response_invalid"
	}
	return text, ""
}
