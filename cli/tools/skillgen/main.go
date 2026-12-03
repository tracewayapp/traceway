// skillgen writes the published agent skills assembled by pkg/skills into the
// repository: skills/traceway, skills/traceway-learn, the generated files of
// skills/traceway-setup and plugins/tw-write/skills/traceway-write, the last a
// separate Claude Code plugin from the read-only tw one. It also copies the
// hand-written traceway-setup files into pkg/skills/setup, where the MCP server
// embeds them. Run via 'just gen-skills' from cli/.
//
// With -mcp DIR it instead writes the MCP flavor that the MCP servers serve
// (the skills and the traceway://knowledge resources) into DIR, for review. That
// copy is never committed: nothing under skills/ or plugins/ may hold it, since
// those ship to users and to the agent under evaluation.
//
// Note: skills-lock.json pins an installer-computed hash of the skill; after
// regenerating, reinstall the skill (or rerun the skill installer) to refresh
// the lock.
package main

import (
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"

	"github.com/tracewayapp/traceway/cli/v2/pkg/mcpserver/knowledge"
	"github.com/tracewayapp/traceway/cli/v2/pkg/skills"
)

// main takes an optional root to write into instead of the repository root,
// which is how gen-skills-check generates into a temp dir and diffs. The
// hand-written traceway-setup files are always read from the repository.
func main() {
	if len(os.Args) == 3 && os.Args[1] == "-mcp" {
		generateMCP(os.Args[2])
		return
	}
	out := ".."
	if len(os.Args) > 1 {
		out = os.Args[1]
	}
	generate(out, "..")
}

// generateMCP writes what an MCP client is served: every skill of skills.MCP
// under out/skills/<name>/ and every knowledge chunk, rendered as its
// traceway://knowledge resource, under out/knowledge/.
func generateMCP(out string) {
	for _, skill := range skills.MCP() {
		for _, file := range skill.Files {
			write(filepath.Join(out, "skills", skill.Name, filepath.FromSlash(file.Path)), file.Content)
		}
	}
	err := fs.WalkDir(knowledge.FS, ".", func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return err
		}
		write(filepath.Join(out, "knowledge", filepath.FromSlash(path)), knowledge.Render(path, knowledge.MCP))
		return nil
	})
	if err != nil {
		fatal(err)
	}
}

// generate writes every generated skill file under out, the repository root
// or a stand-in for it, and copies the hand-written traceway-setup files of
// the repository at src.
func generate(out, src string) {
	generatedSetup := map[string]bool{}
	for _, skill := range skills.All() {
		for _, file := range skill.Files {
			if file.HandWritten {
				continue
			}
			if skill.Dir == skills.SetupDir {
				generatedSetup[file.Path] = true
			}
			write(filepath.Join(out, filepath.FromSlash(skill.Dir), filepath.FromSlash(file.Path)), file.Content)
		}
	}

	sourceDir := filepath.Join(src, filepath.FromSlash(skills.SetupDir))
	copyDir := filepath.Join(out, "cli", "pkg", "skills", "setup")
	entries, err := os.ReadDir(sourceDir)
	if err != nil {
		fatal(err)
	}
	copied := map[string]bool{}
	for _, entry := range entries {
		name := entry.Name()
		if entry.IsDir() || !strings.HasSuffix(name, ".md") || generatedSetup[name] {
			continue
		}
		content, err := os.ReadFile(filepath.Join(sourceDir, name))
		if err != nil {
			fatal(err)
		}
		write(filepath.Join(out, filepath.FromSlash(skills.SetupDir), name), string(content))
		write(filepath.Join(copyDir, name), string(content))
		copied[name] = true
	}
	stale, _ := os.ReadDir(copyDir)
	for _, entry := range stale {
		if !copied[entry.Name()] {
			if err := os.Remove(filepath.Join(copyDir, entry.Name())); err != nil {
				fatal(err)
			}
			fmt.Println("removed", filepath.Join(copyDir, entry.Name()))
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
