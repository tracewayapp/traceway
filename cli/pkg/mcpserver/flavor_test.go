package mcpserver

import (
	"encoding/json"
	"regexp"
	"slices"
	"strings"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/tracewayapp/traceway/cli/v2/pkg/mcpserver/knowledge"
)

// servedSurface is what one server hands an agent: its tools with their
// parameters, and every text it serves (instructions, resources including
// the skill:// files, prompts).
type servedSurface struct {
	tools     map[string]map[string]bool
	queryKeys map[string]bool
	uris      map[string]bool
	texts     map[string]string
}

func surfaceOf(t *testing.T, allowWrite bool) servedSurface {
	t.Helper()
	return surfaceOfSession(t, connectServer(t, emptyBackend(), "p-1", allowWrite))
}

// cloudSurfaceOf is what a Traceway Cloud server hands an agent: the same
// surface plus AI SRE's tools and guide.
func cloudSurfaceOf(t *testing.T, allowWrite bool) servedSurface {
	t.Helper()
	return surfaceOfSession(t, connectCloud(t, emptyBackend(), allowWrite))
}

func surfaceOfSession(t *testing.T, cs *mcp.ClientSession) servedSurface {
	t.Helper()
	s := servedSurface{tools: map[string]map[string]bool{}, queryKeys: map[string]bool{}, uris: map[string]bool{}, texts: map[string]string{}}

	tools, err := cs.ListTools(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, tool := range tools.Tools {
		raw, _ := json.Marshal(tool.InputSchema)
		var schema struct {
			Properties map[string]struct {
				Items struct {
					Properties map[string]any `json:"properties"`
				} `json:"items"`
			} `json:"properties"`
		}
		if err := json.Unmarshal(raw, &schema); err != nil {
			t.Fatal(err)
		}
		params := map[string]bool{}
		for name, prop := range schema.Properties {
			params[name] = true
			if tool.Name == "query_metrics" && name == "queries" {
				for key := range prop.Items.Properties {
					s.queryKeys[key] = true
				}
			}
		}
		s.tools[tool.Name] = params
	}

	s.texts["instructions"] = cs.InitializeResult().Instructions
	for r, err := range cs.Resources(t.Context(), nil) {
		if err != nil {
			t.Fatal(err)
		}
		s.uris[r.URI] = true
		res, err := cs.ReadResource(t.Context(), &mcp.ReadResourceParams{URI: r.URI})
		if err != nil {
			t.Fatal(err)
		}
		s.texts[r.URI] = res.Contents[0].Text
	}
	prompts, err := cs.ListPrompts(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range prompts.Prompts {
		args := map[string]string{}
		for _, a := range p.Arguments {
			args[a.Name] = "x"
		}
		res, err := cs.GetPrompt(t.Context(), &mcp.GetPromptParams{Name: p.Name, Arguments: args})
		if err != nil {
			t.Fatal(err)
		}
		s.texts["prompt:"+p.Name] = res.Messages[0].Content.(*mcp.TextContent).Text
	}
	return s
}

var (
	toolRefRe  = regexp.MustCompile(`\b(?:list|get|query|create|update|delete|set|preview|run|archive|unarchive|acknowledge|resolve|snooze|discover|export|import|test|verify|resend|reorder|dashboard|endpoints)_[a-z_]+\b`)
	uriRe      = regexp.MustCompile(`\b(?:traceway|skill)://[A-Za-z0-9/_.-]*[A-Za-z0-9_-]`)
	unquotedRe = regexp.MustCompile(`([:\[,]\s*)<[^<>"\n]*>`)
)

// Identifiers with a tool's verb prefix that name something else: a
// parameter and an OpenTelemetry GenAI span name.
var notTools = map[string]bool{"archive_issue": true, "create_agent": true}

// toolRefs finds where a text names a tool the way the MCP flavor writes one:
// a code span holding the name, alone or followed by its arguments, or a
// code block line that starts with a call. A function call in sample code
// (span.set_attribute(...)) is not one.
func toolRefs(text string) [][]int {
	var refs [][]int
	for _, loc := range toolRefRe.FindAllStringIndex(text, -1) {
		before, after := text[:loc[0]], text[loc[1]:]
		lineStart := strings.LastIndex(before, "\n") + 1
		inSpan := strings.HasSuffix(before, "`") && (strings.HasPrefix(after, "`") || strings.HasPrefix(after, " {"))
		startsLine := strings.TrimSpace(before[lineStart:]) == "" && (strings.HasPrefix(after, " {") || strings.HasPrefix(after, "\n") || strings.HasPrefix(after, "  #") || after == "")
		if inSpan || startsLine {
			refs = append(refs, loc)
		}
	}
	return refs
}

// callArgs returns the JSON object written right after a tool name
// ("get_exception {...}"), with placeholders such as <slo.json> as null.
func callArgs(text string, end int) (string, bool) {
	rest := text[end:]
	if !strings.HasPrefix(rest, " {") {
		return "", false
	}
	depth, inString := 0, false
	for i := 1; i < len(rest); i++ {
		c := rest[i]
		switch {
		case inString && c == '\\':
			i++
		case c == '"':
			inString = !inString
		case inString:
		case c == '{':
			depth++
		case c == '}':
			depth--
			if depth == 0 {
				return unquotedRe.ReplaceAllString(rest[1:i+1], "${1}null"), true
			}
		}
	}
	return "", false
}

// lineAt returns the line holding text[i].
func lineAt(text string, i int) string {
	start := strings.LastIndex(text[:i], "\n") + 1
	end := strings.Index(text[i:], "\n")
	if end < 0 {
		return text[start:]
	}
	return text[start : i+end]
}

// TestServedTextNamesRealToolsAndResources is the drift check over
// everything an MCP client is served (instructions, the knowledge resources,
// the skills of the Skills extension, the prompts), on each server:
//
//   - every tool it names is a tool of that server, with the parameters it
//     passes; a read server's text may name a write tool only on a line that
//     says it needs write access;
//   - every traceway:// and skill:// URI it names is a resource of that server,
//     with the same allowance for the write server's resources;
//   - no CLI usage is left (knowledge.CLILeftovers), except in the tool map,
//     whose subject is the CLI.
func TestServedTextNamesRealToolsAndResources(t *testing.T) {
	write, read := surfaceOf(t, true), surfaceOf(t, false)
	// Built last: connectCloud names its test server as Traceway Cloud for the rest of the test.
	cloudWrite, cloudRead := cloudSurfaceOf(t, true), cloudSurfaceOf(t, false)
	for _, tc := range []struct {
		name     string
		s, write servedSurface
	}{{"read server", read, write}, {"write server", write, write}, {"Cloud read server", cloudRead, cloudWrite}, {"Cloud write server", cloudWrite, cloudWrite}} {
		write := tc.write
		t.Run(tc.name, func(t *testing.T) {
			refs, calls := 0, 0
			defer func() {
				if refs < 100 || calls < 50 {
					t.Errorf("found %d tool names and %d calls with arguments; the patterns no longer match the served text", refs, calls)
				}
			}()
			for source, text := range tc.s.texts {
				for _, loc := range toolRefs(text) {
					name := text[loc[0]:loc[1]]
					if notTools[name] {
						continue
					}
					refs++
					params, ok := tc.s.tools[name]
					if !ok {
						line := lineAt(text, loc[0])
						if _, onWrite := write.tools[name]; onWrite && strings.Contains(strings.ToLower(line), "write") {
							params = write.tools[name]
						} else {
							t.Errorf("%s names %s, which the %s does not have: %q", source, name, tc.name, line)
							continue
						}
					}
					args, ok := callArgs(text, loc[1])
					if !ok {
						continue
					}
					calls++
					var parsed map[string]any
					if err := json.Unmarshal([]byte(args), &parsed); err != nil {
						t.Errorf("%s: the arguments of %s are not a JSON object: %s (%v)", source, name, args, err)
						continue
					}
					for key, value := range parsed {
						if !params[key] {
							t.Errorf("%s: %s has no parameter %q", source, name, key)
						}
						if name == "query_metrics" && key == "queries" {
							queries, _ := value.([]any)
							for _, q := range queries {
								for qk := range q.(map[string]any) {
									if !tc.s.queryKeys[qk] {
										t.Errorf("%s: query_metrics queries have no field %q", source, qk)
									}
								}
							}
						}
					}
				}
				for _, loc := range uriRe.FindAllStringIndex(text, -1) {
					uri := text[loc[0]:loc[1]]
					if tc.s.uris[uri] {
						continue
					}
					line := lineAt(text, loc[0])
					if write.uris[uri] && strings.Contains(strings.ToLower(line), "write") {
						continue
					}
					t.Errorf("%s names %s, which the %s does not serve: %q", source, uri, tc.name, line)
				}
				if source == "traceway://knowledge/tool-map" {
					continue
				}
				kind := knowledge.ChunkText
				if strings.HasPrefix(source, "skill://traceway-setup/") {
					kind = knowledge.HandWrittenText
				}
				if left := knowledge.CLILeftovers(text, kind); len(left) > 0 {
					t.Errorf("%s still has CLI usage %q", source, left)
				}
			}
		})
	}
}

// The skills the servers serve are the MCP flavor: no CLI install or login
// flow, and no copies of the knowledge resources.
func TestServedSkillsAreTheMCPFlavor(t *testing.T) {
	s := surfaceOf(t, true)
	for uri, text := range s.texts {
		if !strings.HasPrefix(uri, "skill://") {
			continue
		}
		for _, cliOnly := range []string{"## Flow: Login", "cli.tracewayapp.com", "Command reference"} {
			if strings.Contains(text, cliOnly) {
				t.Errorf("%s carries the CLI flavor's %q", uri, cliOnly)
			}
		}
	}
	var skillFiles []string
	for uri := range s.uris {
		if strings.HasPrefix(uri, "skill://") {
			skillFiles = append(skillFiles, uri)
		}
	}
	slices.Sort(skillFiles)
	for _, uri := range skillFiles {
		if strings.HasSuffix(uri, "/rum.md") || strings.HasSuffix(uri, "/performance.md") || strings.HasSuffix(uri, "/dashboard-embedding.md") {
			t.Errorf("%s duplicates a traceway://knowledge resource", uri)
		}
	}
}
