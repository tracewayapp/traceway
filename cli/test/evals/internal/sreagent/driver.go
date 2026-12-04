package sreagent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/env"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// Tool is the coding tool the agent starts.
type Tool struct {
	// Kind is the agent's agent.tool: codex, claude-code or opencode.
	Kind   string
	Model  string
	Effort string
	// ExtraArgs are appended to the tool's command line.
	ExtraArgs []string
	// SchemaInPrompt puts the answer's schema in the prompt instead of
	// enforcing it (agent.structured_output: false).
	SchemaInPrompt bool
	// Env is added to the agent's environment.
	Env map[string]string
	// Binary replaces the tool's own command. An oracle run puts its
	// scripted stand-in here.
	Binary string
}

// ToolOf is the coding tool a models.yaml entry names.
func ToolOf(m *catalog.Model) Tool {
	return Tool{Kind: m.Tool, Model: m.Model, Effort: m.Effort, ExtraArgs: m.ExtraArgs, SchemaInPrompt: m.SchemaInPrompt, Env: m.Env}
}

// Config is one case run through the agent.
type Config struct {
	// AgentBin is the traceway-sre-agent binary.
	AgentBin string
	// Twevals is this program, which the agent calls back as its hook.
	Twevals string
	// Scratch holds everything the coding tool can see: the agent's config,
	// its job folder and the CLI's login. Its path must not name the case,
	// because the tool sees the path of its worktree.
	Scratch string
	// Repo is the case's repository: a git checkout on Branch.
	Repo   string
	Branch string
	// ServerURL is the Traceway instance. Project is the one the agent pins
	// the CLI to, Others are the ones the tool may also read.
	ServerURL string
	Project   env.Project
	Others    []env.Project
	// CLI is the read-only traceway CLI, logged in to the instance.
	CLI *env.CLIHome
	// WriteCLI is the traceway-write binary, logged in under the same home.
	// Set for a case that may change Traceway.
	WriteCLI string
	// SkillDir is the Traceway investigation skill, or "" for none. Skills
	// are more skill folders given to the tool.
	SkillDir string
	Skills   []string
	// AllowCLI are traceway commands a job refuses and this case needs.
	AllowCLI []string
	Tool     Tool
	// Kind is the submit tool whose answer the case expects.
	Kind   string
	Prompt string
	// Timeout is the case's wall-clock budget, rounded up to whole minutes
	// for the agent.
	Timeout time.Duration
	// AllowedCommands are the repository's build and test commands.
	AllowedCommands []string
	// PermissionMode is the agent's agent.permission_mode.
	PermissionMode string
	// Env is added to the agent's environment, which the tool inherits.
	Env []string
	// Hooks handles the run's events as they happen. See hooks.go.
	Hooks Handler
}

// Outcome is what the agent reported about the run besides the answer.
type Outcome struct {
	// Out is the folder the agent wrote its results to.
	Out string
	// Patches are the changes the tool left, one file per repository.
	Patches     []string
	ToolVersion string
	// Log is the agent's own output.
	Log string
	// Worktree is where the tool worked. It is gone when the run ends.
	Worktree string
}

// result is the agent's result.json.
type result struct {
	Status      string `json:"status"`
	ToolVersion string `json:"tool_version"`
	Failure     *struct {
		Kind    string `json:"kind"`
		Message string `json:"message"`
	} `json:"failure"`
	Repos []struct {
		Name  string `json:"name"`
		Patch string `json:"patch"`
	} `json:"repos"`
	CostUSD *float64 `json:"cost_usd"`
}

