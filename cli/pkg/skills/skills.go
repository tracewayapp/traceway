// Package skills assembles the agent skills Traceway publishes. The same
// bytes are written to the repository by tools/skillgen (skills/ and plugins/,
// mirrored to tracewayapp/skills) and served by the MCP server under the Skills
// extension, so an agent gets one skill whichever way it was installed.
//
// traceway, traceway-learn and traceway-write are built from the knowledge
// chunks in pkg/mcpserver/knowledge and the templates here. traceway-setup is
// written by hand in setup/, plus the two knowledge chunks it shares with the
// other skills.
package skills

import (
	"embed"
	"io/fs"
	"strings"
	"text/template"

	"github.com/tracewayapp/traceway/cli/v2/pkg/mcpserver/knowledge"
)

//go:embed templates/*.tmpl.md setup/*.md
var sources embed.FS

// File is one file of a skill. Path is relative to the skill directory.
type File struct {
	Path    string
	Content string
}

// Skill is one published skill directory.
type Skill struct {
	// Name is the frontmatter name, which is also the directory name.
	Name string
	// Dir is where tools/skillgen writes the skill, relative to the repository root.
	Dir string
	// Write marks a skill that only works with a write credential, served only
	// by the write MCP server.
	Write bool
	// Files lists SKILL.md first.
	Files []File
}

// LearnTopics are the knowledge/learn chunks that become traceway-learn's
// reference files. overview.md is the skill body instead.
var LearnTopics = []string{
	"rum.md",
	"issues.md",
	"endpoints-and-tasks.md",
	"traces-and-logs.md",
	"metrics-and-dashboards.md",
	"sessions-and-ai.md",
	"monitors.md",
	"alerts.md",
	"on-call.md",
	"data-collection.md",
	"organization.md",
}

var writeTopics = []string{
	"dashboard-building.md",
	"write-setup.md",
	"alert-configuration.md",
	"slo-configuration.md",
	"oncall-configuration.md",
	"personal-notifications.md",
	"incident-actions.md",
	"sdk-configuration.md",
}

// All returns every published skill.
func All() []Skill {
	rum := chunk("rum.md", "learn/rum.md")
	embedding := chunk("dashboard-embedding.md", "dashboard-embedding.md")

	traceway := Skill{Name: "traceway", Dir: "skills/traceway", Files: []File{
		{Path: "SKILL.md", Content: render("traceway")},
		chunk("performance.md", "performance.md"),
		rum,
	}}

	learn := Skill{Name: "traceway-learn", Dir: "skills/traceway-learn", Files: []File{{Path: "SKILL.md", Content: render("traceway-learn")}}}
	for _, topic := range LearnTopics {
		learn.Files = append(learn.Files, chunk(topic, "learn/"+topic))
	}

	setup := Skill{Name: "traceway-setup", Dir: "skills/traceway-setup", Files: []File{{Path: "SKILL.md", Content: setupFile("SKILL.md")}}}
	names, err := fs.Glob(sources, "setup/*.md")
	if err != nil {
		panic(err)
	}
	for _, name := range names {
		if name = strings.TrimPrefix(name, "setup/"); name != "SKILL.md" {
			setup.Files = append(setup.Files, File{Path: name, Content: setupFile(name)})
		}
	}
	setup.Files = append(setup.Files, rum, embedding)

	write := Skill{Name: "traceway-write", Dir: "plugins/tw-write/skills/traceway-write", Write: true, Files: []File{
		{Path: "SKILL.md", Content: render("traceway-write")},
		rum,
		embedding,
	}}
	for _, topic := range writeTopics {
		write.Files = append(write.Files, chunk(topic, topic))
	}

	return []Skill{traceway, learn, setup, write}
}

func chunk(path, source string) File {
	header := "<!-- GENERATED FILE: copied from cli/pkg/mcpserver/knowledge/" + source + " by cli/tools/skillgen. Edit there and run just gen-skills in cli/. -->\n"
	return File{Path: path, Content: header + knowledge.MustRead(source)}
}

// setupFile returns a hand-written traceway-setup file with the generated-file
// header, placed after the frontmatter in SKILL.md so the frontmatter stays first.
func setupFile(name string) string {
	b, err := sources.ReadFile("setup/" + name)
	if err != nil {
		panic(err)
	}
	header := "<!-- GENERATED FILE: copied from cli/pkg/skills/setup/" + name + " by cli/tools/skillgen. Edit there and run just gen-skills in cli/. -->\n"
	text := string(b)
	if name != "SKILL.md" {
		return header + text
	}
	rest, ok := strings.CutPrefix(text, "---\n")
	end := strings.Index(rest, "\n---\n")
	if !ok || end < 0 {
		panic("skills: setup/SKILL.md does not start with YAML frontmatter")
	}
	split := len("---\n") + end + len("\n---\n")
	return text[:split] + header + text[split:]
}

func render(name string) string {
	text, err := sources.ReadFile("templates/" + name + ".tmpl.md")
	if err != nil {
		panic(err)
	}
	tmpl := template.Must(template.New(name).Funcs(template.FuncMap{
		"include": func(chunk string) (string, error) {
			b, err := knowledge.FS.ReadFile(chunk)
			if err != nil {
				return "", err
			}
			return strings.TrimRight(string(b), "\n"), nil
		},
	}).Parse(string(text)))
	var sb strings.Builder
	if err := tmpl.Execute(&sb, nil); err != nil {
		panic(err)
	}
	return sb.String()
}
