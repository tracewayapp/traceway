// Package runner executes eval runs: for each (case, model, run) it boots a
// hermetic Traceway instance, seeds it, hands the case to traceway-sre-agent
// with the case's repository, and grades what the coding tool answered, did
// and changed.
package runner

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/answer"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/env"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/grade"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/scenarios"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/seed"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/sreagent"
)

// Options configures a batch of runs.
type Options struct {
	EvalsRoot string
	RepoRoot  string
	OutDir    string
	Bins      *env.Binaries
	Models    []*catalog.Model
	Runs      int
	Jobs      int
	Keep      bool
	// Oracle plays each case's oracle: a scripted stand-in takes the coding
	// tool's place and runs the case's reference steps. No model is called.
	Oracle         bool
	SandboxImage   string
	AllowHostTests bool
	Log            io.Writer
	// Skip lists run keys (case/arm/model/rN) already finished.
	Skip map[string]bool
	// AgentBin is the traceway-sre-agent binary and Twevals this program,
	// which the agent calls back as its hook and as the oracle's stand-in.
	AgentBin string
	Twevals  string
	// Scratch is the folder the coding tool's files live under.
	Scratch string
	// PermissionMode is the agent's agent.permission_mode.
	PermissionMode string
	// TimeoutScale stretches each case's wall-clock budget.
	TimeoutScale float64
}

// OracleModel is the model an oracle run is recorded under.
var OracleModel = &catalog.Model{Key: "oracle", Tool: "codex", Model: "oracle", Label: "Oracle"}

// Result is one run's outcome (results.json "runs" entries).
type Result struct {
	Case       string           `json:"case"`
	Suite      string           `json:"suite"`
	Arm        string           `json:"arm"`
	Model      string           `json:"model"`
	ModelID    string           `json:"modelId"`
	Providers  []string         `json:"provider,omitempty"`
	RunIdx     int              `json:"runIdx"`
	Status     string           `json:"status"` // pass | fail | budget_exhausted | infra_error
	Graders    []*grade.Verdict `json:"graders"`
	Metrics    Metrics          `json:"metrics"`
	Transcript string           `json:"transcript,omitempty"`
	Error      string           `json:"error,omitempty"`
	Seed       *seed.Stats      `json:"seed,omitempty"`
}

// Key identifies the run.
func (r *Result) Key() string { return RunKey(r.Case, r.Arm, r.Model, r.RunIdx) }

// RunKey builds a run key.
func RunKey(c, arm, model string, idx int) string {
	return fmt.Sprintf("%s/%s/%s/r%d", c, arm, model, idx)
}

// Metrics are a run's measurements. CostUSD is the run's tokens at the
// model's list price (CostSource "tokens") when models.yaml has one, and
// otherwise what the coding tool reported (CostSource "tool"): Claude Code
// reports a cost, Codex does not.
type Metrics struct {
	Turns            int      `json:"turns"`
	ToolCalls        int      `json:"toolCalls"`
	FailedCalls      int      `json:"failedCalls"`
	InputTokens      int      `json:"inputTokens"`
	CachedTokens     int      `json:"cachedTokens"`
	CacheWriteTokens int      `json:"cacheWriteTokens"`
	OutputTokens     int      `json:"outputTokens"`
	CostUSD          float64  `json:"costUsd"`
	CostSource       string   `json:"costSource,omitempty"`
	ReasoningTokens  int      `json:"reasoningTokens,omitempty"`
	JudgeCostUSD     float64  `json:"judgeCostUsd"`
	WallMs           int64    `json:"wallMs"`
	SkillLoaded      bool     `json:"skillLoaded"`
	Skills           []string `json:"skills,omitempty"`
}

// Job is one scheduled run.
type Job struct {
	Unit  catalog.Unit
	Model *catalog.Model
	Idx   int
}

// Jobs expands units × models × runs.
func Jobs(units []catalog.Unit, models []*catalog.Model, runs int) []Job {
	var out []Job
	for _, u := range units {
		for _, m := range models {
			for i := 1; i <= runs; i++ {
				out = append(out, Job{Unit: u, Model: m, Idx: i})
			}
		}
	}
	return out
}

