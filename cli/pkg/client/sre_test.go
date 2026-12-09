package client

import (
	"encoding/json"
	"errors"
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

// Each command is one request: Cloud works the status out, and each write
// sends only its own field, so setting the limit never undoes a concurrent
// switch off.
func TestSRE_eachCallIsOneRequest(t *testing.T) {
	var calls []string
	var bodies []map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls = append(calls, r.Method+" "+r.URL.RequestURI())
		w.Header().Set("Content-Type", "application/json")
		if r.Method != http.MethodGet {
			var body map[string]any
			_ = json.NewDecoder(r.Body).Decode(&body)
			bodies = append(bodies, body)
		}
		switch r.Method + " " + r.URL.Path {
		case "GET /api/organizations/7/sre/status":
			_, _ = w.Write([]byte(`{"organizationId":7,"on":true,"state":"on","freeOnly":true,"freeFixesLeft":2,"working":[{"issue":"1b74e1356d9e56ab","step":"Testing the fix"}],"pageUrl":"https://cloud.example/ai-sre?organizationId=7"}`))
		case "PUT /api/organizations/7/sre":
			_, _ = w.Write([]byte(`{"ok":true,"monthlyMaxCents":1230}`))
		case "POST /api/organizations/7/sre/switch":
			_, _ = w.Write([]byte(`{"on":true,"message":"The AI SRE agent is on for its 2 free bug fixes left.","url":"https://cloud.example/ai-sre?organizationId=7"}`))
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	c := New(srv.URL, WithJWT("tok"))
	ctx := t.Context()

	s, err := c.GetSREStatus(ctx, 7)
	if err != nil || !s.On || !s.FreeOnly || s.FreeFixesLeft != 2 || len(s.Working) != 1 || s.Working[0].Step != "Testing the fix" || s.PageURL == "" {
		t.Fatalf("GetSREStatus = %+v, %v", s, err)
	}
	// $12.39 is sent as cents; the answer is what Cloud stored.
	cents, err := c.SetSREMonthlyMax(ctx, 7, "p-1", 12.39)
	if err != nil || cents != 1230 {
		t.Fatalf("SetSREMonthlyMax = %d, %v", cents, err)
	}
	if _, err := c.SetSREMonthlyMax(ctx, 7, "p-1", 0.29); err != nil {
		t.Fatal(err)
	}
	got, err := c.SwitchSRE(ctx, 7, "p-1", true)
	if err != nil || !got.On || !strings.Contains(got.Message, "2 free bug fixes") || got.URL == "" {
		t.Fatalf("SwitchSRE = %+v, %v", got, err)
	}
	wantCalls := []string{
		"GET /api/organizations/7/sre/status",
		"PUT /api/organizations/7/sre?projectId=p-1",
		"PUT /api/organizations/7/sre?projectId=p-1",
		"POST /api/organizations/7/sre/switch?projectId=p-1",
	}
	if !reflect.DeepEqual(calls, wantCalls) {
		t.Errorf("calls = %v, want %v", calls, wantCalls)
	}
	wantBodies := []map[string]any{{"monthlyMaxCents": float64(1239)}, {"monthlyMaxCents": float64(29)}, {"enabled": true}}
	if !reflect.DeepEqual(bodies, wantBodies) {
		t.Errorf("bodies = %v, want %v", bodies, wantBodies)
	}
}

// A Cloud server with AI SRE switched off has none of its routes: their 404
// is ErrSREUnavailable. Cloud refuses an investigation it does not take with a
// 422 and the reason, which stays the server's.
func TestSRE_unavailableServer(t *testing.T) {
	available := false
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !available {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusUnprocessableEntity)
		_, _ = w.Write([]byte(`{"error":"Connect a repository for this project first on the AI SRE page"}`))
	}))
	defer srv.Close()
	c := New(srv.URL, WithJWT("tok"))
	ctx := t.Context()

	_, getErr := c.GetSREStatus(ctx, 7)
	_, listErr := c.ListSREReports(ctx, 7, PaginationParams{Page: 1, PageSize: 20})
	_, switchErr := c.SwitchSRE(ctx, 7, "p-1", true)
	_, limitErr := c.SetSREMonthlyMax(ctx, 7, "p-1", 10)
	_, investigateErr := c.InvestigateIssue(ctx, 7, "p-1", "1b74e1356d9e56ab", "req-1")
	for name, err := range map[string]error{"status": getErr, "list": listErr, "switch": switchErr, "limit": limitErr, "investigate": investigateErr} {
		if !errors.Is(err, ErrSREUnavailable) || errors.Is(err, ErrNotFound) {
			t.Errorf("%s on a server without AI SRE = %v, want ErrSREUnavailable", name, err)
		}
	}

	available = true
	_, err := c.InvestigateIssue(ctx, 7, "p-1", "1b74e1356d9e56ab", "req-1")
	var apiErr *APIError
	if errors.Is(err, ErrSREUnavailable) || !errors.As(err, &apiErr) || apiErr.StatusCode != http.StatusUnprocessableEntity || !strings.Contains(apiErr.Error(), "Connect a repository") {
		t.Errorf("investigate refused by Cloud = %v, want its 422 and reason", err)
	}
}
