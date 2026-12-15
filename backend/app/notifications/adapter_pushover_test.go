package notifications

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/outbox"
)

func TestPushoverPriority(t *testing.T) {
	emergency := &PushoverAdapter{UserKey: "u", AppToken: "a", Priority: 2, Retry: 60, Expire: 3600, Callback: "https://example.com/ack"}
	down := buildCheckDownMessage(&models.SyntheticCheck{Id: 7, Name: "api health"}, "timeout", "api")
	recovered := buildCheckRecoveredMessage(&models.SyntheticCheck{Id: 7, Name: "api health"}, "api")

	alert := emergency.form(down)
	if got := alert.Get("priority"); got != "2" {
		t.Errorf("alert priority = %s, want 2", got)
	}
	for _, key := range []string{"retry", "expire", "callback"} {
		if !alert.Has(key) {
			t.Errorf("alert is missing %s", key)
		}
	}

	recovery := emergency.form(recovered)
	if got := recovery.Get("priority"); got != "0" {
		t.Errorf("recovery priority = %s, want 0", got)
	}
	for _, key := range []string{"retry", "expire", "callback"} {
		if recovery.Has(key) {
			t.Errorf("recovery sets %s = %s, want it unset", key, recovery.Get(key))
		}
	}
}

func TestPushoverLimitsLongAlerts(t *testing.T) {
	adapter := &PushoverAdapter{UserKey: "u", AppToken: "a"}
	details := ExceptionDetails{
		Hash:       "0123456789abcdef",
		ErrorType:  strings.Repeat("ж", 300),
		StackTrace: strings.Repeat("at some.deeply.nested.frame()\n", 100),
	}
	form := adapter.form(buildNewErrorMessage(details, "api"))

	message, title := form.Get("message"), form.Get("title")
	if n := utf8.RuneCountInString(message); n > pushoverMaxMessageLength {
		t.Errorf("message is %d characters, want at most %d", n, pushoverMaxMessageLength)
	}
	if n := utf8.RuneCountInString(title); n > pushoverMaxTitleLength {
		t.Errorf("title is %d characters, want at most %d", n, pushoverMaxTitleLength)
	}
	if !utf8.ValidString(message) || !utf8.ValidString(title) {
		t.Error("truncation split a multi-byte character")
	}
	if !strings.HasSuffix(message, "…") || !strings.HasSuffix(title, "…") {
		t.Error("a cut message or title should end with an ellipsis")
	}
}

func TestPushoverKeepsShortAlerts(t *testing.T) {
	adapter := &PushoverAdapter{UserKey: "u", AppToken: "a"}
	msg := buildCheckDownMessage(&models.SyntheticCheck{Id: 7, Name: "api health"}, "timeout", "api")
	form := adapter.form(msg)
	if form.Get("message") != msg.Body || form.Get("title") != msg.Subject {
		t.Errorf("short alert changed: title %q, message %q", form.Get("title"), form.Get("message"))
	}
}

func TestPushoverRejectionIsNotRetried(t *testing.T) {
	respond := func(status int, body string) error {
		transport := http.DefaultTransport
		http.DefaultTransport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(body))}, nil
		})
		defer func() { http.DefaultTransport = transport }()
		return (&PushoverAdapter{UserKey: "u", AppToken: "a"}).Send(context.Background(), Message{Subject: "s", Body: "b"})
	}

	var permanent *outbox.PermanentError
	err := respond(http.StatusBadRequest, `{"status":0,"errors":["application token is invalid"]}`)
	if !errors.As(err, &permanent) || err.Error() != "Pushover returned 400: application token is invalid" {
		t.Errorf("error = %v, want a permanent rejection", err)
	}

	err = respond(http.StatusBadRequest, "<html>bad request</html>")
	if !errors.As(err, &permanent) || err.Error() != "Pushover returned status 400" {
		t.Errorf("error = %v, want a permanent %q", err, "Pushover returned status 400")
	}

	for _, status := range []int{http.StatusTooManyRequests, http.StatusInternalServerError, http.StatusBadGateway} {
		err := respond(status, `{"status":0,"errors":["try later"]}`)
		if err == nil || errors.As(err, &permanent) {
			t.Errorf("status %d = %v, want a retryable error", status, err)
		}
	}
}
