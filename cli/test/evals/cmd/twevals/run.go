package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"golang.org/x/term"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/env"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/guard"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/report"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/runner"
)

// runConfig is saved next to the results, so a second invocation into the
// same folder continues the same plan.
type runConfig struct {
	Selection      catalog.Selection `json:"selection"`
	Models         string            `json:"models"`
	Runs           int               `json:"runs"`
	Jobs           int               `json:"jobs"`
	PermissionMode string            `json:"permissionMode"`
	TimeoutScale   float64           `json:"timeoutScale"`
}

// agentBinary finds traceway-sre-agent: the flag, TWEVALS_SRE_AGENT, then
// PATH.
func agentBinary(flagValue string) (string, error) {
	name := flagValue
	if name == "" {
		name = os.Getenv("TWEVALS_SRE_AGENT")
	}
	if name == "" {
		name = "traceway-sre-agent"
	}
	path, err := exec.LookPath(name)
	if err != nil {
		return "", fmt.Errorf("%s not found: pass --agent-bin or set TWEVALS_SRE_AGENT to traceway-sre-agent 0.0.5 or newer, the release with the task command", name)
	}
	abs, err := filepath.Abs(path)
	if err != nil {
		return "", err
	}
	help, _ := exec.Command(abs, "task", "--help").CombinedOutput()
	if !strings.Contains(string(help), "--answer-schema") {
		return "", fmt.Errorf("%s has no task command: it needs a traceway-sre-agent that can run tasks", abs)
	}
	return abs, nil
}

func preflightText(units []catalog.Unit, models []*catalog.Model, cfg runConfig, agentBin string) string {
	var b strings.Builder
	b.WriteString("## Run preflight\n\n")
	fmt.Fprintf(&b, "Agent: %s\n", agentBin)
	fmt.Fprintf(&b, "Cases: %d · %d run(s) each · %d at a time · permission mode %s\n\n", len(units), cfg.Runs, cfg.Jobs, cfg.PermissionMode)
	b.WriteString("| Model | Coding tool | Model id | Effort | Runs |\n|---|---|---|---|---|\n")
	for _, m := range models {
		effort := m.Effort
		if effort == "" {
			effort = "tool default"
		}
		fmt.Fprintf(&b, "| %s | %s | `%s` | %s | %d |\n", m.Key, m.Tool, m.Model, effort, len(units)*cfg.Runs)
	}
	var budget time.Duration
	for _, u := range units {
		budget += time.Duration(float64(u.Case.Budget.Defaults().Timeout.D()) * cfg.TimeoutScale)
	}
	total := budget * time.Duration(cfg.Runs*len(models))
	fmt.Fprintf(&b, "\nEach run may use its case's whole time budget: at most %s of coding tool time in total.\n", total.Round(time.Minute))
	setup := 0
	for _, u := range units {
		if u.Case.Suite == "setup" {
			setup++
		}
	}
	if setup > 0 && cfg.PermissionMode != "bypass" {
		fmt.Fprintf(&b, "\n%d setup case(s) are selected. They install packages and start the app, which the restricted mode refuses: they will not run without --permission-mode bypass.\n", setup)
	}
	return b.String()
}