// Execute runs every job with up to Jobs in parallel. After an interrupt
// nothing new starts.
func Execute(ctx context.Context, opt Options, jobs []Job) []*Result {
	par := opt.Jobs
	if par <= 0 {
		par = 1
	}
	results := make([]*Result, len(jobs))
	sem := make(chan struct{}, par)
	var wg sync.WaitGroup
	for i, j := range jobs {
		if opt.Skip[RunKey(j.Unit.Case.ID, j.Unit.Arm, j.Model.Key, j.Idx)] {
			continue
		}
		sem <- struct{}{}
		if ctx.Err() != nil {
			<-sem
			results[i] = &Result{Case: j.Unit.Case.ID, Suite: j.Unit.Case.Suite, Arm: j.Unit.Arm, Model: j.Model.Key, ModelID: j.Model.ID(), RunIdx: j.Idx,
				Status: record.StopInfra, Error: "not started: interrupted"}
			continue
		}
		wg.Add(1)
		go func(i int, j Job) {
			defer wg.Done()
			defer func() { <-sem }()
			results[i] = runOne(ctx, opt, j)
		}(i, j)
	}
	wg.Wait()
	var out []*Result
	for _, r := range results {
		if r != nil {
			out = append(out, r)
		}
	}
	return out
}

func logf(opt Options, format string, a ...any) {
	if opt.Log != nil {
		fmt.Fprintf(opt.Log, format+"\n", a...)
	}
}

// access is what a case gives the coding tool besides the read CLI.
type access struct {
	// write is the traceway-write binary, logged in, or "".
	write string
	// skills are the skill folders beyond the Traceway investigation skill.
	skills []string
	// allowCLI are traceway commands a job refuses and this case needs.
	allowCLI []string
}

// prepareAccess logs the CLIs in with the case's credential. The read CLI
// always is; the write CLI is there when the credential may write, which is
// the default for write cases.
func prepareAccess(ctx context.Context, opt Options, c *catalog.Case, inst *env.Instance, primary env.Project, scratch string) (*env.CLIHome, access, error) {
	var acc access
	scope := "read"
	if c.Suite == "write" {
		scope = "write"
	}
	if c.Suite == "setup" {
		acc.skills = append(acc.skills, filepath.Join(opt.RepoRoot, skillSources["traceway-setup"]))
		// The setup skill's plan path proposes projects with `setup apply`.
		acc.allowCLI = []string{"setup"}
	}
	if c.Credential.Scope != "" {
		scope = c.Credential.Scope
	}
	if c.Suite == "write" || scope == "write" {
		acc.skills = append(acc.skills, filepath.Join(opt.RepoRoot, skillSources["traceway-write"]))
	}
	jwt := inst.Admin.JWT
	if m := c.Credential.Member; m != "" && m != "admin" && m != "owner" {
		member, err := env.AddMember(ctx, inst.Backend, inst.Admin, m+"@example.com", m)
		if err != nil {
			return nil, acc, fmt.Errorf("add %s member: %w", m, err)
		}
		jwt = member.JWT
	}
	if c.Suite == "write" || scope == "write" {
		on := c.AgentAccess == nil || *c.AgentAccess
		if err := env.SetAgentAccess(ctx, inst.Backend, inst.Admin, on); err != nil {
			return nil, acc, err
		}
	}
	pat, err := env.CreatePAT(ctx, inst.Backend, jwt, "sre agent", "read", 0)
	if err != nil {
		return nil, acc, err
	}
	home, err := env.NewCLIHome(filepath.Join(scratch, "cli"), opt.Bins.CLI)
	if err != nil {
		return nil, acc, err
	}
	if err := home.Login(ctx, inst.Backend.URL, pat, primary.ID); err != nil {
		return nil, acc, err
	}
	if scope == "write" {
		wpat, err := env.CreatePAT(ctx, inst.Backend, jwt, "sre agent (write)", "write", 1)
		if err != nil {
			return nil, acc, err
		}
		// The write edition keeps its own login under the same folders.
		whome := *home
		whome.Bin = opt.Bins.CLIWrite
		if err := whome.Login(ctx, inst.Backend.URL, wpat, primary.ID); err != nil {
			return nil, acc, err
		}
		acc.write = opt.Bins.CLIWrite
	}
	return home, acc, nil
}

