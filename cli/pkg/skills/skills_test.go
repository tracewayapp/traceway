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
	for _, skill := range All() {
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
