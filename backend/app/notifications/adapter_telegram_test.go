package notifications

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/tracewayapp/traceway/backend/v2/app/outbox"
)

func TestTelegramTextWithinLimitIsUnchanged(t *testing.T) {
	msg := Message{
		Subject: "New error: RuntimeError",
		Body:    "A new error has been detected.",
		URL:     "https://x.example/issues/abc123",
	}
	text := telegramText(msg)
	want := msg.Subject + "\n\n" + msg.Body + "\n\n" + msg.URL
	if text != want {
		t.Errorf("telegramText() = %q, want %q", text, want)
	}
}

func TestTelegramTextTruncatesOversizedBody(t *testing.T) {
	msg := Message{
		Subject: "New error: PgError",
		Body:    "Stack trace:\n" + strings.Repeat("at some.deeply.nested.frame()\n", 500),
		URL:     "https://x.example/issues/abc123",
	}
	text := telegramText(msg)

	if utf8.RuneCountInString(text) > telegramMaxMessageLength {
		t.Errorf("text still exceeds Telegram's limit: %d runes", utf8.RuneCountInString(text))
	}
	if !strings.Contains(text, "[truncated]") {
		t.Error("oversized body should be marked as truncated")
	}
	if !strings.HasSuffix(text, msg.URL) {
		t.Errorf("truncation must never eat the URL: %q", text)
	}
}

func TestTelegramTextTruncationKeepsValidUTF8(t *testing.T) {
	msg := Message{
		Body: strings.Repeat("ж", 5000),
		URL:  "https://x.example/issues/abc123",
	}
	text := telegramText(msg)

	if !utf8.ValidString(text) {
		t.Errorf("truncation split a multi-byte rune: %q", text)
	}
	if utf8.RuneCountInString(text) > telegramMaxMessageLength {
		t.Errorf("text still exceeds Telegram's limit: %d runes", utf8.RuneCountInString(text))
	}
}

func TestTelegramTextWithoutURLStillTruncates(t *testing.T) {
	msg := Message{Body: strings.Repeat("x", 10000)}
	text := telegramText(msg)

	if utf8.RuneCountInString(text) > telegramMaxMessageLength {
		t.Errorf("text still exceeds Telegram's limit: %d runes", utf8.RuneCountInString(text))
	}
	if !strings.Contains(text, "[truncated]") {
		t.Error("oversized body should be marked as truncated")
	}
}

func TestTelegramFailedRequestKeepsTheBotTokenOutOfTheError(t *testing.T) {
	transport := http.DefaultTransport
	http.DefaultTransport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		return nil, errors.New("dial tcp: i/o timeout")
	})
	defer func() { http.DefaultTransport = transport }()

	token := "123456:AAHsecret-token_value"
	err := (&TelegramAdapter{BotToken: token, ChatId: "42"}).Send(context.Background(), Message{Subject: "s", Body: "b"})
	if err == nil {
		t.Fatal("Send succeeded, want the transport error")
	}
	if strings.Contains(err.Error(), token) {
		t.Errorf("error leaks the bot token: %q", err)
	}
	if want := "Telegram request failed: dial tcp: i/o timeout"; err.Error() != want {
		t.Errorf("error = %q, want %q", err, want)
	}
}

func TestTelegramRejectionIsNotRetried(t *testing.T) {
	respond := func(status int, body string) error {
		transport := http.DefaultTransport
		http.DefaultTransport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(body))}, nil
		})
		defer func() { http.DefaultTransport = transport }()
		return (&TelegramAdapter{BotToken: "123456:AAHsecret", ChatId: "42"}).Send(context.Background(), Message{Subject: "s", Body: "b"})
	}

	var permanent *outbox.PermanentError
	refusals := map[int]string{
		http.StatusBadRequest:   `{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}`,
		http.StatusUnauthorized: `{"ok":false,"error_code":401,"description":"Unauthorized"}`,
		http.StatusForbidden:    `{"ok":false,"error_code":403,"description":"Forbidden: bot was blocked by the user"}`,
		http.StatusNotFound:     `{"ok":false,"error_code":404,"description":"Not Found"}`,
	}
	for status, body := range refusals {
		if err := respond(status, body); !errors.As(err, &permanent) {
			t.Errorf("status %d = %v, want a permanent error", status, err)
		}
	}

	err := respond(http.StatusForbidden, refusals[http.StatusForbidden])
	if want := "Telegram returned 403: Forbidden: bot was blocked by the user"; err == nil || err.Error() != want {
		t.Errorf("error = %v, want %q", err, want)
	}

	err = respond(http.StatusNotFound, "<html>not found</html>")
	if !errors.As(err, &permanent) || err.Error() != "Telegram returned status 404" {
		t.Errorf("error = %v, want a permanent %q", err, "Telegram returned status 404")
	}

	for _, status := range []int{http.StatusTooManyRequests, http.StatusInternalServerError, http.StatusBadGateway} {
		err := respond(status, `{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 5"}`)
		if err == nil || errors.As(err, &permanent) {
			t.Errorf("status %d = %v, want a retryable error", status, err)
		}
	}
}