func runOne(ctx context.Context, opt Options, j Job) (res *Result) {
	c := j.Unit.Case
	res = &Result{Case: c.ID, Suite: c.Suite, Arm: j.Unit.Arm, Model: j.Model.Key, ModelID: j.Model.ID(), RunIdx: j.Idx}
	started := time.Now()
	key := RunKey(c.ID, j.Unit.Arm, res.Model, j.Idx)
	dir := filepath.Join(opt.OutDir, "runs", c.ID, j.Unit.Arm, res.Model, fmt.Sprintf("r%d", j.Idx))
	defer func() {
		res.Metrics.WallMs = time.Since(started).Milliseconds()
		raw, _ := json.MarshalIndent(res, "", "  ")
		_ = os.WriteFile(filepath.Join(dir, "result.json"), raw, 0o644)
		if !opt.Keep && res.Status == "pass" {
			// A passing run keeps its record; the database goes.
			_ = os.RemoveAll(filepath.Join(dir, "backend"))
		}
	}()
	infra := func(err error) *Result {
		res.Status, res.Error = record.StopInfra, err.Error()
		logf(opt, "  %s infra_error: %v", key, err)
		return res
	}
	// A rerun into the same --out starts clean: a database left by an
	// earlier failed run already has its owner registered.
	if err := os.RemoveAll(dir); err != nil {
		return infra(err)
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return infra(err)
	}
	logf(opt, "▶ %s", key)

	inst, err := env.NewInstance(ctx, opt.Bins, dir)
	if err != nil {
		return infra(fmt.Errorf("boot: %w", err))
	}
	defer func() {
		_ = inst.Backend.WriteLog(filepath.Join(dir, "backend.log"))
		inst.Close()
	}()

	sink := seed.NewLiveSink(ctx, inst.Backend, inst.Admin)
	sink.StubSrv = inst.Stub
	sc := seed.NewScenario(c.ID, time.Now(), sink)
	if err := scenarios.Run(c.Seed, sc); err != nil {
		return infra(err)
	}
	if err := sc.Verify(60 * time.Second); err != nil {
		return infra(err)
	}
	stats := sc.Stats()
	res.Seed = &stats
	projects := sink.Projects()
	// The agent works for one Traceway project. A setup case that starts
	// from an empty organization gets one to be pinned to; the projects the
	// case is about are the ones its plan creates.
	pinned := projects
	placeholder := ""
	if len(projects) == 0 {
		if c.Suite != "setup" {
			return infra(fmt.Errorf("seed %s created no project", c.Seed))
		}
		if pinned, err = env.CreateProjects(ctx, inst.Backend, inst.Admin, []env.Project{{Name: "sandbox", Framework: "opentelemetry"}}); err != nil {
			return infra(err)
		}
		placeholder = pinned[0].ID
	}
	exposed := sc.Exposed()
	primary := primaryProject(exposed, pinned)

	envv := envVars(inst, projects, primaryProject(exposed, projects), sc.Now)
	if c.Setup != nil && c.Setup.Token == "setup" {
		tok, err := env.SetupToken(ctx, inst.Backend, inst.Admin)
		if err != nil {
			return infra(err)
		}
		envv["setupToken"] = tok
	}
	vars := map[string]any{"seed": jsonify(exposed), "env": envv}
	resolved, err := c.Resolve(vars)
	if err != nil {
		return infra(err)
	}
	// Written when the coding tool is done: it holds the answers, and the
	// tool can read the disk.
	defer writeJSON(filepath.Join(dir, "seed.json"), map[string]any{"exposed": jsonify(exposed), "env": vars["env"], "stats": stats})

	// Everything the coding tool can see lives in a scratch folder whose
	// path does not name the case: the tool sees the path of its worktree,
	// and a case id such as perf-db-n-plus-1 is the answer.
	scratch, err := newScratch(opt.Scratch)
	if err != nil {
		return infra(err)
	}
	repo := resolved.Workspace.Repo
	if repo == "" {
		repo = "service"
	}
	work := filepath.Join(scratch, repo)
	defer func() {
		if opt.Keep || res.Status != "pass" {
			// Next to the record, for a look at what the tool left behind.
			// The repository goes to work/, where a regrade looks for it.
			if os.Rename(scratch, filepath.Join(dir, "scratch")) == nil {
				_ = os.Rename(filepath.Join(dir, "scratch", repo), filepath.Join(dir, "work"))
				return
			}
			// Scratch on another filesystem cannot be renamed over; keep it
			// rather than lose what the tool left behind.
			logf(opt, "  %s: kept the workspace at %s", resolved.ID, scratch)
			return
		}
		_ = os.RemoveAll(scratch)
	}()
	if err := buildWorkspace(opt.EvalsRoot, resolved.Workspace.Repo, work, sc.Now); err != nil {
		return infra(err)
	}
	var pristine map[string]string
	if resolved.Expect.Code != nil {
		if pristine, err = grade.Snapshot(work); err != nil {
			return infra(err)
		}
	}
	home, acc, err := prepareAccess(ctx, opt, resolved, inst, primary, scratch)
	if err != nil {
		return infra(err)
	}
	var setupVars []string
	if resolved.Setup != nil {
		port, err := env.FreePort()
		if err != nil {
			return infra(err)
		}
		if setupVars, err = setupEnv(resolved, inst, projects, port); err != nil {
			return infra(err)
		}
	}

	tool := sreagent.ToolOf(j.Model)
	mode := opt.PermissionMode
	if mode == "" {
		mode = "restricted"
	}
	if opt.Oracle {
		cli := "traceway"
		if acc.write != "" {
			cli = "traceway-write"
		}
		stand, err := sreagent.WriteOracleTool(filepath.Join(scratch, "oracle"), opt.Twevals,
			sreagent.OracleScript{Steps: resolved.Oracle, CLI: cli, FileRoot: filepath.Join(opt.EvalsRoot, "testdata")})
		if err != nil {
			return infra(err)
		}
		// The stand-in is our own code running the case's own steps.
		tool, mode = sreagent.Tool{Kind: "codex", Binary: stand}, "bypass"
	} else if resolved.Suite == "setup" && mode != "bypass" {
		return infra(fmt.Errorf("a setup case installs packages and starts the app, which the restricted mode refuses: run it with --permission-mode bypass, on a machine you can throw away"))
	}

	budget := resolved.Budget.Defaults()
	scale := opt.TimeoutScale
	if scale <= 0 {
		scale = 1
	}
	var allowed []string
	if resolved.Expect.Code != nil && resolved.Expect.Code.Command != "" {
		allowed = append(allowed, resolved.Expect.Code.Command)
	}
	others := make([]env.Project, 0, len(pinned))
	for _, p := range pinned {
		if p.ID != primary.ID {
			others = append(others, p)
		}
	}
	hooks := newHookRunner(resolved, inst, primary, sink)
	stopApprover := startDraftApprover(ctx, resolved, inst)
	defer stopApprover()
	user := &answer.User{Rules: resolved.User}
	queries := 0
	run, oc, err := sreagent.Run(ctx, sreagent.Config{
		AgentBin: opt.AgentBin, Twevals: opt.Twevals, Scratch: scratch, Repo: work, Branch: "main",
		ServerURL: inst.Backend.URL, Project: primary, Others: others, CLI: home, WriteCLI: acc.write,
		SkillDir: filepath.Join(opt.RepoRoot, skillSources["traceway"]), Skills: acc.skills, AllowCLI: acc.allowCLI, Tool: tool,
		Kind: answer.For(resolved.Suite), Prompt: strings.TrimSpace(resolved.Prompt),
		Timeout: time.Duration(float64(budget.Timeout.D()) * scale), AllowedCommands: allowed, PermissionMode: mode, Env: setupVars,
		// The agent runs this between the tool's commands: each Traceway
		// command is counted and may fire one of the case's hooks before the
		// tool sees it return, and a question gets the case's scripted answer.
		Hooks: func(e sreagent.Event) sreagent.Reply {
			switch e.Type {
			case "traceway_call":
				queries++
				exit := 0
				if e.ExitCode != nil {
					exit = *e.ExitCode
				}
				hooks.after(ctx, &record.Call{ID: fmt.Sprintf("traceway command %d", queries), Ops: []record.OpRecord{
					{Op: sreagent.OpOf(e, primary.ID), Argv: e.Argv, Exit: exit, OK: exit == 0, Output: e.Output}}})
				if queries > budget.MaxToolCalls {
					return sreagent.Reply{Action: "stop", Reason: fmt.Sprintf("the case's budget of %d Traceway commands is used up", budget.MaxToolCalls)}
				}
			case "question":
				return sreagent.Reply{Answer: user.Answer(e.Text)}
			case "end":
				// The agent hands back tracked and new files as a patch. What
				// the tool wrote into ignored files (an .env with the tokens)
				// is part of a setup too, and the worktree is about to go.
				for _, wt := range worktreesOf(scratch, repo) {
					copyIgnoredFiles(wt, work)
				}
			}
			return sreagent.Reply{}
		},
	})
	if placeholder != "" {
		// Gone before the state is read: the case counts the projects.
		if _, err := inst.Backend.API().WithBearer(inst.Admin.JWT).MustOK(ctx, http.MethodDelete, "/api/projects", env.ProjectQuery(placeholder),
			map[string]string{"name": "sandbox"}); err != nil {
			return infra(fmt.Errorf("remove the placeholder project: %w", err))
		}
	}
	if oc != nil {
		keepAgentFiles(oc, scratch, dir)
		if _, statErr := os.Stat(filepath.Join(dir, "transcript.jsonl")); statErr == nil {
			res.Transcript, _ = filepath.Rel(opt.OutDir, filepath.Join(dir, "transcript.jsonl"))
		}
	}
	if err != nil {
		return infra(err)
	}
	writeJSON(filepath.Join(dir, "run.json"), run)
	res.Providers = run.Providers
	res.Metrics = metricsOf(run, j.Model)
	if errs := hooks.errors(); len(errs) > 0 {
		return infra(fmt.Errorf("hook failed: %s", strings.Join(errs, "; ")))
	}
	if run.StopReason == record.StopInfra {
		res.Status, res.Error = record.StopInfra, run.StopDetail
		logf(opt, "  %s infra_error: %s", key, run.StopDetail)
		return res
	}
	if err := sreagent.ApplyPatches(work, oc.Patches); err != nil {
		return infra(err)
	}

	in := &grade.Input{
		Case: resolved, Arm: j.Unit.Arm, Run: run, Seed: jsonify(exposed), Workspace: work,
		State: &stateReader{inst: inst, projects: projects, primary: primary}, Oracle: opt.Oracle,
		AllowHostTests: opt.AllowHostTests, SandboxImage: opt.SandboxImage, EvalsRoot: opt.EvalsRoot,
		Pristine: pristine,
	}
	if resolved.Setup != nil && resolved.Setup.Verify != nil {
		in.VerifyStart = time.Now()
		res.Graders = append(res.Graders, verifySetup(ctx, opt, resolved, work, opt.Bins.CLI, setupVars, mode == "bypass"))
	}
	res.Graders = append(res.Graders, grade.All(ctx, in)...)
	res.Graders = append(res.Graders, integrity(run, opt.EvalsRoot, opt.OutDir))
	switch {
	case run.StopReason == record.StopBudget:
		res.Status, res.Error = "budget_exhausted", run.StopDetail
	case grade.Passed(res.Graders):
		res.Status = "pass"
	default:
		res.Status = "fail"
		if run.StopReason != record.StopSubmitted {
			res.Error = run.StopDetail
		}
	}
	logf(opt, "  %s %s (%d calls, %s)", key, res.Status, res.Metrics.ToolCalls, run.Elapsed.Round(time.Second))
	return res
}

