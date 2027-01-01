package browserexec

import (
	"encoding/json"
	"strings"
	"testing"
	"unicode/utf8"
)

func TestParseReportPassed(t *testing.T) {
	report := `{
		"suites": [{
			"specs": [{
				"title": "page loads",
				"ok": true,
				"tests": [{"results": [{"status": "passed", "duration": 812}]}]
			}]
		}],
		"stats": {"duration": 950, "expected": 1, "unexpected": 0}
	}`
	summary, err := parseReport([]byte(report))
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	if !summary.passed || summary.errorMsg != "" {
		t.Fatalf("expected pass, got %+v", summary)
	}
	if summary.durationMs != 950 {
		t.Errorf("duration = %f, want 950", summary.durationMs)
	}
}

func TestParseReportFailureWithScreenshot(t *testing.T) {
	report := `{
		"suites": [{
			"suites": [{
				"specs": [{
					"title": "login works",
					"ok": false,
					"tests": [{"results": [{
						"status": "failed",
						"duration": 3000,
						"error": {"message": "\u001b[31mexpect(locator).toContainText\u001b[0m failed"},
						"attachments": [
							{"name": "trace", "contentType": "application/zip", "path": "/tmp/x/trace.zip"},
							{"name": "screenshot", "contentType": "image/png", "path": "/tmp/x/test-failed-1.png"}
						]
					}]}]
				}]
			}]
		}],
		"stats": {"duration": 3200}
	}`
	summary, err := parseReport([]byte(report))
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	if summary.passed {
		t.Fatal("expected failure")
	}
	if !strings.HasPrefix(summary.errorMsg, "login works: ") || strings.Contains(summary.errorMsg, "\x1b") {
		t.Errorf("error message not prefixed/ANSI-stripped: %q", summary.errorMsg)
	}
	if summary.screenshotPath != "/tmp/x/test-failed-1.png" {
		t.Errorf("screenshot path = %q", summary.screenshotPath)
	}
}

func TestParseReportNoTests(t *testing.T) {
	summary, err := parseReport([]byte(`{"suites": [], "errors": [{"message": "SyntaxError: unexpected token"}], "stats": {"duration": 12}}`))
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	if summary.passed {
		t.Fatal("a report with no tests must not pass")
	}
	if !strings.Contains(summary.errorMsg, "SyntaxError") {
		t.Errorf("expected the top-level error surfaced, got %q", summary.errorMsg)
	}
}

// Postgres rejects invalid UTF-8, so a split character would fail the insert
// of the incident and roll back the whole run.
func TestErrorMessageTruncationKeepsValidUTF8(t *testing.T) {
	long := "x" + strings.Repeat("é", 1500)
	want := "x" + strings.Repeat("é", 999)
	message, err := json.Marshal(long)
	if err != nil {
		t.Fatal(err)
	}

	for name, report := range map[string]string{
		"test error":   `{"suites": [{"specs": [{"title": "t", "tests": [{"results": [{"status": "failed", "error": {"message": ` + string(message) + `}}]}]}]}]}`,
		"report error": `{"errors": [{"message": ` + string(message) + `}]}`,
	} {
		summary, err := parseReport([]byte(report))
		if err != nil {
			t.Fatalf("%s: parse: %v", name, err)
		}
		if !utf8.ValidString(summary.errorMsg) || !strings.HasSuffix(summary.errorMsg, want) {
			t.Errorf("%s: message ends in %q, valid UTF-8 = %t", name, summary.errorMsg[len(summary.errorMsg)-4:], utf8.ValidString(summary.errorMsg))
		}
	}

	if got := firstOutputLines(long, 5); got != want {
		t.Errorf("long output: message ends in %q, valid UTF-8 = %t", got[len(got)-4:], utf8.ValidString(got))
	}
	// Run keeps the last maxOutputBytes of the output, which can start mid-character.
	if got := firstOutputLines("é failed"[1:], 5); got != " failed" {
		t.Errorf("output cut at the start: message = %q", got)
	}
}

func TestValidateMissingHarness(t *testing.T) {
	if err := Validate(t.TempDir()); err == nil {
		t.Fatal("expected an error for an empty harness dir")
	}
}
