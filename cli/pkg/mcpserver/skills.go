package mcpserver

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strings"
	"sync"

	"github.com/modelcontextprotocol/go-sdk/jsonrpc"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"gopkg.in/yaml.v3"

	"github.com/tracewayapp/traceway/cli/v2/pkg/skills"
)

// The MCP Skills extension (SEP-2640,
// https://github.com/modelcontextprotocol/ext-skills): every file of every
// published skill is a skill:// resource, and skills/list and skills/get return
// each skill's frontmatter and a manifest of its files with digests, which hosts
// verify reads against and bind user approval to.
const (
	skillsExtension = "io.modelcontextprotocol/skills"
	// The skills are compiled into the binary, so they only change with a release.
	skillsTTLMs = 3_600_000
	// Results of protocol 2026-07-28 and later carry resultType and cache hints;
	// earlier revisions have neither.
	cachingProtocolVersion = "2026-07-28"
)

type skillFile struct {
	URI    string `json:"uri"`
	Digest string `json:"digest"`
	Size   int    `json:"size"`
}

type skillEntry struct {
	URI         string         `json:"uri"`
	Frontmatter map[string]any `json:"frontmatter"`
	Resources   []skillFile    `json:"resources"`
}

type listSkillsParams struct {
	mcp.ParamsBase
	Cursor string `json:"cursor,omitempty"`
}

type getSkillParams struct {
	mcp.ParamsBase
	URI string `json:"uri"`
}

type skillsEnvelope struct {
	ResultType string `json:"resultType,omitempty"`
	TTLMs      *int   `json:"ttlMs,omitempty"`
	CacheScope string `json:"cacheScope,omitempty"`
}

type listSkillsResult struct {
	mcp.ResultBase
	skillsEnvelope
	Skills []*skillEntry `json:"skills"`
}

type getSkillResult struct {
	mcp.ResultBase
	skillsEnvelope
	Skill *skillEntry `json:"skill"`
}

func envelopeFor(meta mcp.Meta) skillsEnvelope {
	version, _ := meta[mcp.MetaKeyProtocolVersion].(string)
	if version < cachingProtocolVersion {
		return skillsEnvelope{}
	}
	ttl := skillsTTLMs
	return skillsEnvelope{ResultType: "complete", TTLMs: &ttl, CacheScope: "public"}
}

type servedSkill struct {
	entry *skillEntry
	write bool
	files []*servedFile
}

type servedFile struct {
	resource *mcp.Resource
	text     string
}

// skillCatalog is built once: the backend builds a server per MCP session.
var skillCatalog = sync.OnceValue(func() []servedSkill {
	var catalog []servedSkill
	for _, skill := range skills.MCP() {
		fm := frontmatter(skill)
		served := servedSkill{entry: &skillEntry{URI: skillURI(skill.Name, "SKILL.md"), Frontmatter: fm}, write: skill.Write}
		for _, file := range skill.Files {
			uri := skillURI(skill.Name, file.Path)
			sum := sha256.Sum256([]byte(file.Content))
			served.entry.Resources = append(served.entry.Resources, skillFile{URI: uri, Digest: "sha256:" + hex.EncodeToString(sum[:]), Size: len(file.Content)})
			resource := &mcp.Resource{URI: uri, Name: skill.Name + "/" + file.Path, MIMEType: "text/markdown", Size: int64(len(file.Content))}
			if file.Path == "SKILL.md" {
				resource.Name, _ = fm["name"].(string)
				resource.Description, _ = fm["description"].(string)
			}
			served.files = append(served.files, &servedFile{resource: resource, text: file.Content})
		}
		catalog = append(catalog, served)
	}
	return catalog
})

// addSkills serves the MCP flavor of the published skills (skills.MCP): the
// same skills npx installs, written for this server's tools and resources.
// The write skill needs the write tools, so only the write server serves it.
func addSkills(srv *mcp.Server, allowWrite bool) {
	var entries []*skillEntry
	byURI := map[string]*skillEntry{}
	for _, skill := range skillCatalog() {
		if skill.write && !allowWrite {
			continue
		}
		for _, file := range skill.files {
			srv.AddResource(file.resource, func(_ context.Context, _ *mcp.ReadResourceRequest) (*mcp.ReadResourceResult, error) {
				return &mcp.ReadResourceResult{
					Contents: []*mcp.ResourceContents{{URI: file.resource.URI, MIMEType: "text/markdown", Text: file.text}},
				}, nil
			})
		}
		entries = append(entries, skill.entry)
		byURI[skill.entry.URI] = skill.entry
	}

	if err := mcp.AddReceivingCustomMethod(srv, "skills/list", func(_ context.Context, _ *mcp.ServerSession, params *listSkillsParams) (*listSkillsResult, error) {
		if params == nil {
			params = &listSkillsParams{}
		}
		if params.Cursor != "" {
			return nil, &jsonrpc.Error{Code: jsonrpc.CodeInvalidParams, Message: "invalid cursor: skills/list returns every skill in one page"}
		}
		return &listSkillsResult{skillsEnvelope: envelopeFor(params.Meta), Skills: entries}, nil
	}); err != nil {
		panic(err)
	}
	if err := mcp.AddReceivingCustomMethod(srv, "skills/get", func(_ context.Context, _ *mcp.ServerSession, params *getSkillParams) (*getSkillResult, error) {
		if params == nil || params.URI == "" {
			return nil, &jsonrpc.Error{Code: jsonrpc.CodeInvalidParams, Message: "missing required uri"}
		}
		entry := byURI[params.URI]
		if entry == nil {
			return nil, &jsonrpc.Error{Code: jsonrpc.CodeInvalidParams, Message: "No skill is served at " + params.URI}
		}
		return &getSkillResult{skillsEnvelope: envelopeFor(params.Meta), Skill: entry}, nil
	}); err != nil {
		panic(err)
	}
}

func skillURI(name, path string) string {
	return "skill://" + name + "/" + path
}

// frontmatter is SKILL.md's YAML frontmatter as a JSON object, which the
// extension requires to equal what a host parses out of the file itself.
func frontmatter(skill skills.Skill) map[string]any {
	rest, _ := strings.CutPrefix(skill.Files[0].Content, "---\n")
	end := strings.Index(rest, "\n---\n")
	if end < 0 {
		panic(fmt.Sprintf("mcpserver: skill %s has no frontmatter", skill.Name))
	}
	var fm map[string]any
	if err := yaml.Unmarshal([]byte(rest[:end]), &fm); err != nil {
		panic(fmt.Sprintf("mcpserver: skill %s frontmatter: %v", skill.Name, err))
	}
	return fm
}