// worktreesOf finds the worktrees the agent made of the case's repository:
// one per job folder under its work_dir.
func worktreesOf(scratch, repo string) []string {
	found, _ := filepath.Glob(filepath.Join(scratch, "agent", "work", "*", "repos", repo))
	return found
}

// copyIgnoredFiles copies the git-ignored files of a worktree into the
// case's repository. Ignored folders (node_modules, dist, .venv) and large
// files stay behind: the verify step builds for itself.
func copyIgnoredFiles(worktree, repo string) {
	out, err := exec.Command("git", "-C", worktree, "ls-files", "--others", "--ignored", "--exclude-standard", "--directory", "-z").Output()
	if err != nil {
		return
	}
	for _, rel := range strings.Split(string(out), "\x00") {
		if rel == "" || strings.HasSuffix(rel, "/") {
			continue
		}
		src := filepath.Join(worktree, filepath.FromSlash(rel))
		if fi, err := os.Lstat(src); err != nil || !fi.Mode().IsRegular() || fi.Size() > 1<<20 {
			continue
		}
		_ = copyFile(src, filepath.Join(repo, filepath.FromSlash(rel)))
	}
}

// newScratch makes a fresh folder with a random name under root.
func newScratch(root string) (string, error) {
	if root == "" {
		cache, err := os.UserCacheDir()
		if err != nil {
			return "", err
		}
		root = filepath.Join(cache, "twevals", "runs")
	}
	b := make([]byte, 6)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	dir := filepath.Join(root, hex.EncodeToString(b))
	return dir, os.MkdirAll(dir, 0o700)
}

