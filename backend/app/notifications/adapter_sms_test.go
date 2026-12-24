package notifications

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/outbox"
)

func TestSmsValidateE164(t *testing.T) {
	cases := []struct {
		number string
		valid  bool
	}{
		{"+12025550123", true},
		{"+381641234567", true},
		{"+4915112345678", true},
		{"12025550123", false},
		{"+0123456", false},
		{"+1", false},
		{"+1202555012345678901", false},
		{"+1 202 555 0123", false},
		{"", false},
	}
	for _, tc := range cases {
		adapter := &SmsAdapter{PhoneNumber: tc.number}
		err := adapter.Validate()
		if tc.valid && err != nil {
			t.Errorf("%q should validate, got %v", tc.number, err)
		}
		if !tc.valid && err == nil {
			t.Errorf("%q should be rejected", tc.number)
		}
	}
}

func TestSmsTextComposition(t *testing.T) {
	msg := Message{Subject: "Error rate breached on checkout-api", Severity: SeverityCritical, URL: "https://x.example/ack/twk_abc"}
	text := smsText(msg)
	if !strings.HasPrefix(text, "[Traceway CRITICAL] ") {
		t.Errorf("missing severity tag: %q", text)
	}
	if !strings.Contains(text, "Ack: https://x.example/ack/twk_abc") {
		t.Errorf("missing ack link: %q", text)
	}

	long := Message{Subject: strings.Repeat("x", 300), Severity: SeverityInfo, URL: "https://x.example/ack/twk_abc"}
	longText := smsText(long)
	if !strings.Contains(longText, "…") {
		t.Errorf("long subject should be truncated: %d chars", len(longText))
	}
	if !strings.Contains(longText, "twk_abc") {
		t.Error("truncation must never eat the ack link")
	}

	multibyte := Message{Subject: strings.Repeat("ж", 120), Severity: SeverityInfo}
	multibyteText := smsText(multibyte)
	if !utf8.ValidString(multibyteText) {
		t.Errorf("truncation split a multi-byte rune: %q", multibyteText)
	}
	if !strings.Contains(multibyteText, "…") {
		t.Error("multi-byte subject should be truncated")
	}
}

func TestMaskPhoneNumber(t *testing.T) {
	cases := map[string]string{
		"+12025550123":  "***0123",
		"+381641234567": "***4567",
		"+1":            "***",
		"":              "***",
	}
	for number, want := range cases {
		if got := MaskPhoneNumber(number); got != want {
			t.Errorf("MaskPhoneNumber(%q) = %q, want %q", number, got, want)
		}
	}
}

// Without Twilio credentials SMS is never offered, so a delivery can only
// reach Send if it was queued before the credentials were removed. It must
// fail rather than report a success the phone never saw, and it must not leak
// the full number into the error.
func TestSmsSendFailsWithoutTwilio(t *testing.T) {
	if config.Config == nil {
		config.Init(config.LoadFromEnv())
	}
	if config.Config.TwilioEnabled() {
		t.Skip("Twilio configured in this environment")
	}
	adapter := &SmsAdapter{PhoneNumber: "+12025550123"}
	err := adapter.Send(context.Background(), Message{Subject: "s", Severity: SeverityInfo})
	if err == nil {
		t.Fatal("send without Twilio credentials must fail, not silently succeed")
	}
	if strings.Contains(err.Error(), "+12025550123") {
		t.Errorf("error must not contain the full phone number: %v", err)
	}
}

func TestTwilioEnabledRequiresSender(t *testing.T) {
	cases := []struct {
		name string
		cfg  config.Cfg
		want bool
	}{
		{"nothing set", config.Cfg{}, false},
		{"credentials without a sender", config.Cfg{TwilioAccountSID: "AC", TwilioAuthToken: "t"}, false},
		{"sender without credentials", config.Cfg{TwilioFromNumber: "+12025550123"}, false},
		{"credentials with from number", config.Cfg{TwilioAccountSID: "AC", TwilioAuthToken: "t", TwilioFromNumber: "+12025550123"}, true},
		{"credentials with messaging service", config.Cfg{TwilioAccountSID: "AC", TwilioAuthToken: "t", TwilioMessagingServiceSID: "MG"}, true},
	}
	for _, tc := range cases {
		if got := tc.cfg.TwilioEnabled(); got != tc.want {
			t.Errorf("%s: TwilioEnabled() = %v, want %v", tc.name, got, tc.want)
		}
	}
}

func TestSmsRejectionIsNotRetried(t *testing.T) {
	prev := config.Config
	t.Cleanup(func() { config.Config = prev })
	config.Config = &config.Cfg{TwilioAccountSID: "AC123", TwilioAuthToken: "t", TwilioFromNumber: "+12025550100"}

	respond := func(status int, body string) error {
		transport := http.DefaultTransport
		http.DefaultTransport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(body))}, nil
		})
		defer func() { http.DefaultTransport = transport }()
		return (&SmsAdapter{PhoneNumber: "+12025550123"}).Send(context.Background(), Message{Subject: "s", Severity: SeverityCritical})
	}

	var permanent *outbox.PermanentError
	refusals := []string{
		`{"code":21211,"message":"Invalid 'To' Phone Number: +12025550123","status":400}`,
		`{"code":21614,"message":"'To' number +12025550123 is not a valid mobile number","status":400}`,
		`{"code":21610,"message":"Attempt to send to unsubscribed recipient","status":400}`,
	}
	for _, body := range refusals {
		if err := respond(http.StatusBadRequest, body); !errors.As(err, &permanent) {
			t.Errorf("400 %s = %v, want a permanent error", body, err)
		}
	}

	err := respond(http.StatusBadRequest, refusals[0])
	if want := "twilio returned 400 (code 21211): Invalid 'To' Phone Number: ***0123"; err == nil || err.Error() != want {
		t.Errorf("error = %v, want %q", err, want)
	}

	retryable := []struct {
		status int
		body   string
	}{
		{http.StatusBadRequest, `{"code":21611,"message":"This 'From' number has exceeded the maximum number of queued messages","status":400}`},
		{http.StatusBadRequest, `{"code":21212,"message":"Invalid 'From' Phone Number","status":400}`},
		{http.StatusBadRequest, `{"code":21606,"message":"The 'From' phone number is not a valid, SMS-capable inbound phone number","status":400}`},
		{http.StatusBadRequest, `{"code":21703,"message":"The Messaging Service does not have a phone number available to send a message","status":400}`},
		{http.StatusBadRequest, `{"code":21408,"message":"Permission to send an SMS has not been enabled for the region","status":400}`},
		{http.StatusBadRequest, `{"code":21608,"message":"The number +12025550123 is unverified","status":400}`},
		{http.StatusBadRequest, `{"code":14107,"message":"SMS send rate limit exceeded","status":400}`},
		{http.StatusBadRequest, `<html>bad request</html>`},
		{http.StatusUnauthorized, `{"code":20003,"message":"Authenticate","status":401}`},
		{http.StatusNotFound, `{"code":20404,"message":"The requested resource was not found","status":404}`},
		{http.StatusTooManyRequests, `{"code":20429,"message":"Too Many Requests","status":429}`},
		{http.StatusInternalServerError, `{"code":20500,"message":"Internal Server Error","status":500}`},
		{http.StatusBadGateway, "upstream"},
	}
	for _, tc := range retryable {
		if err := respond(tc.status, tc.body); err == nil || errors.As(err, &permanent) {
			t.Errorf("status %d %s = %v, want a retryable error", tc.status, tc.body, err)
		}
	}
}
