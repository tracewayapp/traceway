package notifications

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/tracewayapp/traceway/backend/v2/app/outbox"
	"golang.org/x/net/http/httpguts"
	"golang.org/x/net/idna"
)

const (
	// Matches the outbox's per-attempt budget: receivers such as Google Apps Script answer only after running.
	webhookTimeout      = 30 * time.Second
	webhookMaxRedirects = 3
)

var webhookClient = &http.Client{
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

type WebhookAdapter struct {
	URL     string            `json:"url"`
	Method  string            `json:"method,omitempty"`
	Headers map[string]string `json:"headers,omitempty"`
	Secret  string            `json:"secret,omitempty"`
}

func (a *WebhookAdapter) Type() string { return "webhook" }

func (a *WebhookAdapter) Validate() error {
	if a.URL == "" {
		return fmt.Errorf("webhook URL is required")
	}
	if a.Method == "" {
		a.Method = "POST"
	}
	if _, err := a.hostOverride(); err != nil {
		return err
	}
	return nil
}

func (a *WebhookAdapter) hostOverride() (string, error) {
	var raw string
	var found bool
	for k, v := range a.Headers {
		if !strings.EqualFold(k, "Host") {
			continue
		}
		if found {
			return "", fmt.Errorf("specify Host only once in webhook headers")
		}
		raw, found = v, true
	}
	if !found {
		return "", nil
	}

	host := strings.Trim(raw, " \t")
	if host == "" {
		return "", nil
	}

	u, err := url.Parse("http://" + host)
	if err != nil || u.Host != host || u.Hostname() == "" || strings.ContainsAny(u.Hostname(), `<>"]`) {
		return "", fmt.Errorf("invalid webhook Host header")
	}
	if name := u.Hostname(); utf8.RuneCountInString(name) != len(name) {
		if strings.HasPrefix(host, "[") {
			return "", fmt.Errorf("invalid webhook Host header")
		}
		ascii, err := idna.Lookup.ToASCII(name)
		if err != nil || ascii == "" {
			return "", fmt.Errorf("invalid webhook Host header")
		}
		if port := u.Port(); port != "" {
			host = ascii + ":" + port
		} else {
			host = ascii
		}
	}
	if !httpguts.ValidHostHeader(host) {
		return "", fmt.Errorf("invalid webhook Host header")
	}
	return host, nil
}

func (a *WebhookAdapter) Send(ctx context.Context, msg Message) error {
	payload := map[string]string{
		"subject":   msg.Subject,
		"body":      msg.Body,
		"severity":  string(msg.Severity),
		"ruleType":  msg.RuleType,
		"ruleName":  msg.RuleName,
		"url":       msg.URL,
		"timestamp": time.Now().UTC().Format(time.RFC3339),
	}

	body, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("failed to marshal webhook payload: %w", err)
	}

	method := a.Method
	if method == "" {
		method = "POST"
	}

	hostOverride, err := a.hostOverride()
	if err != nil {
		return &outbox.PermanentError{Err: err}
	}

	ctx, cancel := context.WithTimeout(ctx, webhookTimeout)
	defer cancel()

	target := a.URL
	for redirects := 0; ; redirects++ {
		resp, err := a.deliver(ctx, method, target, body, hostOverride)
		if err != nil {
			return err
		}
		if resp.StatusCode >= 400 {
			err := fmt.Errorf("webhook returned status %d", resp.StatusCode)
			switch resp.StatusCode {
			// The delivery carries a snapshot of the channel, so permanent 4xx
			// rejections fail the same way on every retry. 408, 425, 429 and 5xx
			// stay retryable.
			case http.StatusBadRequest,
				http.StatusUnauthorized,
				http.StatusForbidden,
				http.StatusNotFound,
				http.StatusMethodNotAllowed,
				http.StatusGone,
				http.StatusUnprocessableEntity:
				return &outbox.PermanentError{Err: err}
			}
			return err
		}
		next := resendTarget(resp)
		if next == nil {
			return nil
		}
		if redirects == webhookMaxRedirects {
			return fmt.Errorf("webhook redirected more than %d times", webhookMaxRedirects)
		}
		target = next.String()
	}
}

func (a *WebhookAdapter) deliver(ctx context.Context, method, target string, body []byte, hostOverride string) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, target, bytes.NewReader(body))
	if err != nil {
		return nil, fmt.Errorf("failed to create webhook request: %w", err)
	}

	req.Header.Set("Content-Type", "application/json")

	if origin, err := url.Parse(a.URL); err == nil && trustedTarget(req.URL, origin) {
		if hostOverride != "" {
			req.Host = hostOverride
		}
		for k, v := range a.Headers {
			if strings.EqualFold(k, "Host") {
				continue
			}
			req.Header.Set(k, v)
		}

		if a.Secret != "" {
			mac := hmac.New(sha256.New, []byte(a.Secret))
			mac.Write(body)
			sig := hex.EncodeToString(mac.Sum(nil))
			req.Header.Set("X-Traceway-Signature", "sha256="+sig)
		}
	}

	resp, err := webhookClient.Do(req)
	if err != nil {
		// Webhook URLs often carry a token in the path or query, and a
		// *url.Error repeats the whole URL.
		var urlErr *url.Error
		if errors.As(err, &urlErr) {
			err = urlErr.Err
		}
		return nil, fmt.Errorf("webhook request failed: %w", err)
	}
	defer resp.Body.Close()
	io.Copy(io.Discard, resp.Body)

	return resp, nil
}

func resendTarget(resp *http.Response) *url.URL {
	next, err := resp.Location()
	if err != nil {
		return nil
	}
	switch resp.StatusCode {
	case http.StatusMovedPermanently, http.StatusTemporaryRedirect, http.StatusPermanentRedirect:
		return next
	case http.StatusFound, http.StatusSeeOther:
		// Anything but an https upgrade is the receiver pointing at its response (Apps Script): the payload arrived.
		from := resp.Request.URL
		if from.Scheme == "http" && next.Scheme == "https" && sameSite(next.Hostname(), from.Hostname()) {
			return next
		}
	}
	return nil
}

// trustedTarget reports whether target may see the credentials meant for
// origin: not elsewhere, and never in the clear when the channel asks for https.
func trustedTarget(target, origin *url.URL) bool {
	return sameSite(target.Hostname(), origin.Hostname()) && (target.Scheme == "https" || origin.Scheme != "https")
}

func sameSite(host, origin string) bool {
	host, origin = strings.ToLower(host), strings.ToLower(origin)
	return host == origin || strings.HasSuffix(host, "."+origin)
}