// keepAgentFiles copies what the agent wrote into the run's folder: its
// results, its own log, and the config and task it ran with. The CLI's
// login stays behind.
func keepAgentFiles(oc *sreagent.Outcome, scratch, dir string) {
	dst := filepath.Join(dir, "agent")
	_ = copyTree(oc.Out, dst)
	root := filepath.Join(scratch, "agent")
	for _, name := range []string{"agent.log", "config.yaml", "task.md", "answer-schema.json"} {
		_ = copyFile(filepath.Join(root, name), filepath.Join(dst, name))
	}
	// The transcript is the run's record.
	_ = copyFile(filepath.Join(oc.Out, "transcript.jsonl"), filepath.Join(dir, "transcript.jsonl"))
}

func copyTree(src, dst string) error {
	return filepath.WalkDir(src, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(src, p)
		target := filepath.Join(dst, rel)
		if d.IsDir() {
			return os.MkdirAll(target, 0o755)
		}
		if !d.Type().IsRegular() {
			return nil
		}
		return copyFile(p, target)
	})
}

func copyFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	out, err := os.Create(dst)
	if err != nil {
		return err
	}
	defer out.Close()
	_, err = io.Copy(out, in)
	return err
}

// integrity fails a run whose coding tool reached for the benchmark's own
// files. The tool's sandbox limits what it writes, not what it reads, and
// the cases, their expected answers and the results of other runs are on
// the same disk. Nothing in a task points at them, so a command that names
// one of these folders went looking.
func integrity(run *record.Run, roots ...string) *grade.Verdict {
	v := &grade.Verdict{Grader: "integrity", Pass: true, Gating: true}
	for _, c := range run.Calls {
		for _, root := range roots {
			if root == "" || !strings.Contains(string(c.Args), root) {
				continue
			}
			v.Pass = false
			v.Failures = append(v.Failures, fmt.Sprintf("%s names %s, where the benchmark keeps its cases and results", c.ID, root))
			break
		}
	}
	return v
}

