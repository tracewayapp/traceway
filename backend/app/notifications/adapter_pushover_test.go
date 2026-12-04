package notifications

import (
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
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
