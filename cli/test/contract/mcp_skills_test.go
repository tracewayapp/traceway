package contract

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/tracewayapp/traceway/cli/v2/pkg/skills"
)

type skillsListParams struct {
	mcp.ParamsBase
	Cursor string `json:"cursor,omitempty"`
}

type skillsListResult struct {
	mcp.ResultBase
	ResultType string `json:"resultType"`
	Skills     []struct {
		URI         string         `json:"uri"`
		Frontmatter map[string]any `json:"frontmatter"`
		Resources   []struct {
			URI    string `json:"uri"`
			Digest string `json:"digest"`
			Size   int    `json:"size"`
		} `json:"resources"`
	} `json:"skills"`
}

// TestContract_mcpServesTheMCPFlavorOfTheSkills reads every skill over the
// mounted servers and compares its files with skills.MCP(), the flavor
// written for the server's tools. The published CLI flavor in skills/ and
// plugins/ is held to its sources by just gen-skills-check.
func TestContract_mcpServesTheMCPFlavorOfTheSkills(t *testing.T) {
	expected := map[string]map[string]string{}
	for _, skill := range skills.MCP() {
		files := map[string]string{}
		for _, file := range skill.Files {
			files[file.Path] = file.Content
		}
		expected[skill.Name] = files
	}
	for _, tc := range []struct {
		path, scope string
		want        []string
	}{
		{"/mcp", "traceway:read", []string{"traceway", "traceway-learn", "traceway-setup"}},
		{"/mcp/write", "traceway:write", []string{"traceway", "traceway-learn", "traceway-setup", "traceway-write"}},
	} {
		t.Run(tc.path, func(t *testing.T) {
			client := mcp.NewClient(&mcp.Implementation{Name: "contract-skills", Version: "0"}, nil)
			if err := mcp.AddSendingCustomMethod[*skillsListParams, *skillsListResult](client, "skills/list"); err != nil {
				t.Fatal(err)
			}
			cs, err := client.Connect(t.Context(), &mcp.StreamableClientTransport{
				Endpoint:   baseURL + tc.path,
				HTTPClient: &http.Client{Transport: bearerTransport{oauthScopedAccessToken(t, tc.scope)}, Timeout: 60 * time.Second},
			}, nil)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = cs.Close() })

			res, err := mcp.CallCustomMethod[*skillsListParams, *skillsListResult](t.Context(), cs, "skills/list", &skillsListParams{})
			if err != nil {
				t.Fatalf("skills/list: %v", err)
			}
			var names []string
			for _, skill := range res.Skills {
				name, _ := skill.Frontmatter["name"].(string)
				names = append(names, name)
				for _, file := range skill.Resources {
					read, err := cs.ReadResource(t.Context(), &mcp.ReadResourceParams{URI: file.URI})
					if err != nil {
						t.Fatalf("resources/read %s: %v", file.URI, err)
					}
					served := read.Contents[0].Text
					sum := sha256.Sum256([]byte(served))
					if len(served) != file.Size || "sha256:"+hex.EncodeToString(sum[:]) != file.Digest {
						t.Errorf("%s does not match its manifest entry", file.URI)
					}
					path := strings.TrimPrefix(file.URI, "skill://"+name+"/")
					want, ok := expected[name][path]
					if !ok || want != served {
						t.Errorf("%s differs from the MCP flavor of the skill (known file: %v)", file.URI, ok)
					}
				}
				if len(skill.Resources) != len(expected[name]) {
					t.Errorf("%s serves %d files, the MCP flavor has %d", name, len(skill.Resources), len(expected[name]))
				}
			}
			if !slices.Equal(names, tc.want) {
				t.Errorf("skills/list on %s = %v, want %v", tc.path, names, tc.want)
			}
		})
	}
}
