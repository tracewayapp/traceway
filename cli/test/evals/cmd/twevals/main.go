// Command twevals runs the Traceway agent benchmark: each case is seeded
// into a Traceway instance of its own and handed to traceway-sre-agent,
// which starts a real coding tool on it.
//
// Manual only. `twevals run` starts a coding tool on that tool's own login,
// so it refuses every CI context and needs a confirmation typed on a
// terminal. `twevals oracle` calls no model and is free.
package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/signal"
	"syscall"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/sreagent"
)

const usage = `twevals: the Traceway agent benchmark, run through traceway-sre-agent (manual only)

Free:
  twevals list    [--preset P] [--suites S] [--tags T] [--cases GLOB]
  twevals oracle  [--all | <case-id>... | --suites S] [-j N] [--keep] [--out DIR] [--agent-bin PATH]
  twevals run     ... --plan
  twevals env up  <case-id>
  twevals report  <run-dir>... [--merge] [--replace] [--out DIR]
  twevals regrade <run-dir> [--out DIR]
  twevals compare <run-dir> [baseline.json]
  twevals baseline update <run-dir> [--out baseline.json]

Starts a coding tool on its own login (guarded, see README):
  twevals run     [selection] --models astra-6.2 [--runs N] [-j N] [--agent-bin PATH] [--permission-mode restricted|bypass]
                  [--timeout-scale X] [--keep] [--out DIR]

Selection flags: --preset smoke|core, --cases (comma-separated ids or globs; overrides the preset), --suites, --tags.
list defaults to --preset core, run to --preset smoke. Both run and oracle need a traceway-sre-agent binary that has the
task command (--agent-bin, else TWEVALS_SRE_AGENT, else PATH). oracle plays each case's reference steps through the agent
with a scripted stand-in for the coding tool and writes results.json and summary.md to --out (default
.cache/oracle/<timestamp>). run into an --out that holds a run continues it. regrade runs the offline graders (answer,
trajectory, grounding, report) again over a run directory's stored records and keeps the state, hidden-test and setup
verdicts; it rewrites the directory's results.json and summary.md unless --out names another place.
Exit codes: 0 ok, 1 a regression, a failed oracle or an error, 2 bad usage or partial (infra_error above 10%).
`

func main() {
	// The helpers the agent starts during a run keep the default signal
	// handling, so the agent can stop them.
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case sreagent.HookCommand:
			os.Exit(sreagent.HookMain(os.Args[2:]))
		case sreagent.OracleCommand:
			os.Exit(sreagent.OracleMain(os.Args[2:]))
		}
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	var err error
	args := os.Args[2:]
	switch os.Args[1] {
	case "list":
		err = cmdList(args)
	case "run":
		err = cmdRun(ctx, args)
	case "oracle":
		err = cmdOracle(ctx, args)
	case "env":
		if len(args) == 0 || args[0] != "up" {
			err = errors.New("usage: twevals env up <case-id>")
			break
		}
		err = cmdEnvUp(ctx, args[1:])
	case "report":
		err = cmdReport(args)
	case "regrade":
		err = cmdRegrade(args)
	case "compare":
		err = cmdCompare(args)
	case "baseline":
		if len(args) == 0 || args[0] != "update" {
			err = errors.New("usage: twevals baseline update <run-dir>")
			break
		}
		err = cmdBaselineUpdate(args[1:])
	case "-h", "--help", "help":
		fmt.Print(usage)
		return
	default:
		err = &exitError{2, fmt.Sprintf("unknown command %q (twevals help lists them)", os.Args[1])}
	}
	if err != nil {
		var ex *exitError
		if errors.As(err, &ex) {
			if ex.msg != "" {
				fmt.Fprintln(os.Stderr, "twevals:", ex.msg)
			}
			os.Exit(ex.code)
		}
		fmt.Fprintln(os.Stderr, "twevals:", err)
		os.Exit(1)
	}
}

type exitError struct {
	code int
	msg  string
}

func (e *exitError) Error() string { return e.msg }
