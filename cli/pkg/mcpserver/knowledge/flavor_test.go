package knowledge

import (
	"io/fs"
	"regexp"
	"slices"
	"strings"
	"testing"
)

func chunkNames(t *testing.T) []string {
	t.Helper()
	var names []string
	err := fs.WalkDir(FS, ".", func(p string, d fs.DirEntry, err error) error {
		if err == nil && !d.IsDir() && strings.HasSuffix(p, ".md") {
			names = append(names, p)
		}
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	return names
}

// Every chunk's flavor markers pair up, and neither flavor leaks a marker.
func TestEveryChunkRendersInBothFlavors(t *testing.T) {
	for _, name := range chunkNames(t) {
		raw, _ := FS.ReadFile(name)
		for _, f := range []Flavor{CLI, MCP} {
			if _, err := SelectFlavor(string(raw), f); err != nil {
				t.Errorf("%s: %v", name, err)
				continue
			}
			text := Render(name, f)
			for _, mark := range []string{markCLI, markMCP, markEnd} {
				if strings.Contains(text, mark) {
					t.Errorf("%s: flavor %d still contains %s", name, f, mark)
				}
			}
		}
	}
}

func TestSelectFlavorRejectsMalformedBlocks(t *testing.T) {
	for _, text := range []string{
		"<!-- cli -->\na\n",
		"<!-- end -->\n",
		"<!-- mcp -->\na\n<!-- mcp -->\n<!-- end -->\n",
		"<!-- cli -->\n<!-- cli -->\n<!-- end -->\n",
	} {
		if _, err := SelectFlavor(text, CLI); err == nil {
			t.Errorf("SelectFlavor(%q) accepted malformed markers", text)
		}
	}
	got, err := SelectFlavor("a\n<!-- cli -->\nb\n<!-- mcp -->\nc\n<!-- end -->\nd\n", MCP)
	if err != nil || got != "a\nc\nd\n" {
		t.Errorf("MCP flavor = %q, %v", got, err)
	}
	got, _ = SelectFlavor("a\n<!-- cli -->\nb\n<!-- mcp -->\nc\n<!-- end -->\nd\n", CLI)
	if got != "a\nb\nd\n" {
		t.Errorf("CLI flavor = %q", got)
	}
}

// The MCP flavor of every chunk is free of CLI usage. tool-map.md and the
// server instructions are served as they are and are exempt: the tool map's
// subject is the CLI commands.
func TestMCPFlavorOfEveryChunkHasNoCLI(t *testing.T) {
	for _, name := range chunkNames(t) {
		if verbatim[name] {
			continue
		}
		if left := CLILeftovers(Render(name, MCP), ChunkText); len(left) > 0 {
			t.Errorf("%s: the MCP flavor still has CLI usage %q; add a <!-- mcp --> block or a Commands entry", name, left)
		}
	}
}

func TestTranslateCommand(t *testing.T) {
	for _, tc := range []struct{ in, want string }{
		{"traceway exceptions show <hash> --page-size 5", `get_exception {"hash": "<hash>", "page_size": 5}`},
		{"exceptions list --since 7d --search \"<text>\" --include-archived", `list_exceptions {"since": "7d", "search": "<text>", "include_archived": true}`},
		{"traceway logs query --service checkout-api --min-severity 17 --output json", `query_logs {"service_name": "checkout-api", "min_severity": 17}`},
		{"traceway metrics query --name system.cpu.utilization --tag state=idle --aggregation min --since 24h", `query_metrics {"since": "24h", "queries": [{"name": "system.cpu.utilization", "tag_filters": {"state": "idle"}, "aggregation": "min"}]}`},
		{"traceway metrics query --promql 1 --since 1h", `query_metrics {"since": "1h", "queries": [{"promql": "1"}]}`},
		{"traceway metrics query --name m --threshold 200", `query_metrics {"queries": [{"name": "m", "threshold": 200}]}`},
		{"traceway-write exceptions archive <hash>... --yes", `archive_exceptions {"hashes": ["<hash>"]}`},
		{"alerts disable 7", `set_notification_rule_enabled {"id": 7, "enabled": false}`},
		{"alerts snooze <id> --minutes 60", `snooze_notification_rule {"id": "<id>", "duration_minutes": 60}`},
		{"traceway-write schedules delete-override 4 9 --organization 1 --yes", `delete_oncall_override {"id": 4, "child_id": 9, "organization_id": 1}`},
		{"traceway-write slos create --file slo.json --yes", `create_slo {"data": <slo.json>}`},
		{"traceway-write dashboards embed 42 --tag account_id=acme --expires-in-days 3", `create_dashboard_embed {"id": 42, "tag_filters": {"account_id": "acme"}, "expires_in_days": 3}`},
		{"traceway projects list", "list_projects"},
	} {
		got, ok := TranslateCommand(tc.in)
		if !ok || got != tc.want {
			t.Errorf("TranslateCommand(%q) = %q, %v; want %q", tc.in, got, ok, tc.want)
		}
	}
	for _, in := range []string{
		"traceway login --url https://x",
		"traceway projects use <id>",
		"traceway exceptions show $HASH --output json | jq .",
		"traceway slos validate create --file slo.json",
		"git log --since 1h",
		"traceway endpoints list [--search S]",
	} {
		if got, ok := TranslateCommand(in); ok {
			t.Errorf("TranslateCommand(%q) = %q, want no translation", in, got)
		}
	}
}

func TestToMCPRewritesTablesBlocksAndLinks(t *testing.T) {
	in := "| Task | CLI | MCP tool |\n|---|---|---|\n| List | `traceway alerts list` | `list_notification_rules` |\n\n" +
		"```bash\ntraceway pages list   # open pages\n```\n\nSee [rum.md](rum.md) and `performance.md`; keep `--obfuscate` and `git log --since 1h`.\n"
	want := "| Task | MCP tool |\n|---|---|\n| List | `list_notification_rules` |\n\n" +
		"```\nlist_pages  # open pages\n```\n\nSee `traceway://knowledge/learn/rum` and `traceway://knowledge/performance`; keep `--obfuscate` and `git log --since 1h`.\n"
	if got := ToMCP(in, ChunkText); got != want {
		t.Errorf("ToMCP:\n%s\nwant:\n%s", got, want)
	}
}

// tool-map.md is the human-readable copy of Commands (the evals parse it
// too); every pair it lists must be one Commands translates the same way.
func TestToolMapMatchesCommands(t *testing.T) {
	rowRe := regexp.MustCompile("^\\| *(`[^|]*`[^|]*)\\| *(`[^|]*`[^|]*)\\|")
	spanRe := regexp.MustCompile("`([^`]+)`")
	pairs := 0
	for _, line := range strings.Split(MustRead("tool-map.md"), "\n") {
		m := rowRe.FindStringSubmatch(strings.ReplaceAll(line, `\|`, "/"))
		if m == nil {
			continue
		}
		var tools []string
		for _, s := range spanRe.FindAllStringSubmatch(m[2], -1) {
			tools = append(tools, s[1])
		}
		prev := ""
		for _, s := range spanRe.FindAllStringSubmatch(m[1], -1) {
			words := strings.Fields(s[1])
			if len(words) > 0 && (words[0] == "traceway" || words[0] == "traceway-write") {
				words = words[1:]
			}
			if len(words) > 0 && !nouns[words[0]] && prev != "" {
				words = append([]string{prev}, words...)
			}
			cmd, _ := lookup(words)
			if cmd == nil {
				t.Errorf("tool-map.md row %q: %q is not in Commands", strings.TrimSpace(line), s[1])
				continue
			}
			prev = strings.Fields(cmd.Path)[0]
			pairs++
			if !slices.Contains(tools, cmd.Tool) {
				t.Errorf("tool-map.md pairs %q with %v, Commands with %q", s[1], tools, cmd.Tool)
			}
		}
	}
	if pairs < 30 {
		t.Fatalf("parsed only %d tool-map pairs; the table format changed", pairs)
	}
}

func TestCLILeftoversFindsCLIUsage(t *testing.T) {
	text := "Run `traceway login` first.\n" +
		"Then `pages resolve <id>` and `projects use`.\n" +
		"Pass `--yes`, pipe to jq.\n" +
		"```bash\ntraceway-write alerts list\n```\n"
	want := []string{"traceway login", "`traceway login`", "`pages resolve <id>`", "`projects use`", "jq", "`--yes`", "traceway-write alerts"}
	got := CLILeftovers(text, ChunkText)
	for _, w := range want {
		if !slices.Contains(got, w) {
			t.Errorf("CLILeftovers missed %q; got %q", w, got)
		}
	}
	clean := "Run `traceway setup apply`, start `traceway-write mcp`, keep `--obfuscate`, `git log --since 1h` and `list_pages {\"status\": \"open\"}`.\n"
	if got := CLILeftovers(clean, ChunkText); len(got) > 0 {
		t.Errorf("CLILeftovers(%q) = %q, want none", clean, got)
	}
}
