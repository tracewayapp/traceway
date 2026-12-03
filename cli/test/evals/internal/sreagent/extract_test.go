package sreagent

import (
	"reflect"
	"strings"
	"testing"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/answer"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// TestExtractAnswer: the same cases as the agent's own test.
func TestExtractAnswer(t *testing.T) {
	want := map[string]any{"category": "database", "note": "a {b}"}
	for _, text := range []string{
		"I ran `jq '.data[] | {hash: .h}'`. Here it is:\n```json\n{\"category\": \"database\", \"note\": \"a {b}\"}\n```",
		"{\"category\": \"database\", \"note\": \"a {b}\"}\n\nAlso: {\"x\": 1} and `{y}`",
		"```json\n{\"category\": \"database\", \"note\": \"a {b}\"}\n```",
	} {
		if got := ExtractAnswer(text, []string{"category"}); !reflect.DeepEqual(got, want) {
			t.Errorf("%q: got %v", text, got)
		}
	}
	if got := ExtractAnswer("{\"note\": \"line one\nline two\"}", []string{"note"}); got["note"] != "line one\nline two" {
		t.Errorf("raw line break: got %v", got)
	}
	if got := ExtractAnswer("{\"category\": \"say \"hi\"\"}", []string{"category"}); got != nil {
		t.Errorf("an unescaped quote is not an answer: got %v", got)
	}
	// A report with a fence of its own and a raw line break: the fenced
	// block is cut short, and the nested locus alone must not pass for the
	// answer.
	text := "Done.\n```json\n{\"category\": \"database\", \"locus\": {\"span\": \"x\"}, \"report\": \"see\n```sql\nSELECT 1\n```\"}\n```"
	if got := ExtractAnswer(text, []string{"category", "report"}); got["category"] != "database" {
		t.Errorf("fence inside the report: got %v", got)
	}
	if got := ExtractAnswer("{\"category\": \"a \"b\" c\", \"locus\": {\"span\": \"x\"}}", []string{"category"}); got != nil {
		t.Errorf("a broken answer must not yield its nested object: got %v", got)
	}
}

func TestRecoverAnswer(t *testing.T) {
	run := &record.Run{StopReason: record.StopNoSubmit, FinalText: "Done.\n```json\n{\"category\": \"database\", \"fix\": null}\n```"}
	if !RecoverAnswer(run, answer.Perf) || run.StopReason != record.StopSubmitted || run.Submission["category"] != "database" {
		t.Fatalf("not recovered: %+v", run)
	}
	if _, ok := run.Submission["fix"]; ok {
		t.Error("a null member must be dropped")
	}
	if RecoverAnswer(&record.Run{StopReason: record.StopBudget, FinalText: "{\"a\": 1}"}, answer.Perf) {
		t.Error("only a run without an answer is recovered")
	}
}

// TestClaudeForm: OpenCode's file tools read like Claude Code's.
func TestClaudeForm(t *testing.T) {
	e := claudeForm(Event{Name: "read", ToolName: "read", Input: []byte(`{"filePath":"/w/repo/a.go","offset":3}`)})
	if e.Name != "Read" || e.ToolName != "Read" || !strings.Contains(string(e.Input), `"file_path":"/w/repo/a.go"`) || strings.Contains(string(e.Input), "filePath") {
		t.Fatalf("read: %+v %s", e, e.Input)
	}
	if got := claudeForm(Event{Name: "shell", ToolName: "bash", Input: []byte(`{"command":"ls"}`)}); got.Name != "shell" {
		t.Errorf("a shell call stays a shell call: %+v", got)
	}
	if got := claudeForm(Event{Name: "Read", ToolName: "Read"}); got.Name != "Read" {
		t.Errorf("a Claude Code call is left alone: %+v", got)
	}
}

// TestReviewFixes: cases from the PR review.
func TestReviewFixes(t *testing.T) {
	if containsWords("traceway monitors show 420 -o json", "traceway monitors show 42") {
		t.Error("show 42 must not match show 420")
	}
	if !containsWords("traceway monitors show 42 -o json > x.json", "traceway monitors show 42") {
		t.Error("the same command with more flags still matches")
	}
	if got := ExtractAnswer("Answer:\n```json\n{\"category\": \"database\"}\n```\nAn example item:\n```json\n{\"span\": \"x\"}\n```", []string{"category"}); got["category"] != "database" {
		t.Errorf("a trailing example fence is not the answer: %v", got)
	}
	if readsAt("ls /job/plugin/skills/traceway/SKILL.md", 3) || !readsAt("head -n 50 /job/plugin/skills/traceway/SKILL.md", 14) {
		t.Error("only a command that prints the file reads the skill")
	}
}
