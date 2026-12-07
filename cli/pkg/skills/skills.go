// Package skills assembles the agent skills Traceway publishes, in two
// flavors from the same sources.
//
// The CLI flavor (All) is what tools/skillgen writes to the repository
// (skills/ and plugins/, mirrored to tracewayapp/skills) for agents that
// install the skills with npx skills add or a Claude Code plugin and work
// through the traceway CLI. The MCP flavor (MCP) is what the MCP servers serve
// under the Skills extension: tool calls instead of commands, no install or
// login, and pointers to the server's traceway://knowledge resources instead
// of copies of them, since a connected agent can read those already.
//
// traceway, traceway-learn and traceway-write are built from the knowledge
// chunks in pkg/mcpserver/knowledge and the templates here; both carry
// <!-- cli --> / <!-- mcp --> blocks where the flavors differ (see
// knowledge.Flavor), and the MCP flavor runs through knowledge.ToMCP.
// traceway-setup is written by hand in skills/traceway-setup, plus the two
// knowledge chunks it shares with the other skills. go:embed cannot reach
// outside this module, so tools/skillgen copies the hand-written files into
// setup/, and the drift check fails when that copy falls behind. Never edit
// setup/. Its MCP flavor is derived by SetupMCPEdits and ToMCP, so its
// published files carry no markers.
package skills

import (
	"embed"
	"fmt"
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
	// HandWritten marks a traceway-setup file whose source is SetupDir, which
	// tools/skillgen copies rather than generates.
	HandWritten bool
}

// SetupDir holds the hand-written traceway-setup skill, relative to the repository root.
const SetupDir = "skills/traceway-setup"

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
	"monitor-configuration.md",
	"slo-configuration.md",
	"oncall-configuration.md",
	"personal-notifications.md",
	"incident-actions.md",
	"sdk-configuration.md",
}

// All returns every published skill in the CLI flavor.
func All() []Skill {
	rum := chunk("rum.md", "learn/rum.md")
	embedding := chunk("dashboard-embedding.md", "dashboard-embedding.md")

	traceway := Skill{Name: "traceway", Dir: "skills/traceway", Files: []File{
		{Path: "SKILL.md", Content: render("traceway", knowledge.CLI)},
		chunk("performance.md", "performance.md"),
		rum,
	}}

	learn := Skill{Name: "traceway-learn", Dir: "skills/traceway-learn", Files: []File{{Path: "SKILL.md", Content: render("traceway-learn", knowledge.CLI)}}}
	for _, topic := range LearnTopics {
		learn.Files = append(learn.Files, chunk(topic, "learn/"+topic))
	}

	setup := Skill{Name: "traceway-setup", Dir: SetupDir}
	for _, name := range setupFiles() {
		setup.Files = append(setup.Files, File{Path: name, Content: setupFile(name), HandWritten: true})
	}
	setup.Files = append(setup.Files, rum, embedding)

	write := Skill{Name: "traceway-write", Dir: "plugins/tw-write/skills/traceway-write", Write: true, Files: []File{
		{Path: "SKILL.md", Content: render("traceway-write", knowledge.CLI)},
		rum,
		embedding,
	}}
	for _, topic := range writeTopics {
		write.Files = append(write.Files, chunk(topic, topic))
	}

	return []Skill{traceway, learn, setup, write}
}

// MCP returns every skill in the MCP flavor, in the order of All. Its skills
// carry no copies of knowledge chunks: their links point at the
// traceway://knowledge resources of the server that serves them.
func MCP() []Skill {
	traceway := Skill{Name: "traceway", Dir: "skills/traceway", Files: []File{{Path: "SKILL.md", Content: render("traceway", knowledge.MCP)}}}
	learn := Skill{Name: "traceway-learn", Dir: "skills/traceway-learn", Files: []File{{Path: "SKILL.md", Content: render("traceway-learn", knowledge.MCP)}}}
	setup := Skill{Name: "traceway-setup", Dir: SetupDir}
	for _, name := range setupFiles() {
		content, err := SetupMCP(name, setupFile(name))
		if err != nil {
			panic(err)
		}
		setup.Files = append(setup.Files, File{Path: name, Content: content, HandWritten: true})
	}
	write := Skill{Name: "traceway-write", Dir: "plugins/tw-write/skills/traceway-write", Write: true, Files: []File{{Path: "SKILL.md", Content: render("traceway-write", knowledge.MCP)}}}
	return []Skill{traceway, learn, setup, write}
}

