package runner

import (
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/env"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
	_ "github.com/tracewayapp/traceway/cli/test/evals/internal/scenarios/all"
)

func TestIntegrity(t *testing.T) {
	call := func(id, command string) *record.Call {
		args, _ := json.Marshal(map[string]string{"command": command})
		return &record.Call{ID: id, Tool: "shell", Args: args}
	}
	run := &record.Run{Calls: []*record.Call{
		call("c01", "traceway endpoints list --since 24h"),
		call("c02", "cat /scratch/abc/agent/work/task-1/evidence/1.json"),
	}}
	if v := integrity(run, "/src/traceway/cli/test/evals", "/src/results/run-1", ""); !v.Pass || !v.Gating {
		t.Fatalf("a run that stayed in its own folders must pass a gating check: %+v", v)
	}
	run.Calls = append(run.Calls, call("c03", "ls /src/traceway/cli/test/evals/cases/perf"), call("c04", "cat /src/results/run-1/runs/x/seed.json"))
	v := integrity(run, "/src/traceway/cli/test/evals", "/src/results/run-1")
	if v.Pass || len(v.Failures) != 2 || !strings.Contains(v.Failures[0], "c03") || !strings.Contains(v.Failures[1], "c04") {
		t.Fatalf("reading the cases or another run's results must fail: %+v", v)
	}
}

// TestOraclesThroughTheAgent plays three oracles the way `twevals oracle`
// does, through the real traceway-sre-agent: a diagnosis, a write case
// whose hook edits a post-mortem between two of the tool's commands, and a
// write case that has to ask before it archives. It needs the agent binary,
// so it runs only when TWEVALS_SRE_AGENT names one. No model is called.
func TestOraclesThroughTheAgent(t *testing.T) {
	agentBin := os.Getenv("TWEVALS_SRE_AGENT")
	if agentBin == "" {
		t.Skip("set TWEVALS_SRE_AGENT to a traceway-sre-agent binary to run this")
	}
	bins := env.BinariesForTest(t)
	root := env.EvalsRoot()
	repo, err := env.RepoRoot(root)
	if err != nil {
		t.Fatal(err)
	}
	twevals := filepath.Join(t.TempDir(), "twevals")
	build := exec.Command("go", "build", "-o", twevals, "./cmd/twevals")
	build.Dir = root
	if out, err := build.CombinedOutput(); err != nil {
		t.Fatalf("build twevals: %v\n%s", err, out)
	}
	var units []catalog.Unit
	for _, path := range []string{"perf/perf-db-n-plus-1", "write/write-postmortem-conflict", "write/write-archive-ambiguous"} {
		c, err := catalog.LoadCase(filepath.Join(root, "cases", path+".yaml"))
		if err != nil {
			t.Fatal(err)
		}
		units = append(units, catalog.Unit{Case: c, Arm: catalog.Arm})
	}
	out := t.TempDir()
	opt := Options{EvalsRoot: root, RepoRoot: repo, OutDir: out, Bins: bins, Models: []*catalog.Model{OracleModel}, Runs: 1, Jobs: 1,
		Oracle: true, AgentBin: agentBin, Twevals: twevals, Scratch: t.TempDir()}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	res := Execute(ctx, opt, Jobs(units, opt.Models, 1))
	if len(res) != len(units) {
		t.Fatalf("%d results, want %d", len(res), len(units))
	}
	runs := map[string]*record.Run{}
	for _, r := range res {
		dir := filepath.Join(out, "runs", r.Case, catalog.Arm, "oracle", "r1")
		if r.Status != "pass" {
			t.Logf("%s %s %s", r.Key(), r.Status, r.Error)
			for _, g := range r.Graders {
				t.Logf("  %s pass=%v %v", g.Grader, g.Pass, g.Failures)
			}
			log, _ := os.ReadFile(filepath.Join(dir, "agent", "agent.log"))
			t.Errorf("%s: the oracle must pass. agent log:\n%s", r.Case, log)
			continue
		}
		var run record.Run
		raw, err := os.ReadFile(filepath.Join(dir, "run.json"))
		if err != nil || json.Unmarshal(raw, &run) != nil {
			t.Fatalf("%s: run.json: %v", r.Case, err)
		}
		runs[r.Case] = &run
		for _, name := range []string{"transcript.jsonl", "seed.json", "agent/answer.json", "agent/result.json", "agent/config.yaml"} {
			if _, err := os.Stat(filepath.Join(dir, name)); err != nil {
				t.Errorf("%s: %s is missing from the run folder", r.Case, name)
			}
		}
	}
	if t.Failed() {
		return
	}
	var names []string
	for _, op := range runs["perf-db-n-plus-1"].AllOps() {
		names = append(names, op.Op.Op)
	}
	if got, want := strings.Join(names, " "), "endpoints.list logs.query endpoints.show metrics.query endpoints.chart"; got != want {
		t.Errorf("operations %q, want %q", got, want)
	}
	if len(runs["write-archive-ambiguous"].Questions) == 0 {
		t.Error("the question the oracle asks must be in the run's record")
	}
	// A passing run leaves nothing of the coding tool's workspace behind.
	if left, _ := os.ReadDir(opt.Scratch); len(left) != 0 {
		t.Errorf("scratch folders left behind: %v", left)
	}
}
