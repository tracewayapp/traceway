package sreagent

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/ops"
)

// An oracle is a case's reference trajectory. It is played through the
// agent like any other run: the agent is given this program as its coding
// tool, and the program runs the oracle's steps as real commands in the
// worktree and reports them in Codex's event format. So an oracle run goes
// through the agent, its shims, its hooks, the transcript and the graders,
// and calls no model.

// OracleCommand is the hidden twevals command that stands in for Codex.
const OracleCommand = "__oracle-tool"

// OracleScript is what the stand-in plays.
type OracleScript struct {
	Steps []catalog.Step `json:"steps"`
	// CLI is the Traceway command `op:` steps are rendered for.
	CLI string `json:"cli"`
	// FileRoot resolves write_file `from:` paths (the evals testdata).
	FileRoot string `json:"fileRoot"`
}

// WriteOracleTool writes the script and a `codex` command that plays it, and
// returns that command's path for the agent's agent.binary.
func WriteOracleTool(dir, twevals string, script OracleScript) (string, error) {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	raw, err := json.Marshal(script)
	if err != nil {
		return "", err
	}
	scriptPath := filepath.Join(dir, "oracle.json")
	if err := os.WriteFile(scriptPath, raw, 0o644); err != nil {
		return "", err
	}
	path := filepath.Join(dir, "codex")
	sh := fmt.Sprintf("#!/bin/sh\n# Written by twevals: plays a case's oracle in place of Codex.\nexec %s %s %s \"$@\"\n", shQuote(twevals), OracleCommand, shQuote(scriptPath))
	return path, os.WriteFile(path, []byte(sh), 0o755)
}

