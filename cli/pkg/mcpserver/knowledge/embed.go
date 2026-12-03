// Package knowledge holds the canonical Traceway operator playbooks. The
// chunks are embedded into the MCP server (as instructions, resources, and
// prompt bodies) and assembled into the published skills by pkg/skills, so
// both surfaces share one source of truth. Each chunk renders in two flavors,
// CLI for the published skills and MCP for the servers (flavor.go). Edit the
// markdown here, then run 'just gen-skills'.
package knowledge

import "embed"

//go:embed *.md learn/*.md
var FS embed.FS

// MustRead returns the named chunk in the CLI flavor or panics: chunk names
// are compile-time constants, so a miss is a build defect, not a runtime
// condition.
func MustRead(name string) string {
	return Render(name, CLI)
}
