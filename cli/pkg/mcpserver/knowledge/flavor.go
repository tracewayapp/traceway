package knowledge

import (
	"fmt"
	"io/fs"
	"path"
	"regexp"
	"strings"
	"sync"
)

// Flavor selects who a chunk is rendered for. The chunks are written once;
// a line holding only <!-- cli -->, <!-- mcp --> or <!-- end --> marks text
// that only one flavor gets:
//
//	<!-- cli -->
//	text for the CLI skills
//	<!-- mcp -->
//	text for MCP clients
//	<!-- end -->
//
// Either half may be left out. The markers never reach a reader. Everything
// outside the markers is shared, and the MCP flavor runs it through ToMCP,
// which turns CLI commands into tool calls (see translate.go).
type Flavor int

const (
	// CLI is what skills/ and plugins/ publish for npx skills add and the
	// Claude Code plugins.
	CLI Flavor = iota
	// MCP is what the MCP servers serve as resources, prompts and skills.
	MCP
)

// Chunks the MCP flavor serves as they are: the server instructions and the
// tool map, whose subject is the CLI commands themselves.
var verbatim = map[string]bool{
	"instructions.md":       true,
	"write-instructions.md": true,
	"tool-map.md":           true,
}

// Render returns the named chunk in the given flavor. It panics on a missing
// chunk or malformed markers: both are build defects, which TestEveryChunkRendersInBothFlavors catches.
func Render(name string, f Flavor) string {
	key := renderKey{name, f}
	if text, ok := rendered.Load(key); ok {
		return text.(string)
	}
	text := render(name, f)
	rendered.Store(key, text)
	return text
}

type renderKey struct {
	name   string
	flavor Flavor
}

// The backend builds a server per MCP session and every one reads all of its
// chunks, which never change after the build.
var rendered sync.Map

func render(name string, f Flavor) string {
	b, err := FS.ReadFile(name)
	if err != nil {
		panic("mcpserver knowledge: missing embedded chunk " + name + ": " + err.Error())
	}
	text, err := SelectFlavor(string(b), f)
	if err != nil {
		panic("mcpserver knowledge: " + name + ": " + err.Error())
	}
	if f == MCP && !verbatim[name] {
		text = ToMCP(text, ChunkText)
	}
	return text
}

const (
	markCLI = "<!-- cli -->"
	markMCP = "<!-- mcp -->"
	markEnd = "<!-- end -->"
)

// SelectFlavor keeps the shared text and the given flavor's marked text.
func SelectFlavor(text string, f Flavor) (string, error) {
	var out strings.Builder
	state := "" // "", "cli" or "mcp"
	for i, line := range strings.SplitAfter(text, "\n") {
		switch strings.TrimRight(line, "\n") {
		case markCLI:
			if state != "" {
				return "", fmt.Errorf("line %d: %s inside a %s block", i+1, markCLI, state)
			}
			state = "cli"
			continue
		case markMCP:
			if state == "mcp" {
				return "", fmt.Errorf("line %d: %s inside an mcp block", i+1, markMCP)
			}
			state = "mcp"
			continue
		case markEnd:
			if state == "" {
				return "", fmt.Errorf("line %d: %s without an open block", i+1, markEnd)
			}
			state = ""
			continue
		}
		if state == "" || (state == "cli") == (f == CLI) {
			out.WriteString(line)
		}
	}
	if state != "" {
		return "", fmt.Errorf("unclosed %s block", state)
	}
	return out.String(), nil
}

// ResourceURI is the traceway://knowledge resource that serves a chunk.
func ResourceURI(chunk string) string {
	if chunk == "learn/overview.md" {
		return "traceway://knowledge/learn"
	}
	return "traceway://knowledge/" + strings.TrimSuffix(chunk, ".md")
}

// chunkFiles maps a chunk's base name (rum.md) to its path in FS (learn/rum.md).
var chunkFiles = func() map[string]string {
	m := map[string]string{}
	err := fs.WalkDir(FS, ".", func(p string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() || !strings.HasSuffix(p, ".md") || verbatim[p] || p == "learn/overview.md" {
			return err
		}
		m[path.Base(p)] = p
		return nil
	})
	if err != nil {
		panic(err)
	}
	return m
}()