// agentConfig is the config.yaml the agent runs with.
func agentConfig(cfg Config, profile, hookSocket string) map[string]any {
	minutes := int((cfg.Timeout + time.Minute - 1) / time.Minute)
	if minutes < 1 {
		minutes = 1
	}
	a := map[string]any{
		"tool":            cfg.Tool.Kind,
		"timeout_minutes": minutes,
		"permission_mode": cfg.PermissionMode,
	}
	if cfg.Tool.Model != "" {
		a["model"] = cfg.Tool.Model
	}
	if cfg.Tool.Effort != "" {
		a["effort"] = cfg.Tool.Effort
	}
	if cfg.Tool.Binary != "" {
		a["binary"] = cfg.Tool.Binary
	}
	if len(cfg.Tool.ExtraArgs) > 0 {
		a["extra_args"] = cfg.Tool.ExtraArgs
	}
	if cfg.Tool.SchemaInPrompt {
		a["structured_output"] = false
	}
	root := filepath.Join(cfg.Scratch, "agent")
	tw := map[string]any{
		"server_url": cfg.ServerURL,
		"profile":    profile,
		"binary":     cfg.CLI.Bin,
		// A folder without a SKILL.md runs the tool without the skill.
		"skills_dir": cfg.SkillDir,
		// A task polls nothing and acknowledges nothing.
		"sources":     []string{"alert_history"},
		"acknowledge": "never",
	}
	if cfg.SkillDir == "" {
		tw["skills_dir"] = filepath.Join(root, "no-skill")
	}
	if cfg.WriteCLI != "" {
		tw["write_binary"] = cfg.WriteCLI
	}
	repo := map[string]any{"path": cfg.Repo, "base_branch": cfg.Branch, "remote": "origin", "allowed_commands": cfg.AllowedCommands}
	projects := []any{map[string]any{"traceway_project": cfg.Project.ID, "repos": []any{repo}}}
	for _, p := range cfg.Others {
		// Listed so the tool may read them. Their code is the same checkout.
		projects = append(projects, map[string]any{"traceway_project": p.ID, "repos": []any{repo}})
	}
	out := map[string]any{
		"agent":    a,
		"traceway": tw,
		"projects": projects,
		"runtime": map[string]any{
			"work_dir":    filepath.Join(root, "work"),
			"state_file":  filepath.Join(root, "state.json"),
			"log_dir":     filepath.Join(root, "logs"),
			"auto_update": false,
		},
	}
	if hookSocket != "" {
		out["hooks"] = []any{map[string]any{
			"on":              []string{"traceway_call", "question", "end"},
			"run":             []string{cfg.Twevals, HookCommand, hookSocket},
			"timeout_seconds": 120,
		}}
	}
	return out
}

// addRemote gives the repository the remote the agent fetches its worktree
// from: a bare clone next to it.
func addRemote(repo, branch string) error {
	bare := repo + ".git"
	for _, args := range [][]string{
		{"clone", "--quiet", "--bare", repo, bare},
		{"-C", repo, "remote", "add", "origin", bare},
		{"-C", repo, "fetch", "--quiet", "origin", branch},
	} {
		cmd := exec.Command("git", args...)
		cmd.Env = append(os.Environ(), "GIT_CONFIG_NOSYSTEM=1", "GIT_CONFIG_GLOBAL=/dev/null")
		if out, err := cmd.CombinedOutput(); err != nil {
			return fmt.Errorf("git %s: %w: %s", strings.Join(args, " "), err, out)
		}
	}
	return nil
}

// currentProfile is the profile the CLI login created.
func currentProfile(ctx context.Context, cli *env.CLIHome) (string, error) {
	out, se, err := cli.Run(ctx, "", "profiles", "list", "--output", "json")
	if err != nil {
		return "", fmt.Errorf("traceway profiles list: %w: %s", err, se)
	}
	var list struct {
		Current string `json:"current"`
	}
	if err := json.Unmarshal([]byte(out), &list); err != nil || list.Current == "" {
		return "", fmt.Errorf("traceway profiles list named no current profile: %s", out)
	}
	return list.Current, nil
}

// scrubbed are variables of this process that the agent and the coding tool
// have no use for.
var scrubbed = []string{"JWT_SECRET", "GITHUB_TOKEN", "GH_TOKEN", "XDG_CONFIG_HOME", "XDG_STATE_HOME"}

func agentEnv(cfg Config) []string {
	var out []string
	for _, kv := range os.Environ() {
		name, _, _ := strings.Cut(kv, "=")
		drop := false
		for _, s := range scrubbed {
			drop = drop || name == s
		}
		if !drop {
			out = append(out, kv)
		}
	}
	// The CLI's login lives here; the coding tool keeps its own under HOME.
	out = append(out, "XDG_CONFIG_HOME="+cfg.CLI.XDGCf, "XDG_STATE_HOME="+cfg.CLI.XDGSt)
	keys := make([]string, 0, len(cfg.Tool.Env))
	for k := range cfg.Tool.Env {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		out = append(out, k+"="+cfg.Tool.Env[k])
	}
	return append(out, cfg.Env...)
}

