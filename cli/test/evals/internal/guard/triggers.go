package guard

import (
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

// runRe matches a command line that starts a run, also when a backslash
// continues it onto the next line, and the recipe that does.
var runRe = regexp.MustCompile(`twevals\S*[\s\\]+run\b|eval-run`)

// CheckWorkflows enforces that no workflow under a .github/workflows
// directory, and no composite action next to it, starts a run.
func CheckWorkflows(dir string) error {
	var files []string
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, e := range entries {
		if !e.IsDir() && isYAML(e.Name()) {
			files = append(files, filepath.Join(dir, e.Name()))
		}
	}
	actions := filepath.Join(dir, "..", "actions")
	_ = filepath.WalkDir(actions, func(p string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() && isYAML(d.Name()) {
			files = append(files, p)
		}
		return nil
	})
	for _, path := range files {
		name, _ := filepath.Rel(filepath.Dir(dir), path)
		raw, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if runRe.Match(raw) {
			return fmt.Errorf("%s starts an eval run; a run is started by hand on a developer machine, never by a workflow", name)
		}
	}
	return nil
}

var (
	justHeaderRe = regexp.MustCompile(`^@?([A-Za-z_][A-Za-z0-9_-]*)[^:=]*:([^=].*|)$`)
	justAliasRe  = regexp.MustCompile(`^alias\s+([A-Za-z0-9_-]+)\s*:=\s*([A-Za-z0-9_-]+)`)
	justCallRe   = regexp.MustCompile(`\bjust\s+(?:-\S+\s+)*([A-Za-z_][A-Za-z0-9_-]*)`)
)

// CheckJustfile enforces that no recipe reachable from default, check or
// test (through dependencies or a `just <recipe>` line) starts a run.
func CheckJustfile(path string) error {
	raw, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	type recipe struct {
		deps []string
		body string
	}
	recipes := map[string]*recipe{}
	alias := map[string]string{}
	var cur *recipe
	for _, line := range strings.Split(string(raw), "\n") {
		if line != "" && line[0] != ' ' && line[0] != '\t' {
			cur = nil
			if m := justAliasRe.FindStringSubmatch(line); m != nil {
				alias[m[1]] = m[2]
				continue
			}
			if strings.HasPrefix(line, "#") || strings.HasPrefix(line, "[") {
				continue
			}
			if m := justHeaderRe.FindStringSubmatch(line); m != nil {
				cur = &recipe{}
				recipes[m[1]] = cur
				for _, d := range strings.Fields(m[2]) {
					if d == "&&" {
						continue
					}
					cur.deps = append(cur.deps, strings.SplitN(d, "(", 2)[0])
				}
			}
			continue
		}
		if cur != nil {
			cur.body += line + "\n"
		}
	}
	for _, root := range []string{"default", "check", "test"} {
		seen := map[string]bool{}
		var walk func(name string) error
		walk = func(name string) error {
			if a, ok := alias[name]; ok {
				name = a
			}
			r, ok := recipes[name]
			if seen[name] || !ok {
				return nil
			}
			seen[name] = true
			if name == "eval-run" || runRe.MatchString(r.body) {
				return fmt.Errorf("just %s reaches the recipe %s, which starts an eval run", root, name)
			}
			next := r.deps
			for _, m := range justCallRe.FindAllStringSubmatch(r.body, -1) {
				next = append(next, m[1])
			}
			for _, d := range next {
				if err := walk(d); err != nil {
					return err
				}
			}
			return nil
		}
		if err := walk(root); err != nil {
			return err
		}
	}
	return nil
}

func isYAML(name string) bool {
	return strings.HasSuffix(name, ".yml") || strings.HasSuffix(name, ".yaml")
}