func cmdRun(ctx context.Context, args []string) error {
	fs := flag.NewFlagSet("run", flag.ExitOnError)
	var sf selFlags
	sf.bind(fs)
	models := fs.String("models", "", "comma-separated model keys from models.yaml (required)")
	runs := fs.Int("runs", 1, "repeats per case, 1-3")
	jobs := fs.Int("j", 1, "parallel runs")
	keep := fs.Bool("keep", false, "keep every run's scratch folder (repository, agent files)")
	out := fs.String("out", "", "results directory (default results/<time>); an existing one is continued")
	agentBin := fs.String("agent-bin", "", "traceway-sre-agent binary (default: TWEVALS_SRE_AGENT, then PATH)")
	mode := fs.String("permission-mode", "restricted", "the agent's agent.permission_mode: restricted or bypass")
	scale := fs.Float64("timeout-scale", 1, "multiply every case's time budget")
	plan := fs.Bool("plan", false, "print the preflight and stop")
	_ = fs.Parse(args)

	ws, err := load()
	if err != nil {
		return err
	}
	cfg := runConfig{Selection: sf.selection(), Models: *models, Runs: *runs, Jobs: *jobs, PermissionMode: *mode, TimeoutScale: *scale}
	skip := map[string]bool{}
	var prev *report.Results
	if *out != "" {
		if raw, err := os.ReadFile(filepath.Join(*out, "config.json")); err == nil {
			if err := json.Unmarshal(raw, &cfg); err != nil {
				return fmt.Errorf("%s/config.json: %w", *out, err)
			}
			if prev, err = report.Load(*out); err == nil {
				for _, r := range prev.Runs {
					if r.Status != "infra_error" {
						skip[r.Key()] = true
					}
				}
			} else if _, statErr := os.Stat(filepath.Join(*out, "results.json")); statErr == nil {
				// Continuing past a results.json that does not parse would
				// run every case again and then overwrite it.
				return err
			}
		}
	}
	if cfg.Models == "" {
		return &exitError{2, "--models is required: " + strings.Join(ws.models.Keys(), ", ")}
	}
	if cfg.Runs < 1 || cfg.Runs > 3 {
		return &exitError{2, fmt.Sprintf("--runs must be between 1 and 3, got %d", cfg.Runs)}
	}
	if cfg.PermissionMode != "restricted" && cfg.PermissionMode != "bypass" {
		return &exitError{2, "--permission-mode must be restricted or bypass"}
	}
	if cfg.TimeoutScale <= 0 || cfg.TimeoutScale > 10 {
		return &exitError{2, "--timeout-scale must be above 0 and at most 10"}
	}
	chosen, err := ws.models.ParseModelList(cfg.Models)
	if err != nil {
		return &exitError{2, err.Error()}
	}
	units, err := catalog.Select(ws.cases, ws.presets, cfg.Selection)
	if err != nil {
		return err
	}
	agent, err := agentBinary(*agentBin)
	if err != nil {
		return &exitError{2, err.Error()}
	}
	preflight := preflightText(units, chosen, cfg, agent)
	if *plan {
		fmt.Print(preflight)
		return nil
	}
	if err := guard.AuthorizeLocal(guard.Request{Command: "run", StdinTTY: term.IsTerminal(int(os.Stdin.Fd())), Getenv: os.Getenv,
		Preflight: preflight, In: os.Stdin, Out: os.Stderr}); err != nil {
		return &exitError{2, err.Error()}
	}
	self, err := os.Executable()
	if err != nil {
		return err
	}

	runID := time.Now().UTC().Format("20060102-150405")
	outDir := *out
	if outDir == "" {
		outDir = filepath.Join(ws.root, "results", runID)
	} else {
		runID = filepath.Base(outDir)
	}
	if outDir, err = filepath.Abs(outDir); err != nil {
		return err
	}
	if err := os.MkdirAll(outDir, 0o755); err != nil {
		return err
	}
	cfgRaw, _ := json.MarshalIndent(cfg, "", "  ")
	_ = os.WriteFile(filepath.Join(outDir, "config.json"), cfgRaw, 0o644)
	_ = os.WriteFile(filepath.Join(outDir, "preflight.md"), []byte(preflight), 0o644)

	bins, err := env.BuildBinaries(ws.repo, filepath.Join(ws.root, ".cache"))
	if err != nil {
		return err
	}
	opt := runner.Options{EvalsRoot: ws.root, RepoRoot: ws.repo, OutDir: outDir, Bins: bins, Models: chosen, Runs: cfg.Runs, Jobs: cfg.Jobs,
		Keep: *keep, Log: os.Stderr, Skip: skip, AllowHostTests: os.Getenv("TWEVALS_HOST_TESTS") == "1",
		AgentBin: agent, Twevals: self, Scratch: os.Getenv("TWEVALS_SCRATCH"), PermissionMode: cfg.PermissionMode, TimeoutScale: cfg.TimeoutScale}
	opt.SandboxImage = sandboxImage(ctx, ws, units)
	header := report.NewHeader(ws.repo, runID, nil, bins.Hash, os.Args)
	header.ModelsDigest = ws.models.Digest
	for _, m := range chosen {
		header.Models[m.Key] = m.ID()
	}
	header.Agent = agentVersion(agent)
	results := runner.Execute(ctx, opt, runner.Jobs(units, chosen, cfg.Runs))
	if prev != nil {
		results = mergeRuns(prev.Runs, results)
		if !prev.Header.Started.IsZero() {
			header.Started = prev.Header.Started
		}
	}
	header.Finished = time.Now().UTC()
	if err := report.Save(outDir, &report.Results{Header: header, Runs: results}); err != nil {
		return err
	}
	passed := 0
	for _, r := range results {
		if r.Status == "pass" {
			passed++
		} else {
			fmt.Fprintf(os.Stderr, "%s %s: %s\n", strings.ToUpper(r.Status), r.Key(), oneLine(r))
		}
	}
	fmt.Fprintf(os.Stderr, "\n%d/%d passed\nresults: %s\n", passed, len(results), outDir)
	return partialExit(results)
}

// agentVersion is what the agent binary says it is.
func agentVersion(agent string) string {
	v, err := exec.Command(agent, "--version").Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(v))
}

// partialExit turns a run that infra errors spoiled into exit code 2.
func partialExit(results []*runner.Result) error {
	infra := 0
	for _, r := range results {
		if r.Status == "infra_error" {
			infra++
		}
	}
	if len(results) > 0 && float64(infra)/float64(len(results)) > 0.10 {
		return &exitError{2, fmt.Sprintf("partial: %d of %d runs hit infra errors (run again with the same --out to retry them)", infra, len(results))}
	}
	return nil
}

// selection is run's selection: smoke unless one is given, so a run never
// defaults to the whole catalog.
func (s *selFlags) selection() catalog.Selection {
	if s.sel.Preset == "" && s.sel.Cases == "" && s.sel.Suites == "" && s.sel.Tags == "" {
		s.sel.Preset = "smoke"
	}
	return s.sel
}
