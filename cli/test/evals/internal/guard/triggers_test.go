package guard

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func repoRoot(t *testing.T) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for d := dir; ; d = filepath.Dir(d) {
		if _, err := os.Stat(filepath.Join(d, ".github", "workflows")); err == nil {
			return d
		}
		if filepath.Dir(d) == d {
			t.Fatal("no .github/workflows above " + dir)
		}
	}
}

// TestNoWorkflowStartsARun is the tripwire: it fails when a workflow or a
// composite action of this repository starts an eval run.
func TestNoWorkflowStartsARun(t *testing.T) {
	if err := CheckWorkflows(filepath.Join(repoRoot(t), ".github", "workflows")); err != nil {
		t.Fatal(err)
	}
}

// TestJustfileNeverRunsEvals: `just`, `just check` and `just test` never
// reach the recipe that starts a run.
func TestJustfileNeverRunsEvals(t *testing.T) {
	if err := CheckJustfile(filepath.Join(repoRoot(t), "cli", "justfile")); err != nil {
		t.Fatal(err)
	}
}

func TestCheckJustfileRejectsRunRecipes(t *testing.T) {
	base := "default: test\n\ntest:\n    go test ./...\n\neval-run *args:\n    cd test/evals && go run ./cmd/twevals run {{args}}\n\neval-harness:\n    cd test/evals && go run ./cmd/twevals oracle --all\n"
	cases := map[string]struct {
		file string
		want string
	}{
		"clean":            {base, ""},
		"oracles are free": {strings.Replace(base, "test:\n    go test ./...", "test: eval-harness\n    go test ./...", 1), ""},
		"dependency":       {strings.Replace(base, "test:\n    go test ./...", "test: eval-run\n    go test ./...", 1), "eval-run"},
		"just call":        {base + "\ncheck:\n    just eval-run --preset smoke\n", "check"},
		"inline":           {base + "\ncheck:\n    cd test/evals && go run ./cmd/twevals run --models opus\n", "check"},
		"continued line":   {base + "\ncheck:\n    go run ./cmd/twevals \\\n      run --models opus\n", "check"},
		"alias":            {base + "\nalias e := eval-run\n\ncheck: e\n", "eval-run"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "justfile")
			if err := os.WriteFile(path, []byte(c.file), 0o644); err != nil {
				t.Fatal(err)
			}
			err := CheckJustfile(path)
			if c.want == "" {
				if err != nil {
					t.Fatalf("unexpected error: %v", err)
				}
				return
			}
			if err == nil || !strings.Contains(err.Error(), c.want) {
				t.Fatalf("got %v, want an error naming %q", err, c.want)
			}
		})
	}
}

func TestCheckWorkflowsRejectsRuns(t *testing.T) {
	cases := map[string]struct {
		files map[string]string
		want  string
	}{
		"clean":     {map[string]string{"workflows/cli.yml": "on: push\njobs:\n  t:\n    steps:\n      - run: just test\n"}, ""},
		"oracles":   {map[string]string{"workflows/evals.yml": "on: push\njobs:\n  t:\n    steps:\n      - run: go run ./cmd/twevals oracle --all\n"}, ""},
		"a run":     {map[string]string{"workflows/nightly.yml": "on: schedule\njobs:\n  t:\n    steps:\n      - run: go run ./cmd/twevals run --models opus\n"}, "nightly.yml"},
		"dispatch":  {map[string]string{"workflows/manual.yml": "on: workflow_dispatch\njobs:\n  t:\n    steps:\n      - run: |\n          twevals \\\n            run --preset smoke\n"}, "manual.yml"},
		"recipe":    {map[string]string{"workflows/x.yaml": "on: push\njobs:\n  t:\n    steps:\n      - run: just eval-run\n"}, "x.yaml"},
		"an action": {map[string]string{"workflows/ci.yml": "on: push\n", "actions/evals/action.yml": "runs:\n  steps:\n    - run: twevals run\n"}, "action.yml"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			root := t.TempDir()
			for rel, body := range c.files {
				path := filepath.Join(root, rel)
				if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
					t.Fatal(err)
				}
			}
			err := CheckWorkflows(filepath.Join(root, "workflows"))
			if c.want == "" {
				if err != nil {
					t.Fatalf("unexpected error: %v", err)
				}
				return
			}
			if err == nil || !strings.Contains(err.Error(), c.want) {
				t.Fatalf("got %v, want an error naming %q", err, c.want)
			}
		})
	}
}
