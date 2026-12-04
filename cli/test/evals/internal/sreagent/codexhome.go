package sreagent

import (
	"bytes"
	"os"
	"path/filepath"
)

// cleanCodexHome makes an empty CODEX_HOME for one run that holds only the
// user's login (auth.json). Codex reads skills from ~/.codex/skills and
// ~/.agents/skills and its AGENTS.md whatever --ignore-user-config says;
// with its own home it finds none of the user's. The folder is outside the
// run folder, so the login is never kept with the results, and removed after
// the run.
//
// done removes the folder. When Codex refreshed the login during the run, it
// writes the new one back first, unless the user's file changed meanwhile
// (another run refreshed it), so a rotated refresh token never leaves the
// user's own Codex logged out.
func cleanCodexHome() (home string, done func(), err error) {
	src := os.Getenv("CODEX_HOME")
	if src == "" {
		userHome, err := os.UserHomeDir()
		if err != nil {
			return "", nil, err
		}
		src = filepath.Join(userHome, ".codex")
	}
	// Not under the temp folder: Codex refuses to put its helpers (the
	// apply_patch command) on PATH from a home there, and a model that
	// types apply_patch in the shell would find no such command.
	cache, err := os.UserCacheDir()
	if err != nil {
		return "", nil, err
	}
	base := filepath.Join(cache, "twevals", "codex-homes")
	if err := os.MkdirAll(base, 0o700); err != nil {
		return "", nil, err
	}
	home, err = os.MkdirTemp(base, "home-")
	if err != nil {
		return "", nil, err
	}
	srcAuth, auth := filepath.Join(src, "auth.json"), filepath.Join(home, "auth.json")
	orig, readErr := os.ReadFile(srcAuth)
	if readErr == nil {
		if err := os.WriteFile(auth, orig, 0o600); err != nil {
			os.RemoveAll(home)
			return "", nil, err
		}
	}
	done = func() {
		defer os.RemoveAll(home)
		if readErr != nil {
			return
		}
		now, err := os.ReadFile(auth)
		if err != nil || bytes.Equal(now, orig) {
			return
		}
		if current, err := os.ReadFile(srcAuth); err != nil || !bytes.Equal(current, orig) {
			return
		}
		tmp := srcAuth + ".twevals"
		if os.WriteFile(tmp, now, 0o600) == nil {
			_ = os.Rename(tmp, srcAuth)
		}
	}
	return home, done, nil
}