// TextKind tells ToMCP how much of the CLI vocabulary it may assume.
type TextKind int

const (
	// ChunkText is a knowledge chunk or skill template, written for Traceway
	// alone: a bare --flag span is a traceway CLI flag.
	ChunkText TextKind = iota
	// HandWrittenText is a traceway-setup file: it also documents other
	// tools' flags (npm, kubectl, gradle), so bare --flag spans are left alone.
	HandWrittenText
)

var (
	mdLinkRe    = regexp.MustCompile(`\[([^\]\n]*)\]\(([a-z0-9-]+\.md)(#[^)\s]*)?\)`)
	chunkNameRe = regexp.MustCompile(`(^|[^A-Za-z0-9/_.-])([a-z0-9-]+\.md)\b`)
)

// linkChunks points mentions of a chunk file at its resource: an MCP skill
// carries no copies of the chunks, which the server serves already.
func linkChunks(line string) string {
	line = mdLinkRe.ReplaceAllStringFunc(line, func(m string) string {
		sub := mdLinkRe.FindStringSubmatch(m)
		p, ok := chunkFiles[sub[2]]
		if !ok {
			return m
		}
		uri := ResourceURI(p)
		if sub[1] == sub[2] {
			return "`" + uri + "`"
		}
		return "[" + sub[1] + "](" + uri + ")"
	})
	return chunkNameRe.ReplaceAllStringFunc(line, func(m string) string {
		sub := chunkNameRe.FindStringSubmatch(m)
		p, ok := chunkFiles[sub[2]]
		if !ok {
			return m
		}
		return sub[1] + ResourceURI(p)
	})
}

var (
	jqRe        = regexp.MustCompile(`\bjq\b|--fields|exit code`)
	codeTokenRe = regexp.MustCompile("`([^`\n]+)`")
)

// cliInvocationRe matches a traceway or traceway-write command anywhere in a
// line, in a code span, a code block or prose. "traceway setup" (the
// project setup command) and "traceway mcp" (how a client starts the stdio
// server) are not CLI usage an MCP client could replace with a tool.
var cliInvocationRe = func() *regexp.Regexp {
	var words []string
	for noun := range nouns {
		if noun != "setup" && noun != "mcp" {
			words = append(words, regexp.QuoteMeta(noun))
		}
	}
	return regexp.MustCompile(`\btraceway(?:-write)? (?:` + strings.Join(words, "|") + `)\b`)
}()

// CLILeftovers lists the CLI usage left in a text meant for an MCP client:
// a traceway command, a code span naming a CLI command (with or without the
// binary), a code span holding a traceway CLI flag, and, outside the
// hand-written setup files (whose curl path uses jq), jq, --fields and exit
// codes. The drift tests run it over everything the servers serve.
func CLILeftovers(text string, kind TextKind) []string {
	var found []string
	for _, line := range strings.Split(text, "\n") {
		found = append(found, cliInvocationRe.FindAllString(line, -1)...)
		if kind != HandWrittenText {
			found = append(found, jqRe.FindAllString(line, -1)...)
		}
		for _, span := range codeTokenRe.FindAllStringSubmatch(line, -1) {
			inner := strings.ReplaceAll(span[1], `\|`, "|")
			if strings.HasPrefix(inner, "--") {
				name, _, _ := strings.Cut(strings.TrimPrefix(inner, "--"), " ")
				if _, ok := CLIFlags[name]; ok && kind != HandWrittenText {
					found = append(found, span[0])
				}
				continue
			}
			words := strings.Fields(inner)
			binary := len(words) > 0 && (words[0] == "traceway" || words[0] == "traceway-write")
			if binary {
				words = words[1:]
			}
			if len(words) == 0 || !nouns[words[0]] {
				continue
			}
			// Without the binary, a one-word command (`version`) is just a word.
			cmd, n := lookup(words)
			if cmd != nil && (binary || n > 1) && cmd.Path != "setup apply" && cmd.Path != "mcp" {
				found = append(found, span[0])
			}
		}
	}
	return found
}
