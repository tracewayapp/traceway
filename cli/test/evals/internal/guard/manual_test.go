package guard

import (
	"strings"
	"testing"
)

func envOf(kv map[string]string) func(string) string {
	return func(k string) string { return kv[k] }
}

// TestAuthorizeLocal: a run spends through a coding tool's own login, so it
// never starts in CI, and locally only after yes is typed on a terminal.
func TestAuthorizeLocal(t *testing.T) {
	try := func(env map[string]string, tty bool, typed string) (string, error) {
		var out strings.Builder
		err := AuthorizeLocal(Request{Command: "run", StdinTTY: tty, Getenv: envOf(env), Preflight: "PREFLIGHT", In: strings.NewReader(typed), Out: &out})
		return out.String(), err
	}
	for name, env := range map[string]map[string]string{
		"a dispatched workflow": {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "workflow_dispatch"},
		"any CI":                {"CI": "1"},
		"another CI":            {"BUILDKITE": "true"},
	} {
		if out, err := try(env, true, "yes\n"); err == nil || out != "" {
			t.Errorf("%s: must be refused before any prompt, got %v %q", name, err, out)
		}
	}
	if _, err := try(nil, false, "yes\n"); err == nil || !strings.Contains(err.Error(), "not a terminal") {
		t.Errorf("without a terminal: %v", err)
	}
	for _, typed := range []string{"y\n", "\n", "Yes please\n", ""} {
		if _, err := try(nil, true, typed); err == nil || !strings.Contains(err.Error(), "not confirmed") {
			t.Errorf("typed %q: %v", typed, err)
		}
	}
	out, err := try(nil, true, "yes\n")
	if err != nil || !strings.Contains(out, "PREFLIGHT") {
		t.Errorf("a typed yes after the preflight must pass, got %v %q", err, out)
	}
}
