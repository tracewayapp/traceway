// skillgen writes the published agent skills assembled by pkg/skills into the
// repository: skills/traceway, skills/traceway-learn, skills/traceway-setup and
// plugins/tw-write/skills/traceway-write, the last a separate Claude Code
// plugin from the read-only tw one. The MCP server serves the same skills. Run
// via 'just gen-skills' from cli/.
//
// Note: skills-lock.json pins an installer-computed hash of the skill; after
// regenerating, reinstall the skill (or rerun the skill installer) to refresh
// the lock.
package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/tracewayapp/traceway/cli/v2/pkg/skills"
)

// main takes an optional root to write into instead of the repository root,
// which is how gen-skills-check generates into a temp dir and diffs.
func main() {
	root := ".."
	if len(os.Args) > 1 {
		root = os.Args[1]
	}
	generate(root)
}

// generate writes every generated skill file under root, the repository root
// or a stand-in for it.
func generate(root string) {
	for _, skill := range skills.All() {
		for _, file := range skill.Files {
			write(filepath.Join(root, filepath.FromSlash(skill.Dir), filepath.FromSlash(file.Path)), file.Content)
		}
	}
}

func write(path, content string) {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o644); err != nil {
		fatal(err)
	}
	fmt.Println("generated", path)
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "skillgen:", err)
	os.Exit(1)
}
