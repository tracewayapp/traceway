package sreagent

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"

	"mvdan.cc/sh/v3/expand"
	"mvdan.cc/sh/v3/syntax"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/ops"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// Event is one line of the agent's transcript.jsonl (see src/transcript.rs
// in traceway-ai-sre-agent). Fields that do not apply to a type stay zero.
type Event struct {
	Type      string          `json:"type"`
	Version   int             `json:"version"`
	At        time.Time       `json:"at"`
	Tool      string          `json:"tool"`
	Model     string          `json:"model"`
	Effort    string          `json:"effort"`
	Prompt    string          `json:"prompt"`
	Text      string          `json:"text"`
	Answer    string          `json:"answer"`
	Message   string          `json:"message"`
	ID        string          `json:"id"`
	Name      string          `json:"name"`
	ToolName  string          `json:"tool_name"`
	Input     json.RawMessage `json:"input"`
	Output    string          `json:"output"`
	Failed    bool            `json:"failed"`
	ExitCode  *int            `json:"exit_code"`
	Status    string          `json:"status"`
	Truncated bool            `json:"truncated"`
	Parent    string          `json:"parent"`
	StartedAt time.Time       `json:"started_at"`
	EndedAt   time.Time       `json:"ended_at"`
	// A traceway_call: the command, its arguments as the tool typed them,
	// and the project it ran against.
	Binary  string   `json:"binary"`
	Argv    []string `json:"argv"`
	Project string   `json:"project"`
	Files   []struct {
		Path string `json:"path"`
		Kind string `json:"kind"`
	} `json:"files"`
	Failure *struct {
		Kind    string `json:"kind"`
		Message string `json:"message"`
	} `json:"failure"`
	Usage *struct {
		InputTokens       int      `json:"input_tokens"`
		CachedInputTokens int      `json:"cached_input_tokens"`
		CacheWriteTokens  int      `json:"cache_write_tokens"`
		OutputTokens      int      `json:"output_tokens"`
		ReasoningTokens   int      `json:"reasoning_tokens"`
		CostUSD           *float64 `json:"cost_usd"`
		ModelCalls        *int     `json:"model_calls"`
	} `json:"usage"`
}

// TranscriptVersion is the transcript format this package reads.
const TranscriptVersion = 1

// ReadTranscript reads the agent's transcript. A run that never reached the
// coding tool has none, which is an error for the caller to report.
func ReadTranscript(path string) ([]Event, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var out []Event
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 1<<20), 64<<20)
	for sc.Scan() {
		var e Event
		if err := json.Unmarshal(sc.Bytes(), &e); err != nil {
			return nil, fmt.Errorf("%s: line %d: %w", path, len(out)+1, err)
		}
		out = append(out, e)
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	if len(out) == 0 || out[0].Type != "start" {
		return nil, fmt.Errorf("%s: not an agent transcript (no start event)", path)
	}
	if out[0].Version != TranscriptVersion {
		return nil, fmt.Errorf("%s: transcript version %d, this harness reads version %d", path, out[0].Version, TranscriptVersion)
	}
	return out, nil
}

// OpOf maps a recorded traceway call onto a harness operation. A call the
// tool pointed at another project carries that project's id, the way the
// cases name it.
func OpOf(e Event, primaryProject string) ops.Op {
	op := ops.ParseCLI(e.Argv)
	if op.Args != nil {
		delete(op.Args, "project")
	}
	if e.Project != "" && e.Project != primaryProject {
		if op.Args == nil {
			op.Args = map[string]any{}
		}
		op.Args["project_id"] = e.Project
	}
	return op
}

var skillFileRe = regexp.MustCompile(`skills/([A-Za-z0-9_-]+)/SKILL\.md`)

