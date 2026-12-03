package mcpserver

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/jsonrpc"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"gopkg.in/yaml.v3"

	"github.com/tracewayapp/traceway/cli/v2/pkg/client"
)

func connectSkillsClient(t *testing.T, allowWrite bool, protocolVersion string) *mcp.ClientSession {
	t.Helper()
	srv := New(Config{Client: client.New("http://127.0.0.1:1", client.WithJWT("tok")), Version: "test", AllowWrite: allowWrite})
	serverTransport, clientTransport := mcp.NewInMemoryTransports()
	if _, err := srv.Connect(t.Context(), serverTransport, nil); err != nil {
		t.Fatalf("server connect: %v", err)
	}
	c := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "0"}, nil)
	if err := mcp.AddSendingCustomMethod[*listSkillsParams, *listSkillsResult](c, "skills/list"); err != nil {
		t.Fatal(err)
	}
	if err := mcp.AddSendingCustomMethod[*getSkillParams, *getSkillResult](c, "skills/get"); err != nil {
		t.Fatal(err)
	}
	cs, err := c.Connect(t.Context(), clientTransport, &mcp.ClientSessionOptions{ProtocolVersion: protocolVersion})
	if err != nil {
		t.Fatalf("client connect: %v", err)
	}
	t.Cleanup(func() { _ = cs.Close() })
	return cs
}

func listSkills(t *testing.T, cs *mcp.ClientSession) *listSkillsResult {
	t.Helper()
	res, err := mcp.CallCustomMethod[*listSkillsParams, *listSkillsResult](t.Context(), cs, "skills/list", &listSkillsParams{})
	if err != nil {
		t.Fatalf("skills/list: %v", err)
	}
	return res
}

func TestSkillsAreServedOverTheSkillsExtension(t *testing.T) {
	for _, tc := range []struct {
		name       string
		allowWrite bool
		want       []string
	}{
		{"read server", false, []string{"traceway", "traceway-learn", "traceway-setup"}},
		{"write server", true, []string{"traceway", "traceway-learn", "traceway-setup", "traceway-write"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cs := connectSkillsClient(t, tc.allowWrite, "")
			listed := listSkills(t, cs)

			var names []string
			for _, s := range listed.Skills {
				names = append(names, s.Frontmatter["name"].(string))
			}
			if !slices.Equal(names, tc.want) {
				t.Fatalf("skills/list names = %v, want %v", names, tc.want)
			}

			var skillResources []string
			for r, err := range cs.Resources(t.Context(), nil) {
				if err != nil {
					t.Fatal(err)
				}
				if strings.HasPrefix(r.URI, "skill://") {
					skillResources = append(skillResources, r.URI)
				}
			}

			var manifested []string
			for _, entry := range listed.Skills {
				checkSkillEntry(t, cs, entry)
				for _, f := range entry.Resources {
					manifested = append(manifested, f.URI)
				}
				got, err := mcp.CallCustomMethod[*getSkillParams, *getSkillResult](t.Context(), cs, "skills/get", &getSkillParams{URI: entry.URI})
				if err != nil {
					t.Fatalf("skills/get %s: %v", entry.URI, err)
				}
				if !reflect.DeepEqual(got.Skill, entry) {
					t.Errorf("skills/get %s differs from its skills/list entry", entry.URI)
				}
			}
			slices.Sort(skillResources)
			slices.Sort(manifested)
			if !slices.Equal(skillResources, manifested) {
				t.Errorf("skill:// resources %v are not exactly the manifested files %v", skillResources, manifested)
			}
		})
	}
}

// checkSkillEntry does what the extension requires of a host before it loads
// a skill: every file reads back with the manifest's size and digest, and the
// frontmatter parsed from SKILL.md equals the entry's.
func checkSkillEntry(t *testing.T, cs *mcp.ClientSession, entry *skillEntry) {
	t.Helper()
	name, _ := entry.Frontmatter["name"].(string)
	if entry.URI != "skill://"+name+"/SKILL.md" {
		t.Errorf("entry uri %s does not end in the skill name %q", entry.URI, name)
	}
	if desc, _ := entry.Frontmatter["description"].(string); desc == "" {
		t.Errorf("%s: no description", entry.URI)
	}
	total := 0
	for _, f := range entry.Resources {
		if !strings.HasPrefix(f.URI, "skill://"+name+"/") {
			t.Errorf("%s lists %s outside the skill", entry.URI, f.URI)
		}
		res, err := cs.ReadResource(t.Context(), &mcp.ReadResourceParams{URI: f.URI})
		if err != nil {
			t.Fatalf("resources/read %s: %v", f.URI, err)
		}
		text := res.Contents[0].Text
		sum := sha256.Sum256([]byte(text))
		if len(text) != f.Size || "sha256:"+hex.EncodeToString(sum[:]) != f.Digest {
			t.Errorf("%s does not match its manifest entry", f.URI)
		}
		total += f.Size
		if f.URI != entry.URI {
			continue
		}
		rest, _ := strings.CutPrefix(text, "---\n")
		end := strings.Index(rest, "\n---\n")
		var fm map[string]any
		if err := yaml.Unmarshal([]byte(rest[:max(end, 0)]), &fm); err != nil || end < 0 {
			t.Fatalf("%s: frontmatter does not parse: %v", f.URI, err)
		}
		want, _ := json.Marshal(fm)
		got, _ := json.Marshal(entry.Frontmatter)
		if string(want) != string(got) {
			t.Errorf("%s: entry frontmatter %s, file frontmatter %s", entry.URI, got, want)
		}
	}
	if !slices.ContainsFunc(entry.Resources, func(f skillFile) bool { return f.URI == entry.URI }) {
		t.Errorf("%s: manifest does not list SKILL.md", entry.URI)
	}
	if len(entry.Resources) > 512 || total > 16<<20 {
		t.Errorf("%s exceeds the extension's per-skill limits", entry.URI)
	}
}

func TestSkillsExtensionDeclaredAndEnvelopePerProtocol(t *testing.T) {
	old := connectSkillsClient(t, false, "2025-11-25")
	if _, ok := old.InitializeResult().Capabilities.Extensions[skillsExtension]; !ok {
		t.Errorf("initialize does not declare %s", skillsExtension)
	}
	if res := listSkills(t, old); res.ResultType != "" || res.TTLMs != nil || res.CacheScope != "" {
		t.Errorf("2025-11-25 skills/list carries %+v, want no resultType or cache hints", res.skillsEnvelope)
	}

	current := connectSkillsClient(t, false, "2026-07-28")
	res := listSkills(t, current)
	if res.ResultType != "complete" || res.TTLMs == nil || res.CacheScope != "public" {
		t.Errorf("2026-07-28 skills/list carries %+v, want resultType complete with ttlMs and cacheScope", res.skillsEnvelope)
	}
}

func TestSkillsGetRejectsAnythingButAServedSkill(t *testing.T) {
	cs := connectSkillsClient(t, false, "")
	for _, uri := range []string{
		"skill://traceway-write/SKILL.md",
		"skill://traceway/performance.md",
		"skill://nope/SKILL.md",
		"",
	} {
		_, err := mcp.CallCustomMethod[*getSkillParams, *getSkillResult](t.Context(), cs, "skills/get", &getSkillParams{URI: uri})
		var rpcErr *jsonrpc.Error
		if !errors.As(err, &rpcErr) || rpcErr.Code != jsonrpc.CodeInvalidParams {
			t.Errorf("skills/get %q: err = %v, want invalid params", uri, err)
		}
	}
}