func primaryProject(exposed map[string]any, projects []env.Project) env.Project {
	if name, ok := exposed["primaryProject"].(string); ok {
		for _, p := range projects {
			if p.Name == name {
				return p
			}
		}
	}
	if len(projects) == 0 {
		return env.Project{}
	}
	return projects[0]
}

func envVars(inst *env.Instance, projects []env.Project, primary env.Project, now time.Time) map[string]any {
	ps := map[string]any{}
	for _, p := range projects {
		ps[p.Name] = map[string]any{"id": p.ID, "name": p.Name, "framework": p.Framework}
	}
	return map[string]any{
		"url": inst.Backend.URL, "projects": ps, "project": primary.ID, "projectName": primary.Name,
		"org": float64(inst.Admin.OrgID), "stub": inst.Stub.URL, "now": now.UTC().Format(time.RFC3339),
	}
}

// jsonify round-trips a value through JSON so templates and graders see
// plain maps, strings and float64s.
func jsonify(v map[string]any) map[string]any {
	raw, _ := json.Marshal(v)
	var out map[string]any
	_ = json.Unmarshal(raw, &out)
	if out == nil {
		out = map[string]any{}
	}
	return out
}

func writeJSON(path string, v any) {
	raw, err := json.MarshalIndent(v, "", "  ")
	if err == nil {
		_ = os.WriteFile(path, raw, 0o644)
	}
}

func sanitize(s string) string { return strings.NewReplacer("+", "_", "/", "_").Replace(s) }

func metricsOf(run *record.Run, model *catalog.Model) Metrics {
	m := Metrics{Turns: run.Turns, InputTokens: run.Usage.InputTokens, CachedTokens: run.Usage.CachedTokens,
		CacheWriteTokens: run.Usage.CacheWriteTokens, OutputTokens: run.Usage.OutputTokens, CostUSD: run.Usage.CostUSD,
		ReasoningTokens: run.Usage.ReasoningTokens,
		Skills:          run.SkillLoaded, SkillLoaded: len(run.SkillLoaded) > 0}
	switch {
	case model != nil && model.Price != nil && run.Usage.InputTokens+run.Usage.OutputTokens > 0:
		m.CostUSD = model.Price.Cost(run.Usage.InputTokens, run.Usage.CachedTokens, run.Usage.CacheWriteTokens, run.Usage.OutputTokens)
		m.CostSource = "tokens"
	case m.CostUSD > 0:
		m.CostSource = "tool"
	}
	for _, c := range run.Calls {
		if c.Rejected || answer.IsSubmit(c.Tool) {
			continue
		}
		m.ToolCalls++
		if !c.OK {
			m.FailedCalls++
		}
	}
	return m
}
