package skills

import (
	"io/fs"
	"path"
	"slices"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"

	"github.com/tracewayapp/traceway/cli/v2/pkg/mcpserver/knowledge"
)

func TestLearnTopicsCoverEveryChunk(t *testing.T) {
	files, err := fs.Glob(knowledge.FS, "learn/*.md")
	if err != nil {
		t.Fatal(err)
	}
	var want []string
	for _, f := range files {
		if name := path.Base(f); name != "overview.md" {
			want = append(want, name)
		}
	}
	got := slices.Sorted(slices.Values(LearnTopics))
	if !slices.Equal(got, want) {
		t.Errorf("LearnTopics = %v, want every learn chunk except overview.md: %v", got, want)
	}
}

// The Agent Skills format requires frontmatter with a name equal to the
// directory name and a description; the MCP Skills extension builds the skill's
// URI from that name.
func TestEverySkillHasValidFrontmatter(t *testing.T) {
	for _, skill := range append(All(), MCP()...) {
		if skill.Files[0].Path != "SKILL.md" {
			t.Errorf("%s: first file is %s, want SKILL.md", skill.Name, skill.Files[0].Path)
			continue
		}
		rest, ok := strings.CutPrefix(skill.Files[0].Content, "---\n")
		end := strings.Index(rest, "\n---\n")
		if !ok || end < 0 {
			t.Errorf("%s: SKILL.md does not start with frontmatter", skill.Name)
			continue
		}
		var fm struct{ Name, Description string }
		if err := yaml.Unmarshal([]byte(rest[:end]), &fm); err != nil {
			t.Errorf("%s: frontmatter: %v", skill.Name, err)
			continue
		}
		if fm.Name != skill.Name || path.Base(skill.Dir) != skill.Name {
			t.Errorf("frontmatter name %q, skill %q, directory %q must all match", fm.Name, skill.Name, skill.Dir)
		}
		if fm.Description == "" {
			t.Errorf("%s: empty description", skill.Name)
		}
		seen := map[string]bool{}
		for _, f := range skill.Files {
			if seen[f.Path] {
				t.Errorf("%s: %s listed twice", skill.Name, f.Path)
			}
			seen[f.Path] = true
		}
	}
}

// The MCP servers serve the same skills under the same names.
func TestMCPFlavorHasTheSameSkills(t *testing.T) {
	cli, mcp := All(), MCP()
	if len(cli) != len(mcp) {
		t.Fatalf("%d CLI skills, %d MCP skills", len(cli), len(mcp))
	}
	for i := range cli {
		if cli[i].Name != mcp[i].Name || cli[i].Write != mcp[i].Write {
			t.Errorf("skill %d: CLI %s (write %v), MCP %s (write %v)", i, cli[i].Name, cli[i].Write, mcp[i].Name, mcp[i].Write)
		}
	}
}

// An agent that got a skill from the MCP server uses the tools: no traceway
// command, no CLI flag, and (outside the setup skill's curl path) no jq.
func TestMCPFlavorHasNoCLI(t *testing.T) {
	for _, skill := range MCP() {
		kind := knowledge.ChunkText
		if skill.Name == "traceway-setup" {
			kind = knowledge.HandWrittenText
		}
		for _, f := range skill.Files {
			for _, mark := range []string{"<!-- cli -->", "<!-- mcp -->", "<!-- end -->"} {
				if strings.Contains(f.Content, mark) {
					t.Errorf("%s/%s contains %s", skill.Name, f.Path, mark)
				}
			}
			if left := knowledge.CLILeftovers(f.Content, kind); len(left) > 0 {
				t.Errorf("%s/%s: the MCP flavor still has CLI usage %q", skill.Name, f.Path, left)
			}
		}
	}
}

// Each passage SetupMCPEdits replaces still occurs exactly once in the
// hand-written traceway-setup file, so rewording it in skills/traceway-setup
// fails here instead of shipping the CLI text to MCP clients.
func TestSetupMCPEditsStillApply(t *testing.T) {
	files := setupFiles()
	for _, edit := range SetupMCPEdits {
		if !slices.Contains(files, edit.File) {
			t.Errorf("SetupMCPEdits names %s, which is not a traceway-setup file", edit.File)
			continue
		}
		if n := strings.Count(setupFile(edit.File), edit.Old); n != 1 {
			t.Errorf("%s: %d occurrences of %q, want 1; update SetupMCPEdits", edit.File, n, edit.Old)
		}
	}
	for _, name := range files {
		if _, err := SetupMCP(name, setupFile(name)); err != nil {
			t.Error(err)
		}
	}
}

// The MCP flavor carries no copy of a knowledge chunk: the server serves
// those as traceway://knowledge resources.
func TestMCPFlavorCarriesNoKnowledgeChunks(t *testing.T) {
	for _, skill := range MCP() {
		for _, f := range skill.Files {
			if f.Path != "SKILL.md" && !f.HandWritten {
				t.Errorf("%s/%s is a copy of a knowledge chunk; link its resource instead", skill.Name, f.Path)
			}
			if strings.Contains(f.Content, "](rum.md)") || strings.Contains(f.Content, "](dashboard-embedding.md)") {
				t.Errorf("%s/%s links a chunk file the MCP flavor does not carry", skill.Name, f.Path)
			}
		}
	}
}