// Run hands the case to the agent and reads back what happened. An error
// means the run could not be carried out or read (an infra error); a run the
// coding tool failed in its own right comes back with its stop reason set.
func Run(ctx context.Context, cfg Config) (*record.Run, *Outcome, error) {
	root := filepath.Join(cfg.Scratch, "agent")
	out := filepath.Join(root, "out")
	if err := os.MkdirAll(out, 0o755); err != nil {
		return nil, nil, err
	}
	oc := &Outcome{Out: out, Log: filepath.Join(root, "agent.log")}
	if err := addRemote(cfg.Repo, cfg.Branch); err != nil {
		return nil, oc, err
	}
	profile, err := currentProfile(ctx, cfg.CLI)
	if err != nil {
		return nil, oc, err
	}
	socket := ""
	if cfg.Hooks != nil {
		srv, err := ServeHooks(cfg.Hooks)
		if err != nil {
			return nil, oc, err
		}
		defer srv.Close()
		socket = srv.Path
	}
	raw, err := yaml.Marshal(agentConfig(cfg, profile, socket))
	if err != nil {
		return nil, oc, err
	}
	configPath := filepath.Join(root, "config.yaml")
	taskPath := filepath.Join(root, "task.md")
	schemaPath := filepath.Join(root, "answer-schema.json")
	schema, _ := json.MarshalIndent(AnswerSchema(cfg.Kind), "", "  ")
	for path, data := range map[string][]byte{configPath: raw, taskPath: []byte(cfg.Prompt), schemaPath: schema} {
		if err := os.WriteFile(path, data, 0o600); err != nil {
			return nil, oc, err
		}
	}

	logFile, err := os.Create(oc.Log)
	if err != nil {
		return nil, oc, err
	}
	defer logFile.Close()
	// The agent enforces the case's time budget on the coding tool. This
	// deadline only catches an agent that hangs past it.
	runCtx, cancel := context.WithTimeout(ctx, cfg.Timeout+3*time.Minute)
	defer cancel()
	args := []string{"--config", configPath, "task", "--project", cfg.Project.ID, "--prompt-file", taskPath,
		"--answer-schema", schemaPath, "--out", out}
	if cfg.WriteCLI != "" {
		args = append(args, "--write")
	}
	for _, s := range cfg.Skills {
		args = append(args, "--skill", s)
	}
	for _, c := range cfg.AllowCLI {
		args = append(args, "--allow-cli", c)
	}
	cmd := exec.CommandContext(runCtx, cfg.AgentBin, args...)
	cmd.Env = agentEnv(cfg)
	if cfg.Tool.Kind == "codex" && cfg.Tool.Binary == "" {
		home, done, err := cleanCodexHome()
		if err != nil {
			return nil, oc, fmt.Errorf("a clean CODEX_HOME: %w", err)
		}
		defer done()
		cmd.Env = append(cmd.Env, "CODEX_HOME="+home)
	}
	cmd.Dir = root
	cmd.Stdout, cmd.Stderr = logFile, logFile
	// Its own process group, so an interrupt reaches the coding tool too and
	// the agent can remove its worktree.
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM) }
	cmd.WaitDelay = 20 * time.Second
	started := time.Now().UTC()
	runErr := cmd.Run()
	elapsed := time.Since(started)

	var res result
	resRaw, err := os.ReadFile(filepath.Join(out, "result.json"))
	if err != nil {
		return nil, oc, fmt.Errorf("the agent wrote no result (%v): %s", runErr, tailOf(oc.Log, 600))
	}
	if err := json.Unmarshal(resRaw, &res); err != nil {
		return nil, oc, fmt.Errorf("result.json: %w", err)
	}
	oc.ToolVersion = res.ToolVersion
	for _, r := range res.Repos {
		if r.Patch != "" {
			oc.Patches = append(oc.Patches, filepath.Join(out, filepath.FromSlash(r.Patch)))
		}
	}
	events, err := ReadTranscript(filepath.Join(out, "transcript.jsonl"))
	if err != nil {
		return nil, oc, err
	}
	oc.Worktree = worktreeOf(events, filepath.Join(root, "work"), filepath.Base(cfg.Repo))

	run := BuildRun(events, oc.Worktree, cfg.Project.ID)
	run.Prompt, run.Started, run.Elapsed, run.Providers = cfg.Prompt, started, elapsed, []string{cfg.Tool.Kind}
	if res.CostUSD != nil {
		run.Usage.CostUSD = *res.CostUSD
	}
	switch {
	case res.Status == "answered":
		var answer map[string]any
		ansRaw, err := os.ReadFile(filepath.Join(out, "answer.json"))
		if err == nil {
			err = json.Unmarshal(ansRaw, &answer)
		}
		if err != nil || answer == nil {
			run.StopReason, run.StopDetail = record.StopNoSubmit, "the answer is not a JSON object"
			break
		}
		dropNulls(answer)
		resolveCitations(answer, run.Calls)
		run.Submission, run.SubmitTool, run.StopReason = answer, cfg.Kind, record.StopSubmitted
		if json.Valid([]byte(run.FinalText)) {
			// The last message of a structured run is the answer itself.
			run.FinalText = ""
		}
	case res.Failure == nil:
		return nil, oc, errors.New("the agent reported a failed run without a reason")
	default:
		run.StopReason, run.StopDetail = stopReason(res.Failure.Kind), res.Failure.Kind+": "+res.Failure.Message
	}
	return run, oc, nil
}

