//go:build write

package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestAlertingWriteValidationAndReplacement(t *testing.T) {
	calls := 0
	srv := newTestServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if r.URL.Path != "/api/user-notification-rules" || r.Method != "PUT" || r.URL.Query().Get("projectId") == "" {
			t.Errorf("request: %s %s", r.Method, r.URL)
		}
		_, _ = w.Write([]byte(`{"high":[],"low":[]}`))
	}))
	defer srv.Close()
	seedSessionFor(t, srv.URL)
	valid := `{"high":[],"low":[]}`
	if _, stderr, err := runCmd(t, valid, "notification-chains", "replace", "--file", "-", "--yes"); err != nil {
		t.Fatalf("%v %s", err, stderr)
	}
	if calls != 1 {
		t.Fatalf("calls=%d", calls)
	}
	if _, _, err := runCmd(t, `{"high":[]}`, "notification-chains", "replace", "--file", "-", "--yes"); err == nil || calls != 1 {
		t.Fatal("invalid replacement reached server")
	}
	if _, _, err := runCmd(t, valid, "notification-chains", "replace", "--file", "-"); err == nil || calls != 1 {
		t.Fatal("unconfirmed replacement reached server")
	}
}
func TestAlertingOfflineValidation(t *testing.T) {
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	out, stderr, err := runCmd(t, `{"enabled":false}`, "contact-methods", "validate", "update", "4", "--file", "-")
	if err != nil {
		t.Fatalf("%v %s", err, stderr)
	}
	if !strings.Contains(out.String(), `"valid":true`) {
		t.Errorf("output %s", out)
	}
	if _, _, err := runCmd(t, `{"name":"Ops"}`, "teams", "validate", "create", "--organization", "../1", "--file", "-"); err == nil {
		t.Fatal("invalid organization accepted")
	}
}

func TestAlertingWriteStatusPages(t *testing.T) {
	rec := &recorded{}
	srv := newTestServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("projectId") == "" {
			t.Error("missing audit project")
		}
		rec.add(r)
		_, _ = w.Write([]byte(`{"id":9,"slug":"acme-status","isPublic":true,"checkIds":[3]}`))
	}))
	defer srv.Close()
	seedSessionFor(t, srv.URL)
	t.Cleanup(func() { flagYes = false })
	page := `{"name":"Acme status","slug":"acme-status","isPublic":true,"checkIds":[3],"description":"Availability","customDomain":""}`
	if _, stderr, err := runCmd(t, page, "status-pages", "create", "--organization", "7", "--file", "-", "--yes"); err != nil {
		t.Fatalf("create: %v %s", err, stderr)
	}
	if len(rec.calls) != 1 || rec.calls[0] != "POST /api/organizations/7/status-pages" || rec.body["slug"] != "acme-status" {
		t.Fatalf("create wire: %v %v", rec.calls, rec.body)
	}
	update := `{"name":"Acme status","slug":"acme-status-updated","isPublic":false,"checkIds":[3,4],"expectedUpdatedAt":"2026-01-01T00:00:00.123456Z"}`
	if _, stderr, err := runCmd(t, update, "status-pages", "update", "9", "--organization", "7", "--file", "-", "--yes"); err != nil {
		t.Fatalf("update: %v %s", err, stderr)
	}
	if len(rec.calls) != 2 || rec.calls[1] != "PUT /api/organizations/7/status-pages/9" || rec.body["checkIds"] == nil || rec.body["expectedUpdatedAt"] != "2026-01-01T00:00:00.123456Z" {
		t.Fatalf("update wire: %v %v", rec.calls, rec.body)
	}
	if _, _, err := runCmd(t, "", "status-pages", "delete", "9", "--organization", "7"); err == nil || len(rec.calls) != 2 {
		t.Fatal("unconfirmed deletion reached the server")
	}
	if _, stderr, err := runCmd(t, "", "status-pages", "delete", "9", "--organization", "7", "--yes"); err != nil {
		t.Fatalf("delete: %v %s", err, stderr)
	}
	if len(rec.calls) != 3 || rec.calls[2] != "DELETE /api/organizations/7/status-pages/9" {
		t.Fatalf("delete wire: %v", rec.calls)
	}
}

func TestStatusPageMutationNotes(t *testing.T) {
	if notes := statusPageMutationNotes("delete", nil); notes != "; this permanently deletes the page's manual incidents and their timeline updates. Monitor incidents are kept" {
		t.Errorf("delete notes: %s", notes)
	}
	public := statusPageMutationNotes("create", json.RawMessage(`{"name":"Acme status","slug":" Acme-Status ","isPublic":true,"checkIds":[3],"customDomain":" Status.Acme.com "}`))
	if public != "; this page is PUBLIC at /status/acme-status with custom domain status.acme.com" {
		t.Errorf("public create notes: %s", public)
	}
	private := statusPageMutationNotes("update", json.RawMessage(`{"name":"Acme status","slug":"acme-status","checkIds":[3]}`))
	if private != "; the page is private: without isPublic true its public address answers 404; changing slug or customDomain changes the page's public address" {
		t.Errorf("private update notes: %s", private)
	}
}