func shQuote(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

type oraclePlayer struct {
	script  OracleScript
	cwd     string
	prompt  string
	out     *bufio.Writer
	results []string
}

func (p *oraclePlayer) emit(event map[string]any) {
	raw, _ := json.Marshal(event)
	p.out.Write(raw)
	p.out.WriteByte('\n')
	p.out.Flush()
}

// shell runs one command line the way Codex does and reports it.
func (p *oraclePlayer) shell(script string) {
	id := fmt.Sprintf("item_%d", len(p.results)+1)
	command := "/bin/bash -lc " + shQuote(script)
	item := map[string]any{"id": id, "type": "command_execution", "command": command, "aggregated_output": "", "exit_code": nil, "status": "in_progress"}
	p.emit(map[string]any{"type": "item.started", "item": item})
	cmd := exec.Command("/bin/bash", "-c", script)
	cmd.Dir = p.cwd
	out, err := cmd.CombinedOutput()
	code := 0
	if err != nil {
		code = 1
		if ee, ok := err.(*exec.ExitError); ok {
			code = ee.ExitCode()
		}
	}
	status := "completed"
	if code != 0 {
		status = "failed"
	}
	p.emit(map[string]any{"type": "item.completed", "item": map[string]any{"id": id, "type": "command_execution", "command": command,
		"aggregated_output": string(out), "exit_code": code, "status": status}})
	p.results = append(p.results, string(out))
}

// change writes a file and reports it as Codex reports a patch.
func (p *oraclePlayer) change(rel, content string) error {
	abs := filepath.Join(p.cwd, filepath.FromSlash(rel))
	kind := "update"
	if _, err := os.Stat(abs); err != nil {
		kind = "add"
	}
	if err := os.MkdirAll(filepath.Dir(abs), 0o755); err != nil {
		return err
	}
	mode := os.FileMode(0o644)
	if fi, err := os.Stat(abs); err == nil {
		mode = fi.Mode().Perm()
	}
	if err := os.WriteFile(abs, []byte(content), mode); err != nil {
		return err
	}
	id := fmt.Sprintf("item_%d", len(p.results)+1)
	p.emit(map[string]any{"type": "item.completed", "item": map[string]any{"id": id, "type": "file_change",
		"changes": []any{map[string]any{"path": abs, "kind": kind}}, "status": "completed"}})
	p.results = append(p.results, fmt.Sprintf("wrote %s (%d bytes)", rel, len(content)))
	return nil
}

var skillPathRe = regexp.MustCompile(`\S+/skills/[A-Za-z0-9_-]+/SKILL\.md`)

// skillFile finds a skill's file among those the agent's prompt names.
func (p *oraclePlayer) skillFile(name string) (string, error) {
	for _, path := range skillPathRe.FindAllString(p.prompt, -1) {
		if filepath.Base(filepath.Dir(path)) == name {
			return path, nil
		}
	}
	return "", fmt.Errorf("the agent's prompt names no %s skill", name)
}

func (p *oraclePlayer) step(s catalog.Step) (answer map[string]any, err error) {
	tmpl := func(v string) (string, error) { return resolveRuntime(v, p.results) }
	switch {
	case s.Say != "":
		p.emit(map[string]any{"type": "item.completed", "item": map[string]any{"id": "say", "type": "agent_message", "text": s.Say}})
	case s.Shell != "":
		cmd, err := tmpl(s.Shell)
		if err != nil {
			return nil, err
		}
		p.shell(cmd)
	case s.Op != "":
		args, err := resolveArgs(s.Args, p.results)
		if err != nil {
			return nil, err
		}
		if _, ok := args["content_md"]; ok && s.Stdin == "" {
			s.Stdin = fmt.Sprint(args["content_md"])
			args["content_md"] = "-"
		}
		argv, err := ops.RenderCLI(s.Op, args)
		if err != nil {
			return nil, err
		}
		if ops.IsWriteOp(s.Op) {
			argv = append(argv, "--yes")
		}
		cmd := p.script.CLI + " " + shellJoin(argv)
		if s.Stdin != "" {
			in, err := tmpl(s.Stdin)
			if err != nil {
				return nil, err
			}
			cmd += " <<'TWEVALS_EOF'\n" + in + "\nTWEVALS_EOF"
		}
		p.shell(cmd)
	case s.ReadFile != "":
		p.shell("cat " + shellQuote(s.ReadFile))
	case s.ListFiles != "":
		p.shell("ls -a " + shellQuote(s.ListFiles))
	case s.Search != nil:
		pattern, _ := s.Search["pattern"].(string)
		path, _ := s.Search["path"].(string)
		if path == "" {
			path = "."
		}
		p.shell("grep -rnE -- " + shellQuote(pattern) + " " + shellQuote(path))
	case s.WriteFile != nil:
		content := s.WriteFile.Content
		if s.WriteFile.From != "" {
			raw, err := os.ReadFile(filepath.Join(p.script.FileRoot, s.WriteFile.From))
			if err != nil {
				return nil, err
			}
			content = string(raw)
		}
		return nil, p.change(s.WriteFile.Path, content)
	case s.EditFile != nil:
		raw, err := os.ReadFile(filepath.Join(p.cwd, filepath.FromSlash(s.EditFile.Path)))
		if err != nil {
			return nil, err
		}
		if !strings.Contains(string(raw), s.EditFile.Old) {
			return nil, fmt.Errorf("edit_file %s: the old text is not in the file", s.EditFile.Path)
		}
		return nil, p.change(s.EditFile.Path, strings.Replace(string(raw), s.EditFile.Old, s.EditFile.New, 1))
	case s.LoadSkill != "":
		path, err := p.skillFile(s.LoadSkill)
		if err != nil {
			return nil, err
		}
		p.shell("cat " + shellQuote(path))
	case s.AskUser != "":
		q, err := tmpl(s.AskUser)
		if err != nil {
			return nil, err
		}
		p.shell("ask-operator " + shellQuote(q))
	case s.Submit != nil:
		return resolveArgs(s.Submit, p.results)
	case s.Finish != nil:
		return resolveArgs(s.Finish, p.results)
	default:
		return nil, fmt.Errorf("empty oracle step")
	}
	return nil, nil
}

// OracleMain is the stand-in: `twevals __oracle-tool <script> <codex args>`.
// Like Codex it reads the prompt from standard input, prints events, and
// writes the final answer to the `-o` file.
func OracleMain(args []string) int {
	if len(args) >= 2 && args[1] == "--version" {
		fmt.Println("codex-cli 0.0.0 (twevals oracle)")
		return 0
	}
	if len(args) < 1 {
		fmt.Fprintln(os.Stderr, "usage: twevals "+OracleCommand+" <script.json> <codex arguments>")
		return 2
	}
	var p oraclePlayer
	raw, err := os.ReadFile(args[0])
	if err == nil {
		err = json.Unmarshal(raw, &p.script)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "oracle:", err)
		return 2
	}
	last := ""
	for i := 1; i+1 < len(args); i++ {
		switch args[i] {
		case "-o":
			last = args[i+1]
		case "-C":
			p.cwd = args[i+1]
		}
	}
	prompt, _ := io.ReadAll(os.Stdin)
	p.prompt = string(prompt)
	p.out = bufio.NewWriter(os.Stdout)
	p.emit(map[string]any{"type": "thread.started", "thread_id": "oracle"})
	p.emit(map[string]any{"type": "turn.started"})
	var answer map[string]any
	for i, s := range p.script.Steps {
		a, err := p.step(s)
		if err != nil {
			// Reported like a tool that gave up: no answer, and the reason
			// in the run's record.
			msg := fmt.Sprintf("oracle step %d: %v", i+1, err)
			p.emit(map[string]any{"type": "error", "message": msg})
			fmt.Fprintln(os.Stderr, msg)
			return 1
		}
		if a != nil {
			answer = a
			break
		}
	}
	if answer == nil {
		p.emit(map[string]any{"type": "error", "message": "the oracle has no submit or finish step"})
		return 1
	}
	text, _ := json.Marshal(answer)
	p.emit(map[string]any{"type": "item.completed", "item": map[string]any{"id": "answer", "type": "agent_message", "text": string(text)}})
	p.emit(map[string]any{"type": "turn.completed", "usage": map[string]any{"input_tokens": 0, "cached_input_tokens": 0, "output_tokens": 0, "reasoning_output_tokens": 0}})
	if last != "" {
		if err := os.WriteFile(last, text, 0o644); err != nil {
			fmt.Fprintln(os.Stderr, "oracle:", err)
			return 1
		}
	}
	return 0
}