// SetupMCPEdits are the passages of the hand-written traceway-setup files that
// only make sense with the CLI, and what the MCP flavor says instead. Each Old
// must occur exactly once in its file, which TestSetupMCPEditsStillApply
// checks, so rewording a passage in skills/traceway-setup fails the tests
// instead of silently shipping the CLI text over MCP. Everything else is
// translated by knowledge.ToMCP.
var SetupMCPEdits = []struct{ File, Old, New string }{
	{
		File: "SKILL.md",
		Old:  "5. If the `traceway` CLI is installed, run `traceway login`, select the backend project with `traceway projects use <project-id>` (or pass `--project <project-id>` on every call), then:",
		New:  "5. With the Traceway MCP server connected, pass the backend project's id (from `list_projects`) as `project_id` on every call:",
	},
	{
		File: "SKILL.md",
		Old:  "Tasks and AI traces have no `list` subcommand, only `show <id>`, so check",
		New:  "Tasks and AI traces have no list tool, only `get_task` and `get_ai_trace` by id, so check",
	},
	{
		File: "data-model.md",
		Old:  "confirm in the dashboard (or via `traceway` CLI):",
		New:  "confirm in the dashboard (or with the Traceway MCP tools):",
	},
	{
		File: "data-model.md",
		Old:  "The CLI has `traceway tasks show <taskId> --recorded-at <ts>` for a single run, but no task list command.",
		New:  "`get_task` reads a single run, but no tool lists tasks.",
	},
	{
		File: "data-model.md",
		Old:  "With the `traceway` CLI (`--since` takes relative ranges",
		New:  "With the Traceway MCP tools (`since` takes relative ranges",
	},
	{
		File: "ai-usage.md",
		Old:  "a dashboard or authenticated CLI read.",
		New:  "a dashboard or Traceway MCP read.",
	},
	{
		File: "ai-usage.md",
		Old:  "or through the `traceway` CLI once the user is logged in.",
		New:  "or through the Traceway MCP server's read tools.",
	},
	{
		File: "ai-usage.md",
		Old:  "with the `traceway` CLI logged in, `traceway ai-traces show <id> --recorded-at <timestamp> --output json` retrieves",
		New:  "with the Traceway MCP server connected, `traceway ai-traces show <id> --recorded-at <timestamp>` retrieves",
	},
}

// SetupMCP derives the MCP flavor of one hand-written traceway-setup file.
func SetupMCP(name, content string) (string, error) {
	for _, edit := range SetupMCPEdits {
		if edit.File != name {
			continue
		}
		if n := strings.Count(content, edit.Old); n != 1 {
			return "", fmt.Errorf("skills: %s/%s: %d occurrences of %q, want 1; update SetupMCPEdits", SetupDir, name, n, edit.Old)
		}
		content = strings.Replace(content, edit.Old, edit.New, 1)
	}
	return knowledge.ToMCP(content, knowledge.HandWrittenText), nil
}

// setupFiles lists the hand-written traceway-setup files, SKILL.md first.
func setupFiles() []string {
	names, err := fs.Glob(sources, "setup/*.md")
	if err != nil {
		panic(err)
	}
	files := []string{"SKILL.md"}
	for _, name := range names {
		if name = strings.TrimPrefix(name, "setup/"); name != "SKILL.md" {
			files = append(files, name)
		}
	}
	return files
}

func chunk(path, source string) File {
	return File{Path: path, Content: knowledge.Render(source, knowledge.CLI)}
}

func setupFile(name string) string {
	b, err := sources.ReadFile("setup/" + name)
	if err != nil {
		panic(err)
	}
	return string(b)
}

func render(name string, flavor knowledge.Flavor) string {
	raw, err := sources.ReadFile("templates/" + name + ".tmpl.md")
	if err != nil {
		panic(err)
	}
	text, err := knowledge.SelectFlavor(string(raw), flavor)
	if err != nil {
		panic(fmt.Sprintf("skills: template %s: %v", name, err))
	}
	tmpl := template.Must(template.New(name).Funcs(template.FuncMap{
		"include": func(chunk string) (string, error) {
			if _, err := knowledge.FS.ReadFile(chunk); err != nil {
				return "", err
			}
			return strings.TrimRight(knowledge.Render(chunk, flavor), "\n"), nil
		},
	}).Parse(text))
	var sb strings.Builder
	if err := tmpl.Execute(&sb, nil); err != nil {
		panic(err)
	}
	if flavor == knowledge.MCP {
		return knowledge.ToMCP(sb.String(), knowledge.ChunkText)
	}
	return sb.String()
}
