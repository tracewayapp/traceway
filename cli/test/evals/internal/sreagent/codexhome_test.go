package sreagent

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestCleanCodexHome: only the login goes in, and a refreshed login comes
// back unless the user's changed meanwhile.
func TestCleanCodexHome(t *testing.T) {
	src := t.TempDir()
	t.Setenv("CODEX_HOME", src)
	t.Setenv("XDG_CACHE_HOME", t.TempDir())
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.MkdirAll(filepath.Join(src, "skills", "mine"), 0o755))
	must(os.WriteFile(filepath.Join(src, "auth.json"), []byte(`{"v":1}`), 0o600))
	must(os.WriteFile(filepath.Join(src, "AGENTS.md"), []byte("personal"), 0o600))

	home, done, err := cleanCodexHome()
	must(err)
	if !strings.Contains(home, filepath.Join("twevals", "codex-homes")) {
		t.Errorf("the home %s must be under the user cache folder", home)
	}
	entries, _ := os.ReadDir(home)
	if len(entries) != 1 || entries[0].Name() != "auth.json" {
		t.Fatalf("the clean home holds %v, want only auth.json", entries)
	}
	must(os.WriteFile(filepath.Join(home, "auth.json"), []byte(`{"v":2}`), 0o600))
	done()
	if got, _ := os.ReadFile(filepath.Join(src, "auth.json")); string(got) != `{"v":2}` {
		t.Errorf("a refreshed login must be written back, got %s", got)
	}
	if _, err := os.Stat(home); !os.IsNotExist(err) {
		t.Error("the clean home must be removed")
	}

	// Another run refreshed the user's login first: leave it alone.
	home, done, err = cleanCodexHome()
	must(err)
	must(os.WriteFile(filepath.Join(home, "auth.json"), []byte(`{"v":3}`), 0o600))
	must(os.WriteFile(filepath.Join(src, "auth.json"), []byte(`{"v":4}`), 0o600))
	done()
	if got, _ := os.ReadFile(filepath.Join(src, "auth.json")); string(got) != `{"v":4}` {
		t.Errorf("a login changed meanwhile must win, got %s", got)
	}
}