func shellJoin(argv []string) string {
	out := make([]string, len(argv))
	for i, a := range argv {
		out[i] = shellQuote(a)
	}
	return strings.Join(out, " ")
}

var safeWord = regexp.MustCompile(`^[A-Za-z0-9_@%+=:,./-]+$`)

func shellQuote(s string) string {
	if s != "" && safeWord.MatchString(s) {
		return s
	}
	return shQuote(s)
}

// Oracle steps can read what earlier steps printed: {{last.<path>}} is the
// previous step's output, {{calls.c03.<path>}} the third step's, read as JSON
// when a path follows.
var runtimeRe = regexp.MustCompile(`\{\{\s*((?:last|calls\.c\d+)(?:\.[^}\s]+)?)\s*\}\}`)

func resolveRuntime(s string, results []string) (string, error) {
	var firstErr error
	out := runtimeRe.ReplaceAllStringFunc(s, func(m string) string {
		v, err := lookupRuntime(runtimeRe.FindStringSubmatch(m)[1], results)
		if err != nil && firstErr == nil {
			firstErr = err
		}
		return runtimeText(v)
	})
	return out, firstErr
}

func runtimeText(v any) string {
	switch t := v.(type) {
	case nil:
		return ""
	case string:
		return t
	case json.Number:
		return t.String()
	case map[string]any, []any:
		raw, _ := json.Marshal(t)
		return string(raw)
	default:
		return fmt.Sprint(t)
	}
}

func resolveArgs(in map[string]any, results []string) (map[string]any, error) {
	out := map[string]any{}
	var firstErr error
	var walk func(v any) any
	walk = func(v any) any {
		switch t := v.(type) {
		case string:
			if m := runtimeRe.FindStringSubmatch(t); m != nil && m[0] == strings.TrimSpace(t) {
				val, err := lookupRuntime(m[1], results)
				if err != nil && firstErr == nil {
					firstErr = err
				}
				return val
			}
			s, err := resolveRuntime(t, results)
			if err != nil && firstErr == nil {
				firstErr = err
			}
			return s
		case map[string]any:
			m := map[string]any{}
			for k, x := range t {
				m[k] = walk(x)
			}
			return m
		case []any:
			l := make([]any, len(t))
			for i, x := range t {
				l[i] = walk(x)
			}
			return l
		default:
			return v
		}
	}
	keys := make([]string, 0, len(in))
	for k := range in {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		out[k] = walk(in[k])
	}
	return out, firstErr
}

func lookupRuntime(expr string, results []string) (any, error) {
	parts := strings.SplitN(expr, ".", 3)
	var body, path string
	found := false
	switch parts[0] {
	case "last":
		if len(results) > 0 {
			body, found = results[len(results)-1], true
		}
		if len(parts) > 1 {
			path = strings.Join(parts[1:], ".")
		}
	case "calls":
		if len(parts) < 2 {
			return nil, fmt.Errorf("bad template %s", expr)
		}
		if n, err := strconv.Atoi(strings.TrimPrefix(parts[1], "c")); err == nil && n >= 1 && n <= len(results) {
			body, found = results[n-1], true
		}
		if len(parts) > 2 {
			path = parts[2]
		}
	}
	if !found {
		return nil, fmt.Errorf("template %s: no such tool result", expr)
	}
	if path == "" {
		return body, nil
	}
	var v any
	dec := json.NewDecoder(strings.NewReader(firstJSON(body)))
	dec.UseNumber()
	if err := dec.Decode(&v); err != nil {
		return nil, fmt.Errorf("template %s: result is not JSON", expr)
	}
	for _, seg := range splitPath(path) {
		switch t := v.(type) {
		case map[string]any:
			v = t[seg]
		case []any:
			i, err := strconv.Atoi(seg)
			if err != nil || i < 0 || i >= len(t) {
				return nil, fmt.Errorf("template %s: bad index %s", expr, seg)
			}
			v = t[i]
		default:
			return nil, fmt.Errorf("template %s: cannot index %T with %s", expr, v, seg)
		}
	}
	if v == nil {
		return nil, fmt.Errorf("template %s resolved to nothing", expr)
	}
	return v, nil
}

func splitPath(p string) []string {
	p = strings.NewReplacer("[", ".", "]", "").Replace(p)
	var out []string
	for _, s := range strings.Split(p, ".") {
		if s != "" {
			out = append(out, s)
		}
	}
	return out
}

func firstJSON(s string) string {
	s = strings.TrimSpace(s)
	if i := strings.IndexAny(s, "{["); i > 0 {
		s = s[i:]
	}
	return s
}