// stopReason maps the agent's failure kinds onto the run's stop reasons. A
// timeout, a spent budget, or a hook that stopped the tool is the case's
// budget running out. A tool that finished without a usable answer did not
// submit. Everything else (a crash, an API error, a usage limit) says
// nothing about the model's work.
func stopReason(kind string) string {
	switch kind {
	case "CodingToolTimeout", "CodingToolBudgetExceeded", "CodingToolStoppedByHook":
		return record.StopBudget
	case "CodingToolBadReport":
		return record.StopNoSubmit
	}
	return record.StopInfra
}

// BuildRun is the record of a run as its transcript tells it: the calls,
// the questions, the usage, the skills the tool read.
func BuildRun(events []Event, worktree, primaryProject string) *record.Run {
	run := &record.Run{Calls: buildCalls(events, worktree, primaryProject)}
	for _, c := range run.Calls {
		for _, op := range c.Ops {
			switch op.Op.Op {
			case "load_skill":
				if name, _ := op.Args["name"].(string); op.OK && name != "" && !contains(run.SkillLoaded, name) {
					run.SkillLoaded = append(run.SkillLoaded, name)
				}
			case "ask_user":
				q, _ := op.Args["question"].(string)
				run.Questions = append(run.Questions, record.Question{CallID: c.ID, Question: q, Answer: op.Output})
			}
		}
	}
	for _, e := range events {
		switch e.Type {
		case "message":
			run.FinalText = e.Text
		case "end":
			if u := e.Usage; u != nil {
				run.Usage = record.Usage{InputTokens: u.InputTokens, CachedTokens: u.CachedInputTokens, CacheWriteTokens: u.CacheWriteTokens,
					OutputTokens: u.OutputTokens, ReasoningTokens: u.ReasoningTokens}
				if u.CostUSD != nil {
					run.Usage.CostUSD = *u.CostUSD
				}
				if u.ModelCalls != nil {
					run.Turns = *u.ModelCalls
				}
			}
		}
	}
	if run.Turns == 0 {
		// Codex does not say where one model request ends. Every tool call
		// answers one, and the final message is one more.
		run.Turns = len(run.Calls) + 1
	}
	return run
}

func contains(list []string, s string) bool {
	for _, x := range list {
		if x == s {
			return true
		}
	}
	return false
}

// worktreeOf finds the folder the tool worked in: the agent's job folder
// under workDir, then repos/<name>. The prompt names it.
func worktreeOf(events []Event, workDir, repo string) string {
	if len(events) == 0 {
		return ""
	}
	marker := "/repos/" + repo
	for _, line := range strings.Split(events[0].Prompt, "\n") {
		i := strings.Index(line, workDir)
		if i < 0 {
			continue
		}
		rest := line[i:]
		if j := strings.Index(rest, marker); j >= 0 {
			return rest[:j+len(marker)]
		}
	}
	return ""
}

func tailOf(path string, n int) string {
	raw, _ := os.ReadFile(path)
	s := strings.TrimSpace(string(raw))
	if len(s) > n {
		s = "…" + s[len(s)-n:]
	}
	return s
}

// ApplyPatches applies the changes the tool left to the case's repository,
// so the graders see the tree the tool ended with.
func ApplyPatches(repo string, patches []string) error {
	for _, p := range patches {
		cmd := exec.Command("git", "-C", repo, "apply", "--whitespace=nowarn", p)
		cmd.Env = append(os.Environ(), "GIT_CONFIG_NOSYSTEM=1", "GIT_CONFIG_GLOBAL=/dev/null")
		if out, err := cmd.CombinedOutput(); err != nil {
			return fmt.Errorf("git apply %s: %w: %s", filepath.Base(p), err, out)
		}
	}
	return nil
}
