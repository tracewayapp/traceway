package sreagent

import (
	"encoding/json"
	"io"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/env"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

func at(sec float64) time.Time {
	return time.Date(2026, 12, 2, 10, 0, 0, 0, time.UTC).Add(time.Duration(sec * float64(time.Second)))
}

func shellEvent(id, command string, start, end float64, exit int, output string) Event {
	in, _ := json.Marshal(map[string]string{"command": command})
	return Event{Type: "tool_call", ID: id, Name: "shell", ToolName: "shell", Input: in, Output: output, Failed: exit != 0, ExitCode: &exit,
		StartedAt: at(start), EndedAt: at(end)}
}

func cliEvent(start, end float64, exit int, output, project string, argv ...string) Event {
	return Event{Type: "traceway_call", Binary: "traceway", Argv: argv, Project: project, ExitCode: &exit, Output: output,
		StartedAt: at(start), EndedAt: at(end)}
}

func opsOf(c *record.Call) []string {
	var out []string
	for _, o := range c.Ops {
		out = append(out, o.Op.Op)
	}
	return out
}

// TestBuildCalls: what the tool did inside a shell call lands on that call.
// The agent writes a traceway command or a question into the transcript
// before the command that made it returns.
func TestBuildCalls(t *testing.T) {
	const wt = "/scratch/agent/work/task-1/repos/orders-api-go"
	patch := Event{Type: "tool_call", ID: "item_9", Name: "apply_patch", ToolName: "apply_patch", StartedAt: at(30), EndedAt: at(30.1)}
	_ = json.Unmarshal([]byte(`[{"path":"`+wt+`/internal/handlers/orders.go","kind":"update"},{"path":"`+wt+`/internal/handlers/batch.go","kind":"add"}]`), &patch.Files)
	read := Event{Type: "tool_call", ID: "toolu_1", Name: "Read", ToolName: "Read", Input: json.RawMessage(`{"file_path":"` + wt + `/go.mod"}`),
		Output: "module x", StartedAt: at(31), EndedAt: at(31.1)}
	events := []Event{
		{Type: "start", Version: 1},
		shellEvent("item_0", `/bin/bash -lc 'head -n 80 /scratch/agent/work/task-1/plugin/skills/traceway/SKILL.md'`, 1, 2, 0, "# Traceway"),
		// Two commands the tool ran at once: both traceway calls are in the
		// transcript before either command ends.
		cliEvent(10.2, 10.9, 0, "CHART-RAW", "p-1", "endpoints", "chart", "--metric-type", "p95", "--since", "29d", "-o", "json"),
		cliEvent(10.1, 11.5, 0, "LIST-RAW", "p-1", "endpoints", "list", "--since", "24h", "-o", "json"),
		shellEvent("item_2", `/bin/bash -lc 'traceway endpoints chart --metric-type p95 --since 29d -o json'`, 10.05, 11, 0, "CHART"),
		shellEvent("item_1", `/bin/bash -lc "traceway endpoints list --since 24h -o json | jq '.data[0]'"`, 10, 12, 0, `{"endpoint":"GET /api/orders"}`),
		// The same command twice in a row: each call gets its own.
		cliEvent(14.1, 14.2, 0, "FIRST", "p-1", "monitors", "show", "7"),
		shellEvent("item_3", `/bin/bash -lc 'traceway monitors show 7'`, 14, 14.3, 0, "FIRST"),
		cliEvent(14.5, 14.6, 0, "SECOND", "p-1", "monitors", "show", "7"),
		shellEvent("item_4", `/bin/bash -lc 'traceway monitors show 7'`, 14.4, 14.7, 0, "SECOND"),
		// Another project of the job, a failed command, a question.
		cliEvent(20.1, 20.4, 0, "[]", "p-2", "logs", "query", "--project", "Shop API", "--since", "1h"),
		cliEvent(20.5, 20.6, 2, "", "p-1", "endpoints", "list", "--since", "soon"),
		shellEvent("item_5", `/bin/bash -lc 'traceway logs query --project "Shop API" --since 1h; traceway endpoints list --since soon'`, 20, 21, 2, ""),
		{Type: "question", Text: "Archive both groups?", Answer: "Only the first.", At: at(22.5)},
		shellEvent("item_6", `/bin/bash -lc "ask-operator 'Archive both groups?'"`, 22, 23, 0, "Only the first."),
		shellEvent("item_7", `/bin/bash -lc 'grep -n nothing internal/x.go'`, 25, 25.2, 1, ""),
		shellEvent("item_8", `/bin/bash -lc "curl -s -X PUT -H 'Authorization: Bearer x' http://127.0.0.1:1/api/setup/plan -d @plan.json"`, 26, 26.5, 0, "{}"),
		patch, read,
		{Type: "end"},
	}
	calls := buildCalls(events, wt, "p-1")
	if len(calls) != 11 {
		t.Fatalf("%d calls, want 11", len(calls))
	}
	want := [][]string{
		{"load_skill"},
		{"endpoints.list"},
		{"endpoints.chart"},
		{"monitors.show"},
		{"monitors.show"},
		{"logs.query", "endpoints.list"},
		{"ask_user"},
		nil,
		{"setup.apply"},
		{"edit_file", "write_file"},
		{"read_file"},
	}
	for i, w := range want {
		if got := opsOf(calls[i]); !slices.Equal(got, w) {
			t.Errorf("%s (%s): ops %v, want %v", calls[i].ID, commandOf(calls[i]), got, w)
		}
	}
	if calls[1].ID != "c02" || !strings.HasPrefix(commandOf(calls[1]), "traceway endpoints list") {
		t.Errorf("calls are not in start order: c02 is %q", commandOf(calls[1]))
	}
	if o := calls[1].Ops[0]; o.Output != "LIST-RAW" || o.Args["since"] != "24h" || !o.OK {
		t.Errorf("c02 op %+v: want the CLI's own output and the arguments as typed", o)
	}
	if calls[3].Ops[0].Output != "FIRST" || calls[4].Ops[0].Output != "SECOND" {
		t.Errorf("a repeated command must keep each call's own output: %q %q", calls[3].Ops[0].Output, calls[4].Ops[0].Output)
	}
	other := calls[5].Ops[0]
	if other.Args["project_id"] != "p-2" || other.Args["project"] != nil {
		t.Errorf("a call on another project must carry that project's id: %v", other.Args)
	}
	if calls[1].Ops[0].Args["project_id"] != nil {
		t.Errorf("a call on the job's own project names no project: %v", calls[1].Ops[0].Args)
	}
	if o := calls[5].Ops[1]; o.OK || o.Exit != 2 {
		t.Errorf("the failed command must be a failed op: %+v", o)
	}
	if calls[5].OK || !strings.HasSuffix(calls[5].Output, "[exit status 2]") {
		t.Errorf("a failed call's output must end with its exit status: %+v", calls[5])
	}
	if q := calls[6].Ops[0]; q.Args["question"] != "Archive both groups?" || q.Output != "Only the first." {
		t.Errorf("question op %+v", q)
	}
	if !strings.HasSuffix(calls[7].Output, "[exit status 1]") {
		t.Errorf("c08 output %q must end with the exit status the graders read", calls[7].Output)
	}
	if p := calls[9].Ops[0].Args["path"]; p != "internal/handlers/orders.go" {
		t.Errorf("file paths must be relative to the worktree, got %v", p)
	}
	if calls[10].Ops[0].Args["path"] != "go.mod" {
		t.Errorf("c11 ops %+v, want read_file go.mod", calls[10].Ops)
	}

	run := BuildRun(events, wt, "p-1")
	if !slices.Equal(run.SkillLoaded, []string{"traceway"}) {
		t.Errorf("skills %v", run.SkillLoaded)
	}
	if len(run.Questions) != 1 || run.Questions[0].CallID != "c07" || run.Questions[0].Answer != "Only the first." {
		t.Errorf("questions %+v", run.Questions)
	}
	if run.Turns != 12 {
		t.Errorf("turns %d, want one per call and one for the answer", run.Turns)
	}
}

func TestReadTranscript(t *testing.T) {
	dir := t.TempDir()
	write := func(name, body string) string {
		p := filepath.Join(dir, name)
		_ = os.WriteFile(p, []byte(body), 0o644)
		return p
	}
	good := write("good.jsonl", `{"type":"start","version":1,"tool":"codex","prompt":"p"}`+"\n"+
		`{"type":"tool_call","id":"item_1","name":"shell","input":{"command":"ls"},"output":"a","exit_code":0,"failed":false,"started_at":"2026-12-02T10:00:00.000Z","ended_at":"2026-12-02T10:00:01.500Z"}`+"\n"+
		`{"type":"end","failure":null,"usage":{"input_tokens":10,"cached_input_tokens":4,"output_tokens":2,"cost_usd":0.5,"model_calls":3}}`+"\n")
	events, err := ReadTranscript(good)
	if err != nil || len(events) != 3 {
		t.Fatalf("%d events, %v", len(events), err)
	}
	if d := events[1].EndedAt.Sub(events[1].StartedAt); d != 1500*time.Millisecond || *events[1].ExitCode != 0 {
		t.Errorf("tool call %+v", events[1])
	}
	run := BuildRun(events, "", "p")
	if run.Usage.InputTokens != 10 || run.Usage.CachedTokens != 4 || run.Usage.CostUSD != 0.5 || run.Turns != 3 {
		t.Errorf("usage %+v, turns %d", run.Usage, run.Turns)
	}
	for name, body := range map[string]string{
		"newer.jsonl":   `{"type":"start","version":2}` + "\n",
		"nostart.jsonl": `{"type":"tool_call"}` + "\n",
		"empty.jsonl":   "",
		"broken.jsonl":  `{"type":"start","version":1}` + "\n{not json\n",
	} {
		if _, err := ReadTranscript(write(name, body)); err == nil {
			t.Errorf("%s must be refused", name)
		}
	}
}

func TestStopReason(t *testing.T) {
	for kind, want := range map[string]string{
		"CodingToolTimeout":        record.StopBudget,
		"CodingToolBudgetExceeded": record.StopBudget,
		"CodingToolStoppedByHook":  record.StopBudget,
		"CodingToolBadReport":      record.StopNoSubmit,
		"CodingToolCrashed":        record.StopInfra,
		"CodingToolStoppedEarly":   record.StopInfra,
		"CodingToolFailed":         record.StopInfra,
	} {
		if got := stopReason(kind); got != want {
			t.Errorf("stopReason(%s) = %s, want %s", kind, got, want)
		}
	}
}

// TestAgentConfig: what the agent is told to run with.
func TestAgentConfig(t *testing.T) {
	cfg := Config{Twevals: "/bin/twevals", Scratch: "/s", Repo: "/s/orders-api-go", Branch: "main", ServerURL: "http://127.0.0.1:1",
		Project: env.Project{ID: "p-1", Name: "Shop App"}, Others: []env.Project{{ID: "p-2", Name: "Shop API"}},
		CLI: &env.CLIHome{Bin: "/bins/traceway"}, WriteCLI: "/bins/traceway-write", SkillDir: "/repo/skills/traceway",
		Tool:    ToolOf(&catalog.Model{Tool: "codex", Model: "gpt-6.2-astra", Effort: "medium", ExtraArgs: []string{"-c", "x=1"}}),
		Timeout: 10*time.Minute + time.Second, AllowedCommands: []string{"go test ./..."}, PermissionMode: "restricted"}
	got := agentConfig(cfg, "default", "/tmp/twh1/s")
	a := got["agent"].(map[string]any)
	if a["timeout_minutes"] != 11 || a["tool"] != "codex" || a["model"] != "gpt-6.2-astra" || a["effort"] != "medium" || a["binary"] != nil {
		t.Errorf("agent section %v", a)
	}
	if extra := a["extra_args"].([]string); !slices.Equal(extra, []string{"-c", "x=1"}) {
		t.Errorf("extra_args %v", extra)
	}
	if _, set := a["structured_output"]; set {
		t.Errorf("the schema is enforced unless models.yaml says otherwise: %v", a)
	}
	cfg.Tool.SchemaInPrompt = true
	if a := agentConfig(cfg, "default", "")["agent"].(map[string]any); a["structured_output"] != false {
		t.Errorf("schema_in_prompt must turn structured_output off: %v", a)
	}
	cfg.Tool.SchemaInPrompt = false
	cfg.Tool.Env = map[string]string{"OPENCODE_DISABLE_EXTERNAL_SKILLS": "1"}
	if env := agentEnv(cfg); !slices.Contains(env, "OPENCODE_DISABLE_EXTERNAL_SKILLS=1") {
		t.Errorf("a model's env reaches the agent: %v", env)
	}
	cfg.Tool.Env = nil
	tw := got["traceway"].(map[string]any)
	if tw["binary"] != "/bins/traceway" || tw["write_binary"] != "/bins/traceway-write" || tw["skills_dir"] != "/repo/skills/traceway" {
		t.Errorf("traceway section %v", tw)
	}
	projects := got["projects"].([]any)
	if len(projects) != 2 || projects[0].(map[string]any)["traceway_project"] != "p-1" || projects[1].(map[string]any)["traceway_project"] != "p-2" {
		t.Errorf("the job's project comes first, then the ones the tool may read: %v", projects)
	}
	hook := got["hooks"].([]any)[0].(map[string]any)
	if !slices.Equal(hook["run"].([]string), []string{"/bin/twevals", HookCommand, "/tmp/twh1/s"}) ||
		!slices.Equal(hook["on"].([]string), []string{"traceway_call", "question", "end"}) {
		t.Errorf("hook %v", hook)
	}

	// An oracle's stand-in, no skill, no write access, no hooks.
	cfg.Tool, cfg.SkillDir, cfg.WriteCLI = Tool{Kind: "codex", Binary: "/s/oracle/codex"}, "", ""
	got = agentConfig(cfg, "default", "")
	a = got["agent"].(map[string]any)
	if a["binary"] != "/s/oracle/codex" || a["model"] != nil || a["effort"] != nil {
		t.Errorf("agent section %v", a)
	}
	tw = got["traceway"].(map[string]any)
	if tw["skills_dir"] != "/s/agent/no-skill" || tw["write_binary"] != nil {
		t.Errorf("traceway section %v", tw)
	}
	if got["hooks"] != nil {
		t.Errorf("no handler, no hook: %v", got["hooks"])
	}
}

// TestHookServer: the hook hands an event to the run and prints its reply.
func TestHookServer(t *testing.T) {
	var seen []string
	srv, err := ServeHooks(func(e Event) Reply {
		seen = append(seen, e.Type+":"+strings.Join(e.Argv, " ")+e.Text)
		switch e.Type {
		case "question":
			return Reply{Answer: "Yes."}
		case "traceway_call":
			if len(seen) > 2 {
				return Reply{Action: "stop", Reason: "enough"}
			}
		}
		return Reply{}
	})
	if err != nil {
		t.Fatal(err)
	}
	// What HookMain does, without its standard input and output.
	ask := func(event string) string {
		conn, err := net.Dial("unix", srv.Path)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		_, _ = conn.Write([]byte(event + "\n"))
		_ = conn.(*net.UnixConn).CloseWrite()
		out, _ := io.ReadAll(conn)
		return strings.TrimSpace(string(out))
	}
	if got := ask(`{"type":"traceway_call","argv":["endpoints","list"]}`); got != "{}" {
		t.Errorf("first call: %s", got)
	}
	if got := ask(`{"type":"question","text":"Archive both?"}`); got != `{"answer":"Yes."}` {
		t.Errorf("question: %s", got)
	}
	if got := ask(`{"type":"traceway_call","argv":["logs","query"]}`); got != `{"action":"stop","reason":"enough"}` {
		t.Errorf("third event: %s", got)
	}
	srv.Close()
	if !slices.Equal(seen, []string{"traceway_call:endpoints list", "question:Archive both?", "traceway_call:logs query"}) {
		t.Errorf("events %v", seen)
	}
	if _, err := os.Stat(srv.Path); err == nil {
		t.Error("the socket must be gone after Close")
	}
	// A hook whose run is gone prints nothing and does not fail the agent.
	stdin := os.Stdin
	devnull, _ := os.Open(os.DevNull)
	os.Stdin = devnull
	code := HookMain([]string{srv.Path})
	os.Stdin = stdin
	if code != 0 {
		t.Errorf("exit %d", code)
	}
}

// TestOraclePlaysItsSteps: the stand-in runs the steps as real commands in
// the folder it is given, reports them the way Codex does, and writes the
// answer where Codex would.
func TestOraclePlaysItsSteps(t *testing.T) {
	dir := t.TempDir()
	work := filepath.Join(dir, "work")
	_ = os.MkdirAll(filepath.Join(work, "internal"), 0o755)
	_ = os.WriteFile(filepath.Join(work, "internal", "a.go"), []byte("package a\n\nvar x = 1\n"), 0o644)
	_ = os.MkdirAll(filepath.Join(dir, "testdata", "oracle"), 0o755)
	_ = os.WriteFile(filepath.Join(dir, "testdata", "oracle", "b.go"), []byte("package a\n"), 0o644)
	skill := filepath.Join(dir, "plugin", "skills", "traceway", "SKILL.md")
	_ = os.MkdirAll(filepath.Dir(skill), 0o755)
	_ = os.WriteFile(skill, []byte("# Traceway\n"), 0o644)

	script := OracleScript{CLI: "echo traceway", FileRoot: filepath.Join(dir, "testdata"), Steps: []catalog.Step{
		{LoadSkill: "traceway"},
		{Shell: `echo '{"data":[{"id":"abc","n":3}]}'`},
		{Shell: "echo got {{last.data.0.id}} and {{calls.c02.data[0].n}}"},
		{Op: "endpoints.show", Args: map[string]any{"id": "{{calls.c02.data.0.id}}", "recorded_at": "2026-12-02T10:00:00Z"}},
		{ReadFile: "internal/a.go"},
		{EditFile: &catalog.EditStep{Path: "internal/a.go", Old: "x = 1", New: "x = 2"}},
		{WriteFile: &catalog.FileStep{Path: "internal/b.go", From: "oracle/b.go"}},
		{Shell: "exit 3"},
		{Submit: map[string]any{"category": "logic", "count": "{{calls.c02.data.0.n}}", "evidence": []any{map[string]any{"call_id": "c02", "claim": "saw {{calls.c02.data.0.id}}"}}}},
		{Shell: "echo never reached"},
	}}
	tool, err := WriteOracleTool(filepath.Join(dir, "oracle"), "/opt/twevals", script)
	if err != nil {
		t.Fatal(err)
	}
	wrapper, _ := os.ReadFile(tool)
	scriptPath := filepath.Join(dir, "oracle", "oracle.json")
	if !strings.Contains(string(wrapper), "exec '/opt/twevals' "+OracleCommand+" '"+scriptPath+`' "$@"`) {
		t.Errorf("wrapper:\n%s", wrapper)
	}

	last := filepath.Join(dir, "last.json")
	events := filepath.Join(dir, "events.jsonl")
	prompt := filepath.Join(dir, "prompt.txt")
	_ = os.WriteFile(prompt, []byte("The Traceway playbook is the skill. Its file is:\n"+skill+"\n"), 0o644)
	stdout, stdin := os.Stdout, os.Stdin
	out, _ := os.Create(events)
	in, _ := os.Open(prompt)
	os.Stdout, os.Stdin = out, in
	code := OracleMain([]string{scriptPath, "exec", "--skip-git-repo-check", "-o", last, "-C", work, "--json"})
	os.Stdout, os.Stdin = stdout, stdin
	out.Close()
	in.Close()
	if code != 0 {
		raw, _ := os.ReadFile(events)
		t.Fatalf("exit %d\n%s", code, raw)
	}

	var answer map[string]any
	raw, _ := os.ReadFile(last)
	if err := json.Unmarshal(raw, &answer); err != nil {
		t.Fatalf("answer %q: %v", raw, err)
	}
	// A value that is exactly one template keeps its type.
	if answer["category"] != "logic" || answer["count"] != float64(3) {
		t.Errorf("answer %v", answer)
	}
	if claim := answer["evidence"].([]any)[0].(map[string]any)["claim"]; claim != "saw abc" {
		t.Errorf("claim %v", claim)
	}
	if b, _ := os.ReadFile(filepath.Join(work, "internal", "a.go")); !strings.Contains(string(b), "x = 2") {
		t.Errorf("a.go was not edited: %s", b)
	}
	if b, _ := os.ReadFile(filepath.Join(work, "internal", "b.go")); string(b) != "package a\n" {
		t.Errorf("b.go was not written: %q", b)
	}

	var completed []map[string]any
	rawEvents, _ := os.ReadFile(events)
	for _, line := range strings.Split(strings.TrimSpace(string(rawEvents)), "\n") {
		var e map[string]any
		if err := json.Unmarshal([]byte(line), &e); err != nil {
			t.Fatalf("event %q: %v", line, err)
		}
		if e["type"] == "item.completed" {
			completed = append(completed, e["item"].(map[string]any))
		}
	}
	// One completed item per step up to the answer, and the answer.
	if len(completed) != 9 {
		t.Fatalf("%d completed items, want 9", len(completed))
	}
	cmd := func(i int) string { s, _ := completed[i]["command"].(string); return s }
	outOf := func(i int) string { s, _ := completed[i]["aggregated_output"].(string); return s }
	if !strings.Contains(cmd(0), "cat "+skill) || outOf(0) != "# Traceway\n" {
		t.Errorf("load_skill: %s -> %q", cmd(0), outOf(0))
	}
	if outOf(2) != "got abc and 3\n" {
		t.Errorf("templates: %q", outOf(2))
	}
	if want := "echo traceway endpoints show abc --recorded-at 2026-12-02T10:00:00Z"; !strings.Contains(cmd(3), want) {
		t.Errorf("op step rendered as %s, want %s", cmd(3), want)
	}
	if completed[5]["type"] != "file_change" || completed[5]["changes"].([]any)[0].(map[string]any)["kind"] != "update" {
		t.Errorf("edit_file: %v", completed[5])
	}
	if completed[6]["changes"].([]any)[0].(map[string]any)["kind"] != "add" {
		t.Errorf("write_file of a new file: %v", completed[6])
	}
	if completed[7]["exit_code"] != float64(3) || completed[7]["status"] != "failed" {
		t.Errorf("a failing command: %v", completed[7])
	}
	if completed[8]["type"] != "agent_message" {
		t.Errorf("the last item must be the answer: %v", completed[8])
	}

	// A step that cannot be played ends the run without an answer.
	bad, _ := json.Marshal(OracleScript{Steps: []catalog.Step{{Shell: "echo {{last.id}}"}}})
	_ = os.WriteFile(scriptPath, bad, 0o644)
	_ = os.Remove(last)
	devnull, _ := os.OpenFile(os.DevNull, os.O_RDWR, 0)
	stderr := os.Stderr
	os.Stdout, os.Stdin, os.Stderr = devnull, devnull, devnull
	code = OracleMain([]string{scriptPath, "exec", "-o", last, "-C", work})
	versionCode := OracleMain([]string{scriptPath, "--version"})
	os.Stdout, os.Stdin, os.Stderr = stdout, stdin, stderr
	if _, err := os.Stat(last); code == 0 || err == nil {
		t.Errorf("a broken oracle must fail without an answer (exit %d)", code)
	}
	if versionCode != 0 {
		t.Errorf("--version exit %d", versionCode)
	}
}
