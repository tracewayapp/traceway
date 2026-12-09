//go:build write

package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

// AI SRE is part of Traceway Cloud: on any other instance the commands are
// hidden and refuse without calling the server.
func TestSRE_refusesAnInstanceThatIsNotCloud(t *testing.T) {
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", "")
	srv := newTestServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		t.Errorf("no call expected, got %s", r.URL.Path)
	}))
	defer srv.Close()
	seedSessionFor(t, srv.URL)

	_, stderr, err := runCmd(t, "", "sre", "status", "--output", "json")
	if err == nil || !strings.Contains(stderr.String(), "not_available") || !strings.Contains(stderr.String(), "cloud.tracewayapp.com") {
		t.Fatalf("err = %v, stderr = %s", err, stderr.String())
	}
	if cmd := newRootCmd(); func() bool {
		for _, c := range cmd.Commands() {
			if c.Name() == "sre" {
				return !c.Hidden
			}
		}
		return false
	}() {
		t.Error("the sre commands are listed for an instance that is not Cloud")
	}
}

// The commands show what Cloud answers: the status as Cloud works it out, and
// Cloud's reason when it refuses an investigation.
func TestSRE_statusAndInvestigateOnCloud(t *testing.T) {
	var investigated map[string]any
	var query string
	refuse := false
	srv := newTestServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/api/projects":
			_, _ = w.Write([]byte(`[{"id":"proj-1","name":"Checkout API","organizationId":7}]`))
		case "/api/organizations/7/sre/status":
			_, _ = w.Write([]byte(`{"organizationId":7,"on":true,"state":"on","freeFixesLeft":2,
			 "monthSpentCents":140,"monthlyMaxCents":5000,"monthResets":"2027-01-01T00:00:00Z","bugFixCents":100,"slackAnswerCents":10,
			 "projects":[{"projectId":"proj-1","name":"Checkout API","repository":"acme/checkout","pullRequests":true}],
			 "working":[{"issue":"1b74e1356d9e56ab","subject":"ZeroDivisionError","projectName":"Checkout API","step":"Testing the fix","started":"2026-12-02T10:00:00Z"}],
			 "pageUrl":"https://cloud.example/ai-sre?organizationId=7"}`))
		case "/api/organizations/7/sre/projects/proj-1/investigate":
			if refuse {
				w.WriteHeader(http.StatusUnprocessableEntity)
				_, _ = w.Write([]byte(`{"error":"Connect a repository for this project first on the AI SRE page"}`))
				return
			}
			query = r.URL.RawQuery
			_ = json.NewDecoder(r.Body).Decode(&investigated)
			w.WriteHeader(http.StatusAccepted)
			_, _ = w.Write([]byte(`{"id":"run-1"}`))
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", srv.URL)
	seedSessionFor(t, srv.URL)
	t.Cleanup(func() { flagYes = false })

	stdout, stderr, err := runCmd(t, "", "sre", "status", "--output", "table")
	if err != nil {
		t.Fatalf("status: %v %s", err, stderr.String())
	}
	for _, want := range []string{"AI SRE: on", "$1.40 of $50.00, resets Jan 1", "Free bug fixes left: 2", "$1.00 per bug fix", "Testing the fix: ZeroDivisionError in Checkout API", "Checkout API → acme/checkout (pull requests)", "/ai-sre?organizationId=7"} {
		if !strings.Contains(stdout.String(), want) {
			t.Errorf("status lacks %q:\n%s", want, stdout.String())
		}
	}

	if _, _, err := runCmd(t, "", "sre", "investigate", "--yes", "not-a-hash"); err == nil {
		t.Error("a malformed hash is refused")
	}
	stdout, stderr, err = runCmd(t, "", "sre", "investigate", "--yes", "--output", "json", "1B74E1356D9E56AB")
	if err != nil {
		t.Fatalf("investigate: %v %s", err, stderr.String())
	}
	if investigated["issue"] != "1b74e1356d9e56ab" || query != "projectId=proj-1" {
		t.Errorf("investigate sent %v ?%s", investigated, query)
	}
	var out map[string]any
	if err := json.Unmarshal(stdout.Bytes(), &out); err != nil || out["investigationId"] != "run-1" {
		t.Errorf("output = %s", stdout.String())
	}

	refuse = true
	if _, stderr, err := runCmd(t, "", "sre", "investigate", "--yes", "--output", "json", "1b74e1356d9e56ab"); err == nil || !strings.Contains(stderr.String(), "Connect a repository for this project first") {
		t.Errorf("a refused investigation: err = %v, stderr = %s", err, stderr.String())
	}
}

// Arguments are checked before any call, and the refusal says why on stderr
// (the root command silences cobra's own error printing).
func TestSRE_usageErrorsAreRendered(t *testing.T) {
	srv := newTestServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		t.Errorf("no call expected, got %s", r.URL.Path)
	}))
	defer srv.Close()
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", srv.URL)
	seedSessionFor(t, srv.URL)

	for _, tc := range []struct {
		args []string
		want string
	}{
		{[]string{"sre", "reports", "--page", "0"}, "--page must be 1 or more"},
		{[]string{"sre", "reports", "--page-size", "101"}, "--page-size 1 to 100"},
		{[]string{"sre", "investigate", "--yes", "xyz"}, "16 hex characters"},
		{[]string{"sre", "limit", "--yes", "abc"}, "dollar amount from 0 to 100000"},
		{[]string{"sre", "limit", "--yes", "NaN"}, "dollar amount from 0 to 100000"},
		{[]string{"sre", "limit", "--yes", "Inf"}, "dollar amount from 0 to 100000"},
	} {
		_, stderr, err := runCmd(t, "", append(tc.args, "--output", "json")...)
		if err == nil || !strings.Contains(stderr.String(), "usage_error") || !strings.Contains(stderr.String(), tc.want) {
			t.Errorf("%v: err = %v, stderr = %q, want a usage_error saying %q", tc.args, err, stderr.String(), tc.want)
		}
	}
}

// A Cloud server with AI SRE switched off answers 404 on every AI SRE route:
// each command says AI SRE is not available, and never blames the project's
// repository.
func TestSRE_switchedOffOnTheServer(t *testing.T) {
	srv := newTestServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/projects" {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`[{"id":"proj-1","name":"Checkout API","organizationId":7}]`))
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", srv.URL)
	seedSessionFor(t, srv.URL)

	for _, args := range [][]string{
		{"sre", "status"},
		{"sre", "reports"},
		{"sre", "enable", "--yes"},
		{"sre", "disable", "--yes"},
		{"sre", "limit", "--yes", "25"},
		{"sre", "investigate", "--yes", "1b74e1356d9e56ab"},
	} {
		_, stderr, err := runCmd(t, "", append(args, "--output", "json")...)
		if err == nil || !strings.Contains(stderr.String(), "not_available") || !strings.Contains(stderr.String(), "AI SRE is not available on this server") {
			t.Errorf("%v: err = %v, stderr = %q", args, err, stderr.String())
		}
		if strings.Contains(stderr.String(), "repository") {
			t.Errorf("%v blames the repository: %q", args, stderr.String())
		}
	}
}
