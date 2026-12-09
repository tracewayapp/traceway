package mcpserver

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/tracewayapp/traceway/cli/v2/pkg/client"
)

var sreTools = map[string]bool{
	"get_ai_sre": true, "list_ai_sre_reports": true,
	"investigate_issue": false, "set_ai_sre_enabled": false, "set_ai_sre_monthly_limit": false,
}

// connectCloud serves backend as a Traceway Cloud instance.
func connectCloud(t *testing.T, backend http.Handler, allowWrite bool) *mcp.ClientSession {
	t.Helper()
	ts := httptest.NewServer(backend)
	t.Cleanup(ts.Close)
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", ts.URL)
	srv := New(Config{Client: client.New(ts.URL, client.WithJWT("tok")), DefaultProjectID: "p-1", InstanceURL: ts.URL, Version: "test", AllowWrite: allowWrite})
	st, ct := mcp.NewInMemoryTransports()
	if _, err := srv.Connect(t.Context(), st, nil); err != nil {
		t.Fatal(err)
	}
	cs, err := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "1"}, nil).Connect(t.Context(), ct, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = cs.Close() })
	return cs
}

func toolNames(t *testing.T, cs *mcp.ClientSession) map[string]*mcp.Tool {
	t.Helper()
	res, err := cs.ListTools(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]*mcp.Tool{}
	for _, tool := range res.Tools {
		out[tool.Name] = tool
	}
	return out
}

// AI SRE exists only on Traceway Cloud: another instance never lists its tools.
func TestSRETools_onlyOnCloud(t *testing.T) {
	t.Setenv("TRACEWAY_CLOUD_ORIGIN", "")
	for name := range toolNames(t, connectWrite(t, emptyBackend(), "p-1")) {
		if _, ok := sreTools[name]; ok {
			t.Errorf("%s is listed by a server that is not Traceway Cloud", name)
		}
	}
	read := toolNames(t, connectCloud(t, emptyBackend(), false))
	write := toolNames(t, connectCloud(t, emptyBackend(), true))
	for name, readOnly := range sreTools {
		tool, ok := write[name]
		if !ok {
			t.Errorf("%s missing on a Cloud write server", name)
			continue
		}
		if tool.Annotations == nil || tool.Annotations.ReadOnlyHint != readOnly || tool.OutputSchema == nil {
			t.Errorf("%s annotations or schema wrong", name)
		}
		if _, ok := read[name]; ok != readOnly {
			t.Errorf("%s on the read server = %v, want %v", name, ok, readOnly)
		}
	}
}

