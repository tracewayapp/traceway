package sreagent

import (
	"encoding/json"
	"slices"
	"testing"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/answer"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/ops"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// walk visits every object schema under node.
func walk(node map[string]any, visit func(map[string]any)) {
	visit(node)
	if items, ok := node["items"].(map[string]any); ok {
		walk(items, visit)
	}
	if props, ok := node["properties"].(map[string]any); ok {
		for _, p := range props {
			if child, ok := p.(map[string]any); ok {
				walk(child, visit)
			}
		}
	}
}

// TestAnswerSchemaIsStrict: Codex structured output refuses a schema in
// which an object leaves a property optional or allows others.
func TestAnswerSchemaIsStrict(t *testing.T) {
	for _, kind := range []string{answer.Perf, answer.Debug, answer.Finish} {
		schema := AnswerSchema(kind)
		walk(schema, func(n map[string]any) {
			props, ok := n["properties"].(map[string]any)
			if !ok {
				return
			}
			if n["additionalProperties"] != false {
				t.Errorf("%s: an object allows additional properties: %v", kind, n)
			}
			req, _ := n["required"].([]any)
			if len(req) != len(props) {
				t.Errorf("%s: %d properties, %d required: %v", kind, len(props), len(req), req)
			}
			if _, ok := n["minItems"]; ok {
				t.Errorf("%s: minItems is not supported", kind)
			}
		})
		if kind == answer.Finish {
			continue
		}
		props := schema["properties"].(map[string]any)
		ev := props["evidence"].(map[string]any)["items"].(map[string]any)
		evProps := ev["properties"].(map[string]any)
		if _, ok := evProps["call_id"]; ok {
			t.Errorf("%s: evidence still asks for a call id", kind)
		}
		if evProps["command"].(map[string]any)["type"] != "string" {
			t.Errorf("%s: evidence.command must be a required string, got %v", kind, evProps["command"])
		}
	}
	perf := AnswerSchema(answer.Perf)["properties"].(map[string]any)
	// Required stays plain, optional becomes nullable, an optional enum
	// accepts null as a value too.
	if perf["fix"].(map[string]any)["type"] != "string" {
		t.Errorf("fix was required and must stay a plain string: %v", perf["fix"])
	}
	host := perf["locus"].(map[string]any)["properties"].(map[string]any)["host"].(map[string]any)
	if !slices.Equal(host["type"].([]any), []any{"string", "null"}) {
		t.Errorf("locus.host must be nullable: %v", host)
	}
	onset := perf["onset"].(map[string]any)["type"].([]any)
	if len(onset) != 2 {
		t.Errorf("onset was nullable already and must not gain a second null: %v", onset)
	}
	ruled := perf["ruled_out"].(map[string]any)
	if !slices.Contains(ruled["type"].([]any), any("null")) {
		t.Errorf("ruled_out is optional and must be nullable: %v", ruled["type"])
	}
	cmd := ruled["items"].(map[string]any)["properties"].(map[string]any)["command"].(map[string]any)
	if !slices.Contains(cmd["type"].([]any), any("null")) {
		t.Errorf("ruled_out.command was an optional call_id and must be nullable: %v", cmd)
	}
}

func TestDropNulls(t *testing.T) {
	var v map[string]any
	_ = json.Unmarshal([]byte(`{"onset":null,"locus":{"endpoint":"GET /a","host":null},"ruled_out":[{"reason":"x","command":null}],"fix":"f"}`), &v)
	dropNulls(v)
	raw, _ := json.Marshal(v)
	if got, want := string(raw), `{"fix":"f","locus":{"endpoint":"GET /a"},"ruled_out":[{"reason":"x"}]}`; got != want {
		t.Fatalf("got %s, want %s", got, want)
	}
}

func TestUnwrapShell(t *testing.T) {
	for in, want := range map[string]string{
		`/bin/bash -lc 'cat app.txt'`: "cat app.txt",
		`/bin/bash -lc ls`:            "ls",
		`/bin/bash -lc "traceway endpoints show abc --recorded-at 2026-01-01T00:00:00Z -o json | jq '.spans[0]'"`: `traceway endpoints show abc --recorded-at 2026-01-01T00:00:00Z -o json | jq '.spans[0]'`,
		`sh -c 'git log -3'`: "git log -3",
		// Not a wrapper: left as written.
		`traceway endpoints list --since 24h`: "traceway endpoints list --since 24h",
		`bash script.sh arg`:                  "bash script.sh arg",
		`bash -lc 'a' > out.txt`:              "bash -lc 'a' > out.txt",
		`echo "unterminated`:                  `echo "unterminated`,
	} {
		if got := unwrapShell(in); got != want {
			t.Errorf("unwrapShell(%q) = %q, want %q", in, got, want)
		}
	}
}

func shellCall(id, command string, ok bool, argvs ...[]string) *record.Call {
	args, _ := json.Marshal(map[string]string{"command": command})
	c := &record.Call{ID: id, Tool: "shell", Args: args, OK: ok}
	for _, a := range argvs {
		c.Ops = append(c.Ops, record.OpRecord{Argv: a, OK: ok})
	}
	return c
}

func TestResolveCitations(t *testing.T) {
	calls := []*record.Call{
		shellCall("c01", "traceway endpoints list --since 24h -o json > /scratch/evidence/1.json", true, []string{"endpoints", "list", "--since", "24h", "-o", "json"}),
		shellCall("c02", `traceway endpoints show abc --recorded-at 2026-12-02T11:11:11Z -o json | jq '.spans | length'`, true, []string{"endpoints", "show", "abc", "--recorded-at", "2026-12-02T11:11:11Z", "-o", "json"}),
		shellCall("c03", "traceway metrics query --name system.cpu.utilization --since 24h -o json", false, []string{"metrics", "query", "--name", "system.cpu.utilization", "--since", "24h", "-o", "json"}),
		shellCall("c04", "traceway metrics query --name system.cpu.utilization --since 24h -o json", true, []string{"metrics", "query", "--name", "system.cpu.utilization", "--since", "24h", "-o", "json"}),
		shellCall("c05", "rg -n . internal/handlers/orders.go internal/store/store.go", true),
		{ID: "c06", Tool: "apply_patch", Args: json.RawMessage(`{}`), OK: true},
		{ID: "c07", Tool: "Grep", Args: json.RawMessage(`{"pattern":"flags","path":"/w/repo","output_mode":"content"}`), OK: true},
		{ID: "c08", Tool: "Read", Args: json.RawMessage(`{"file_path":"/w/repo/src/flags/guard.ts"}`), OK: true, Output: "1\texport class FlagsGuard {\n2\t  canActivate() { return this.flags.load() }"},
		{ID: "c09", Tool: "Glob", Args: json.RawMessage(`{"pattern":"**/*.yml"}`), OK: true},
		func() *record.Call {
			c := shellCall("c10", `ask-operator "Four issues match: (1) a1 nil pointer, still firing; (2) b2 mailer timeout; (3) c3 and (4) d4 stopped on Tuesday. Archive only (3) and (4)?"`, true)
			c.Ops = []record.OpRecord{{Op: ops.Op{Op: ops.OpAskUser}, OK: true, Output: "yes"}}
			return c
		}(),
	}
	for cited, want := range map[string]string{
		// As run.
		"traceway endpoints list --since 24h -o json > /scratch/evidence/1.json": "c01",
		// Without its redirect, and in backticks.
		"`traceway endpoints list --since 24h -o json`": "c01",
		// The same query spelled another way: flags in long form, quoted.
		`traceway endpoints show "abc" --recorded-at 2026-12-02T11:11:11Z --output json`: "c02",
		// The wrapped form Codex shows.
		`/bin/bash -lc 'traceway endpoints list --since 24h -o json'`: "c01",
		// Run twice: the one that worked is the evidence.
		"traceway metrics query --name system.cpu.utilization --since 24h -o json": "c04",
		// Nearly the same words.
		"rg -n . internal/handlers/orders.go internal/store/store.go internal/x.go": "c05",
		// Claude Code's own file tools, cited as the shell command that does
		// the same: a search by its pattern, a read by its path.
		"rg -n flags src":                      "c07",
		`grep -rn "flags" .`:                   "c07",
		"cat src/flags/guard.ts":               "c08",
		"sed -n '1,40p' ./src/flags/guard.ts":  "c08",
		"Read /w/repo/src/flags/guard.ts":      "c08",
		"find . -name '**/*.yml'":              "c09",
		"git grep -n flags":                    "c07",
		"rg -n retries src/flags":              "",
		"rg -n retries src":                    "",
		"cat src/flags/service.ts":             "",
		"git blame -L 4,14 src/flags/guard.ts": "",
		// A search of one file the tool read whole: every line ("") or a
		// pattern the file holds.
		`rg -n "" src/flags/guard.ts`:                "c08",
		`rg -n "FlagsGuard|nope" src/flags/guard.ts`: "c08",
		`grep -n "flags.load" ./src/flags/guard.ts`:  "c08",
		"rg -n retries src/flags/guard.ts":           "",
		// The question, shortened the way a model shortens its own words.
		`ask-operator "Four issues match: ... Archive only (3) and (4)?"`: "c10",
		// Never run.
		"traceway traces show deadbeef": "",
		"cat secrets.txt":               "",
	} {
		got := ""
		if c := matchCitation(cited, calls); c != nil {
			got = c.ID
		}
		if got != want {
			t.Errorf("matchCitation(%q) = %q, want %q", cited, got, want)
		}
	}

	answer := map[string]any{
		"evidence": []any{
			map[string]any{"command": "traceway endpoints list --since 24h -o json", "claim": "slow"},
			map[string]any{"command": "traceway traces show deadbeef", "claim": "made up"},
		},
		"ruled_out": []any{map[string]any{"reason": "flat", "command": "traceway metrics query --name system.cpu.utilization --since 24h -o json"}, map[string]any{"reason": "no command"}},
	}
	resolveCitations(answer, calls)
	ev := answer["evidence"].([]any)
	if ev[0].(map[string]any)["call_id"] != "c01" {
		t.Errorf("evidence[0] = %v", ev[0])
	}
	// An unmatched citation keeps the command, so the grounding failure
	// quotes what the model claimed to have run.
	if ev[1].(map[string]any)["call_id"] != "traceway traces show deadbeef" {
		t.Errorf("evidence[1] = %v", ev[1])
	}
	ro := answer["ruled_out"].([]any)
	if ro[0].(map[string]any)["call_id"] != "c04" {
		t.Errorf("ruled_out[0] = %v", ro[0])
	}
	if _, ok := ro[1].(map[string]any)["call_id"]; ok {
		t.Errorf("an item without a command must not gain a call id: %v", ro[1])
	}
}
