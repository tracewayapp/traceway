package notifications

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/outbox"
)

type SlackAdapter struct {
	WebhookURL string `json:"webhookUrl"`
	Channel    string `json:"channel,omitempty"`
	Username   string `json:"username,omitempty"`
}

func (a *SlackAdapter) Type() string { return "slack" }

func (a *SlackAdapter) Validate() error {
	if a.WebhookURL == "" {
		return fmt.Errorf("Slack webhook URL is required")
	}
	return nil
}

func (a *SlackAdapter) Send(ctx context.Context, msg Message) error {
	color := "#2196F3"
	switch msg.Severity {
	case SeverityWarning:
		color = "#FF9800"
	case SeverityCritical:
		color = "#F44336"
	}
	if msg.Recovered {
		color = "#4CAF50"
	}

	username := a.Username
	if username == "" {
		username = "Traceway"
	}

	attachment := map[string]interface{}{
		"color":  color,
		"title":  msg.Subject,
		"text":   msg.Body,
		"footer": "Traceway Alerts",
		"ts":     time.Now().Unix(),
	}
	if isAbsoluteURL(msg.URL) {
		attachment["title_link"] = msg.URL
	}

	payload := map[string]interface{}{
		"username":    username,
		"attachments": []map[string]interface{}{attachment},
	}

	if a.Channel != "" {
		payload["channel"] = a.Channel
	}

	body, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("failed to marshal Slack payload: %w", err)
	}

	req, err := http.NewRequestWithContext(ctx, "POST", a.WebhookURL, bytes.NewReader(body))
	if err != nil {
		return fmt.Errorf("failed to create Slack request: %w", err)
	}
	req.Header.Set("Content-Type", "application/json")

	client := &http.Client{Timeout: 10 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		// The webhook URL is the credential, and a *url.Error repeats it.
		var urlErr *url.Error
		if errors.As(err, &urlErr) {
			err = urlErr.Err
		}
		return fmt.Errorf("Slack request failed: %w", err)
	}
	defer resp.Body.Close()
	detail, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	io.Copy(io.Discard, resp.Body)

	if resp.StatusCode != 200 {
		err := fmt.Errorf("Slack returned status %d%s", resp.StatusCode, slackErrorDetail(detail))
		switch resp.StatusCode {
		// Slack answers a revoked webhook, an archived channel or a refused
		// payload the same way on every retry. 429 and 5xx stay retryable.
		case http.StatusBadRequest, http.StatusForbidden, http.StatusNotFound, http.StatusGone:
			return &outbox.PermanentError{Err: err}
		}
		return err
	}

	return nil
}

var slackErrorCodeRe = regexp.MustCompile(`^[a-z_]{1,100}$`)

// slackErrorDetail renders the error code Slack gives for a refusal, e.g.
// ": no_service", so a failed delivery says why. Anything else is left out.
func slackErrorDetail(body []byte) string {
	reason := strings.TrimSpace(string(body))
	if !slackErrorCodeRe.MatchString(reason) {
		return ""
	}
	return ": " + reason
}
