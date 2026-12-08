package client

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
)

func TestIsCloud(t *testing.T) {
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", "")
	for url, want := range map[string]bool{
		"https://cloud.tracewayapp.com":        true,
		"https://CLOUD.tracewayapp.com/":       true,
		"https://cloud.tracewayapp.com/issues": true,
		"https://tracewayapp.com":              false,
		"https://cloud.tracewayapp.com.evil":   false,
		"https://traceway.example.com":         false,
		"http://127.0.0.1:8082":                false,
		"":                                     false,
	} {
		if got := IsCloud(url); got != want {
			t.Errorf("IsCloud(%q) = %v, want %v", url, got, want)
		}
	}
	// A local Cloud build names its own origin.
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", "http://127.0.0.1:28611")
	if !IsCloud("http://127.0.0.1:28611") || IsCloud("http://127.0.0.1:28612") || IsCloud("https://127.0.0.1:28611") {
		t.Error("TRACEWAY_CLOUD_ORIGIN must match the scheme and host exactly")
	}
}

func TestSummarizeSRE(t *testing.T) {
	var a SREAccount
	raw := `{"available":true,"enabled":true,"status":"active","paidAvailable":true,
	 "free":{"used":10,"total":30},"month":{"used":14,"limit":500,"start":"2026-12-01T00:00:00Z","end":"2027-01-01T00:00:00Z"},
	 "limit":500,"pricing":{"creditCents":10,"investigationCredits":10,"answerCredits":1},
	 "slack":{"channel":"#checkout-alerts"},
	 "working":[{"id":"r1","project":"p1","projectName":"Checkout API","issue":"1b74e1356d9e56ab","subject":"ZeroDivisionError","status":"running","phase":"verify","created":"2026-12-02T10:00:00Z"}],
	 "projects":[{"project":"p1","name":"Checkout API","repo":"acme/checkout","profile":"draft-pr"},
	             {"project":"p2","name":"Storefront web","repo":"","profile":"issue-only"}]}`
	if err := json.Unmarshal([]byte(raw), &a); err != nil {
		t.Fatal(err)
	}
	s := SummarizeSRE(7, "https://cloud.tracewayapp.com/", &a)
	if !s.On || s.State != "on" || s.FreeFixesLeft != 2 || s.MonthSpentCents != 140 || s.MonthlyMaxCents != 5000 {
		t.Errorf("summary = %+v", s)
	}
	if s.BugFixCents != 100 || s.SlackAnswerCents != 10 || s.SlackChannel != "#checkout-alerts" {
		t.Errorf("prices or Slack = %+v", s)
	}
	if len(s.Working) != 1 || s.Working[0].Step != "Testing the fix" || s.Working[0].Issue != "1b74e1356d9e56ab" {
		t.Errorf("working = %+v", s.Working)
	}
	if s.PageURL != "https://cloud.tracewayapp.com/ai-sre?organizationId=7" {
		t.Errorf("page = %s", s.PageURL)
	}
	if len(s.Projects) != 2 || !s.Projects[0].PullRequests || s.Projects[1].Repository != "" || s.Projects[1].PullRequests {
		t.Errorf("projects = %+v", s.Projects)
	}
	a.Enabled = false
	if s := SummarizeSRE(7, "", &a); s.On || s.State != "off" {
		t.Errorf("paused = %+v", s)
	}
	a.Status = ""
	if s := SummarizeSRE(7, "", &a); s.State != "not_enabled" {
		t.Errorf("never enabled = %+v", s)
	}
	// Connecting GitHub turns it on for the free bug fixes, without the add-on.
	a.Enabled, a.Status = true, "trial"
	if s := SummarizeSRE(7, "", &a); !s.On || s.State != "on" || !s.FreeOnly || s.FreeFixesLeft != 2 {
		t.Errorf("on its free bug fixes = %+v", s)
	}
	a.Free.Used = 30
	if s := SummarizeSRE(7, "", &a); s.On || s.State != "not_enabled" || s.FreeOnly {
		t.Errorf("free bug fixes used = %+v", s)
	}
}