// The tools resolve the project's organization, then call its AI SRE routes
// with the project for the agent write gate.
func TestSRETools_callTheOrganizationRoutes(t *testing.T) {
	var mu sync.Mutex
	var calls []string
	var bodies []map[string]any
	backend := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		calls = append(calls, r.Method+" "+r.URL.RequestURI())
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		bodies = append(bodies, body)
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/api/projects":
			_, _ = w.Write([]byte(`[{"id":"p-1","name":"Checkout API","organizationId":7}]`))
		case r.URL.Path == "/api/organizations/7/sre/status":
			_, _ = w.Write([]byte(`{"organizationId":7,"on":true,"state":"on","freeOnly":true,"freeFixesLeft":3,"projects":[],"working":[{"issue":"1b74e1356d9e56ab","step":"Testing the fix"}],"pageUrl":"https://cloud.tracewayapp.com/ai-sre?organizationId=7"}`))
		case r.URL.Path == "/api/organizations/7/sre/switch":
			_, _ = w.Write([]byte(`{"on":true,"message":"The AI SRE agent is on for its 3 free bug fixes left. To keep it going after them, add a card on its AI SRE page.","url":"https://cloud.tracewayapp.com/ai-sre?organizationId=7"}`))
		case r.Method == http.MethodPut && r.URL.Path == "/api/organizations/7/sre":
			_, _ = w.Write([]byte(`{"ok":true,"monthlyMaxCents":1230}`))
		case strings.HasSuffix(r.URL.Path, "/investigate"):
			w.WriteHeader(http.StatusAccepted)
			_, _ = w.Write([]byte(`{"id":"run-1"}`))
		default:
			_, _ = w.Write([]byte(`{}`))
		}
	})
	cs := connectCloud(t, backend, true)
	last := func() (string, map[string]any, string) {
		mu.Lock()
		defer mu.Unlock()
		return calls[len(calls)-1], bodies[len(bodies)-1], strings.Join(calls, ",")
	}

	// The status is Cloud's, passed on whole.
	res := callTool(t, cs, "get_ai_sre", map[string]any{})
	if res.IsError || !strings.Contains(resultText(t, res), "Testing the fix") || !strings.Contains(resultText(t, res), `"freeOnly":true`) {
		t.Fatalf("get_ai_sre: %s", resultText(t, res))
	}
	if call, _, _ := last(); call != "GET /api/organizations/7/sre/status" {
		t.Errorf("get_ai_sre called %q", call)
	}

	res = callTool(t, cs, "investigate_issue", map[string]any{"hash": "1b74e1356d9e56ab"})
	if res.IsError || !strings.Contains(resultText(t, res), "run-1") {
		t.Fatalf("investigate: %s", resultText(t, res))
	}
	call, body, _ := last()
	if want := "POST /api/organizations/7/sre/projects/p-1/investigate?projectId=p-1"; call != want {
		t.Errorf("investigate called %q, want %q", call, want)
	}
	if body["issue"] != "1b74e1356d9e56ab" || body["requestID"] == "" {
		t.Errorf("investigate body = %v", body)
	}
	if res := callTool(t, cs, "investigate_issue", map[string]any{"hash": "not-a-hash"}); !res.IsError {
		t.Error("a malformed hash is refused before any call")
	}

	// Switching is one call; what it came to (here: no card, on for the free
	// bug fixes) is Cloud's answer, with the AI SRE page's link.
	res = callTool(t, cs, "set_ai_sre_enabled", map[string]any{"enabled": true})
	text := resultText(t, res)
	if res.IsError || !strings.Contains(text, "on for its 3 free bug fixes left") || !strings.Contains(text, "ai-sre?organizationId=7") {
		t.Fatalf("enable: %s", text)
	}
	if call, body, _ := last(); call != "POST /api/organizations/7/sre/switch?projectId=p-1" || body["enabled"] != true || len(body) != 1 {
		t.Errorf("enable called %q with %v", call, body)
	}

	// The limit goes in cents, and the answer is what Cloud stored: $12.39
	// at 10 cents a credit is $12.30.
	res = callTool(t, cs, "set_ai_sre_monthly_limit", map[string]any{"dollars": 12.39})
	if res.IsError || !strings.Contains(resultText(t, res), "$12.30") {
		t.Fatalf("limit: %s", resultText(t, res))
	}
	// Only the limit: the server keeps AI SRE on or off as it is.
	if call, body, _ := last(); call != "PUT /api/organizations/7/sre?projectId=p-1" || body["monthlyMaxCents"] != float64(1239) || len(body) != 1 {
		t.Errorf("limit called %q with %v", call, body)
	}
}

// A Cloud server with AI SRE switched off answers 404 on every AI SRE route:
// each tool says AI SRE is not available, and never blames the project's
// repository.
func TestSRETools_switchedOffOnTheServer(t *testing.T) {
	backend := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/projects" {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`[{"id":"p-1","name":"Checkout API","organizationId":7}]`))
			return
		}
		http.NotFound(w, r)
	})
	cs := connectCloud(t, backend, true)

	for name, args := range map[string]map[string]any{
		"get_ai_sre":               {},
		"list_ai_sre_reports":      {},
		"set_ai_sre_enabled":       {"enabled": false},
		"set_ai_sre_monthly_limit": {"dollars": 25},
		"investigate_issue":        {"hash": "1b74e1356d9e56ab"},
	} {
		res := callTool(t, cs, name, args)
		text := resultText(t, res)
		if !res.IsError || !strings.Contains(text, "not_available") || !strings.Contains(text, "AI SRE is not available on this server") {
			t.Errorf("%s: %s", name, text)
		}
		if strings.Contains(text, "repository") {
			t.Errorf("%s blames the repository: %s", name, text)
		}
	}
}