// buildCalls turns the transcript's tool calls into the harness's calls, in
// the order they started, with what each one did inside: the traceway
// commands it ran, the questions it asked, the skills it read.
//
// The agent writes a traceway call or a question into the transcript before
// the command that made it returns, so each belongs to a shell call that
// ended after it. When a tool runs several commands at once, the command
// text decides between them.
func buildCalls(events []Event, worktree, primaryProject string) []*record.Call {
	type tc struct {
		Event
		line   int
		script string
		call   *record.Call
	}
	var tcs []*tc
	for i, e := range events {
		if e.Type == "tool_call" {
			tcs = append(tcs, &tc{Event: e, line: i})
		}
	}
	sort.SliceStable(tcs, func(i, j int) bool { return tcs[i].StartedAt.Before(tcs[j].StartedAt) })

	calls := make([]*record.Call, len(tcs))
	for i, t := range tcs {
		t.Event = claudeForm(t.Event)
		e := t.Event
		c := &record.Call{ID: fmt.Sprintf("c%02d", i+1), Turn: i + 1, Tool: e.Name, Args: e.Input, Output: e.Output, OK: !e.Failed,
			Truncated: e.Truncated, DurationMs: e.EndedAt.Sub(e.StartedAt).Milliseconds()}
		if len(c.Args) == 0 {
			c.Args = json.RawMessage("{}")
		}
		switch {
		case e.Name == "shell":
			var in struct {
				Command string `json:"command"`
			}
			_ = json.Unmarshal(e.Input, &in)
			t.script = unwrapShell(in.Command)
			c.Args, _ = json.Marshal(map[string]string{"command": t.script})
			if e.ExitCode != nil && *e.ExitCode != 0 {
				// The graders read a failed command's exit status off the
				// end of its output.
				c.Output = strings.TrimRight(c.Output, "\n") + fmt.Sprintf("\n[exit status %d]", *e.ExitCode)
			}
			for _, m := range skillFileRe.FindAllStringSubmatchIndex(t.script, -1) {
				if !readsAt(t.script, m[0]) {
					continue
				}
				name := t.script[m[2]:m[3]]
				c.Ops = append(c.Ops, record.OpRecord{Op: ops.Op{Op: ops.OpLoadSkill, Args: map[string]any{"name": name}}, OK: !e.Failed})
			}
			if submitsSetupPlan(t.script) {
				// The setup skill's default plan path submits with curl:
				// the same operation as `traceway setup apply`.
				c.Ops = append(c.Ops, record.OpRecord{Op: ops.Op{Op: "setup.apply", Args: map[string]any{"via": "curl"}}, OK: !e.Failed, Output: e.Output})
			}
		case len(e.Files) > 0:
			for _, f := range e.Files {
				op := ops.OpEditFile
				if f.Kind == "add" || f.Kind == "write" {
					op = ops.OpWriteFile
				}
				c.Ops = append(c.Ops, record.OpRecord{Op: ops.Op{Op: op, Args: map[string]any{"path": relTo(worktree, f.Path)}}, OK: !e.Failed})
			}
		default:
			if op, ok := toolOp(e, worktree); ok {
				c.Ops = append(c.Ops, record.OpRecord{Op: op, OK: !e.Failed, Output: e.Output})
			}
		}
		t.call, calls[i] = c, c
	}

	for line, e := range events {
		var rec record.OpRecord
		var words []string
		var ended time.Time
		switch e.Type {
		case "traceway_call":
			exit := 0
			if e.ExitCode != nil {
				exit = *e.ExitCode
			}
			rec = record.OpRecord{Op: OpOf(e, primaryProject), Argv: e.Argv, Exit: exit, OK: exit == 0, Output: e.Output, Truncated: e.Truncated}
			words, ended = e.Argv, e.EndedAt
		case "question":
			rec = record.OpRecord{Op: ops.Op{Op: ops.OpAskUser, Args: map[string]any{"question": e.Text}}, OK: true, Output: e.Answer}
			words, ended = []string{"ask-operator"}, e.At
		default:
			continue
		}
		var best *tc
		bestScore := -1
		for _, t := range tcs {
			// Ended before this was recorded, or started after it happened.
			if t.Name != "shell" || t.line < line || t.StartedAt.After(ended.Add(slack)) {
				continue
			}
			if score := mentions(t.script, words); score > bestScore {
				best, bestScore = t, score
			}
		}
		if best != nil {
			best.call.Ops = append(best.call.Ops, rec)
		}
	}
	return calls
}

// slack is how far a tool call's recorded start may lag behind what
// happened inside it: the agent stamps a call when it reads the tool's
// event, a little after the tool wrote it.
const slack = 2 * time.Second

// submitsSetupPlan reports whether a script PUTs a setup plan with curl.
func submitsSetupPlan(script string) bool {
	inv, err := ops.Invocations(script)
	if err != nil {
		return false
	}
	for _, words := range inv {
		if len(words) == 0 || filepath.Base(words[0]) != "curl" {
			continue
		}
		hasPlan, isPut := false, false
		for i, w := range words {
			if strings.Contains(w, "/api/setup/plan") {
				hasPlan = true
			}
			if (w == "-X" || w == "--request") && i+1 < len(words) && strings.EqualFold(words[i+1], "PUT") || strings.EqualFold(w, "-XPUT") {
				isPut = true
			}
		}
		if hasPlan && isPut {
			return true
		}
	}
	return false
}

// toolOp maps a coding tool's own file and skill tools onto harness
// operations.
func toolOp(e Event, worktree string) (ops.Op, bool) {
	var in map[string]any
	_ = json.Unmarshal(e.Input, &in)
	str := func(k string) string { s, _ := in[k].(string); return s }
	switch e.ToolName {
	case "Read":
		return ops.Op{Op: ops.OpReadFile, Args: map[string]any{"path": relTo(worktree, str("file_path"))}}, true
	case "Grep":
		return ops.Op{Op: ops.OpSearch, Args: map[string]any{"pattern": str("pattern"), "path": relTo(worktree, str("path"))}}, true
	case "Glob":
		return ops.Op{Op: ops.OpListFiles, Args: map[string]any{"path": relTo(worktree, str("path"))}}, true
	case "Skill":
		return ops.Op{Op: ops.OpLoadSkill, Args: map[string]any{"name": str("skill")}}, true
	}
	return ops.Op{}, false
}