// The writes send only the field they change: the server keeps the other, so
// setting the limit never undoes a concurrent switch off.
func TestSRE_writesSendOnlyTheirField(t *testing.T) {
	var bodies []map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/api/organizations/7/sre":
			_, _ = w.Write([]byte(`{"enabled":true,"status":"active","paidAvailable":true,"limit":500,"pricing":{"creditCents":10}}`))
		case r.Method == http.MethodPut && r.URL.Path == "/api/organizations/7/sre":
			var body map[string]any
			_ = json.NewDecoder(r.Body).Decode(&body)
			bodies = append(bodies, body)
			_, _ = w.Write([]byte(`{}`))
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	c := New(srv.URL, WithJWT("tok"))

	cents, err := c.SetSREMonthlyMax(t.Context(), 7, "p-1", 0)
	if err != nil || cents != 0 {
		t.Fatalf("SetSREMonthlyMax = %d, %v", cents, err)
	}
	if _, err := c.SwitchSRE(t.Context(), 7, "p-1", false); err != nil {
		t.Fatal(err)
	}
	want := []map[string]any{{"limit": float64(0)}, {"enabled": false}}
	if !reflect.DeepEqual(bodies, want) {
		t.Errorf("PUT bodies = %v, want %v", bodies, want)
	}
}

// A Cloud server with AI SRE switched off has none of its routes. Its 404 is
// ErrSREUnavailable, and an investigation's own 404 keeps its meaning.
func TestSRE_unavailableServer(t *testing.T) {
	available := false
	investigated := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !available {
			if strings.HasSuffix(r.URL.Path, "/investigate") {
				investigated++
			}
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/api/organizations/7/sre" {
			_, _ = w.Write([]byte(`{"enabled":true,"status":"active"}`))
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	c := New(srv.URL, WithJWT("tok"))
	ctx := t.Context()

	_, getErr := c.GetSRE(ctx, 7)
	_, listErr := c.ListSREReports(ctx, 7, PaginationParams{Page: 1, PageSize: 20})
	_, switchErr := c.SwitchSRE(ctx, 7, "p-1", true)
	_, limitErr := c.SetSREMonthlyMax(ctx, 7, "p-1", 10)
	_, investigateErr := c.InvestigateIssue(ctx, 7, "p-1", "1b74e1356d9e56ab", "req-1")
	for name, err := range map[string]error{"get": getErr, "list": listErr, "switch": switchErr, "limit": limitErr, "investigate": investigateErr} {
		if !errors.Is(err, ErrSREUnavailable) || errors.Is(err, ErrNotFound) {
			t.Errorf("%s on a server without AI SRE = %v, want ErrSREUnavailable", name, err)
		}
	}
	if investigated != 0 {
		t.Error("investigate was called on a server without AI SRE")
	}

	available = true
	if _, err := c.InvestigateIssue(ctx, 7, "p-1", "1b74e1356d9e56ab", "req-1"); !errors.Is(err, ErrNotFound) {
		t.Errorf("investigate 404 with AI SRE available = %v, want ErrNotFound", err)
	}
}

// Enabling without a card on file subscribes nothing. AI SRE is still on for
// the free bug fixes left, and off once they are used; either way the result
// points at the AI SRE page to add a card.
func TestSwitchSRE_withoutACard(t *testing.T) {
	for _, c := range []struct {
		used int
		on   bool
		says string
	}{
		{10, true, "on for its 2 free bug fixes left"},
		{30, false, "no card with Stripe yet"},
	} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			switch {
			case r.Method == http.MethodGet && r.URL.Path == "/api/organizations/7/sre":
				_, _ = fmt.Fprintf(w, `{"enabled":true,"status":"trial","paidAvailable":true,"free":{"used":%d,"total":30},"pricing":{"creditCents":10,"investigationCredits":10,"answerCredits":1}}`, c.used)
			case r.Method == http.MethodPut && r.URL.Path == "/api/organizations/7/sre":
				_, _ = w.Write([]byte(`{}`))
			case r.Method == http.MethodPost && r.URL.Path == "/api/organizations/7/sre/checkout":
				_, _ = w.Write([]byte(`{"active":false,"url":"https://cloud.example/ai-sre?organizationId=7"}`))
			default:
				http.NotFound(w, r)
			}
		}))
		got, err := New(srv.URL, WithJWT("tok")).SwitchSRE(t.Context(), 7, "p-1", true)
		srv.Close()
		if err != nil || got.On != c.on || !strings.Contains(got.Message, c.says) || got.URL == "" {
			t.Errorf("%d free credits used: %+v, %v", c.used, got, err)
		}
	}
}
