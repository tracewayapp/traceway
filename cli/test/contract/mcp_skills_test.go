package contract

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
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

// TestContract_mcpServesThePublishedSkills reads every skill over the
// mounted servers and compares each file with the copy published in the
// repository, which is what the skills mirror ships.
func TestContract_mcpServesThePublishedSkills(t *testing.T) {
	published := map[string]string{
		"traceway":       "../../../skills/traceway/",
		"traceway-learn": "../../../skills/traceway-learn/",
		"traceway-setup": "../../../skills/traceway-setup/",
		"traceway-write": "../../../plugins/tw-write/skills/traceway-write/",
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
					want, err := os.ReadFile(published[name] + strings.TrimPrefix(file.URI, "skill://"+name+"/"))
					if err != nil || string(want) != served {
						t.Errorf("%s differs from the published file (%v)", file.URI, err)
					}
				}
			}
			if !slices.Equal(names, tc.want) {
				t.Errorf("skills/list on %s = %v, want %v", tc.path, names, tc.want)
			}
		})
	}
}