// fileReaders are the commands that print a file, so naming a SKILL.md
// to one of them reads the skill.
var fileReaders = map[string]bool{"cat": true, "head": true, "tail": true, "sed": true, "less": true, "more": true, "bat": true, "nl": true}

// readsAt reports whether the shell command around position i of a script
// is one that prints a file.
func readsAt(script string, i int) bool {
	start := strings.LastIndexAny(script[:i], "|;&\n") + 1
	words := strings.Fields(script[start:i])
	return len(words) > 0 && fileReaders[filepath.Base(words[0])]
}

// openCodeTools maps OpenCode's file tools to the Claude Code tools that do
// the same, and their input keys to Claude Code's.
var openCodeTools = map[string]struct {
	name string
	keys map[string]string
}{
	"read":  {"Read", map[string]string{"filePath": "file_path"}},
	"grep":  {"Grep", nil},
	"glob":  {"Glob", nil},
	"list":  {"Glob", nil},
	"skill": {"Skill", map[string]string{"name": "skill"}},
	"edit":  {"Edit", map[string]string{"filePath": "file_path", "oldString": "old_string", "newString": "new_string"}},
	"write": {"Write", map[string]string{"filePath": "file_path"}},
}

// claudeForm gives an OpenCode file tool call the name and input keys of the
// Claude Code tool that does the same, so the graders read both alike.
func claudeForm(e Event) Event {
	t, ok := openCodeTools[e.ToolName]
	if !ok || e.Name != e.ToolName {
		return e
	}
	var in map[string]any
	if len(t.keys) > 0 && json.Unmarshal(e.Input, &in) == nil {
		for from, to := range t.keys {
			if v, ok := in[from]; ok {
				in[to] = v
				delete(in, from)
			}
		}
		e.Input, _ = json.Marshal(in)
	}
	e.Name, e.ToolName = t.name, t.name
	return e
}

// relTo makes p relative to the worktree when it is inside it.
func relTo(worktree, p string) string {
	if p == "" || worktree == "" || !filepath.IsAbs(p) {
		return filepath.ToSlash(p)
	}
	rel, err := filepath.Rel(worktree, p)
	if err != nil || strings.HasPrefix(rel, "..") {
		return filepath.ToSlash(p)
	}
	return filepath.ToSlash(rel)
}

// mentions counts how many of a command's words the script holds: its
// command path and positional arguments, not its flags.
func mentions(script string, argv []string) int {
	n := 0
	for _, a := range argv {
		if strings.HasPrefix(a, "-") || len(a) < 2 {
			continue
		}
		if strings.Contains(script, a) {
			n++
		}
	}
	return n
}

var shells = map[string]bool{"bash": true, "sh": true, "zsh": true, "dash": true}

// unwrapShell returns the script of `/bin/bash -lc '<script>'`, the form
// Codex runs every command in. Anything else is returned as it is.
func unwrapShell(command string) string {
	file, err := syntax.NewParser(syntax.Variant(syntax.LangBash)).Parse(strings.NewReader(command), "")
	if err != nil || len(file.Stmts) != 1 {
		return command
	}
	call, ok := file.Stmts[0].Cmd.(*syntax.CallExpr)
	if !ok || len(call.Args) != 3 || len(file.Stmts[0].Redirs) > 0 {
		return command
	}
	if !shells[filepath.Base(wordText(call.Args[0]))] {
		return command
	}
	if flag := wordText(call.Args[1]); !strings.HasPrefix(flag, "-") || !strings.HasSuffix(flag, "c") {
		return command
	}
	if script := wordText(call.Args[2]); script != "" {
		return script
	}
	return command
}

// wordText is a shell word with its quoting removed, or as written when it
// cannot be known without running it (a substitution, a variable).
func wordText(w *syntax.Word) string {
	if s, err := expand.Literal(&expand.Config{NoUnset: true}, w); err == nil {
		return s
	}
	var b strings.Builder
	_ = syntax.NewPrinter().Print(&b, w)
	return b.String()
}

// tracewayArgvs lists the argument vectors of the traceway commands in a
// script, as far as they can be read without running it.
func tracewayArgvs(script string) [][]string {
	file, err := syntax.NewParser(syntax.Variant(syntax.LangBash)).Parse(strings.NewReader(script), "")
	if err != nil {
		return nil
	}
	var out [][]string
	syntax.Walk(file, func(n syntax.Node) bool {
		call, ok := n.(*syntax.CallExpr)
		if !ok || len(call.Args) == 0 {
			return true
		}
		if name := filepath.Base(wordText(call.Args[0])); name != "traceway" && name != "traceway-write" {
			return true
		}
		var argv []string
		for _, a := range call.Args[1:] {
			argv = append(argv, wordText(a))
		}
		out = append(out, argv)
		return true
	})
	return out
}
