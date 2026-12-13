package knowledge

import (
	"regexp"
	"strconv"
	"strings"
)

// Command is one traceway or traceway-write CLI command and the MCP tool that
// does the same thing. ToMCP rewrites an invocation of Path into a call of
// Tool; an empty Tool marks a command with no MCP counterpart (login, project
// selection, offline validation), which ToMCP leaves alone so the drift tests
// point at it.
type Command struct {
	Path string
	Tool string
	// Args names the positional arguments in order. A trailing "..." takes
	// every remaining argument as an array.
	Args []string
	// Flags renames flags whose parameter is not the flag in snake_case.
	Flags map[string]string
	// Set holds parameters the command implies (alerts enable is enabled: true).
	Set map[string]any
	// Write marks a command that only the write edition (and the write MCP server) has.
	Write bool
	// Offline marks a CLI-only check (validate) that the server repeats on
	// every write, so a block of tool calls simply leaves it out.
	Offline bool
}

func alerting(path, tool string, write bool, args ...string) Command {
	return Command{Path: path, Tool: tool, Args: args, Write: write, Flags: map[string]string{"organization": "organization_id", "file": "data"}}
}

// Commands is the CLI to MCP dictionary. tool-map.md documents the same pairs
// for people; TestToolMapMatchesCommands keeps the two in step.
var Commands = []Command{
	{Path: "projects list", Tool: "list_projects"},
	{Path: "exceptions list", Tool: "list_exceptions"},
	{Path: "exceptions show", Tool: "get_exception", Args: []string{"hash"}},
	{Path: "exceptions occurrence", Tool: "get_exception_occurrence", Args: []string{"id"}},
	{Path: "logs query", Tool: "query_logs", Flags: map[string]string{"service": "service_name"}},
	{Path: "endpoints list", Tool: "list_endpoints"},
	{Path: "endpoints requests", Tool: "list_endpoint_requests", Args: []string{"endpoint"}},
	{Path: "endpoints show", Tool: "get_endpoint_request", Args: []string{"id"}},
	{Path: "endpoints chart", Tool: "endpoints_chart"},
	{Path: "endpoints slow", Tool: "get_slow_endpoint_config", Args: []string{"endpoint"}},
	{Path: "tasks show", Tool: "get_task", Args: []string{"id"}},
	{Path: "ai-traces show", Tool: "get_ai_trace", Args: []string{"id"}},
	{Path: "sessions list", Tool: "list_sessions"},
	{Path: "sessions show", Tool: "get_session", Args: []string{"id"}},
	{Path: "traces show", Tool: "get_trace", Args: []string{"id"}},
	{Path: "metrics query", Tool: "query_metrics"},
	{Path: "metrics discover", Tool: "discover_metrics"},
	{Path: "pages list", Tool: "list_pages"},
	{Path: "pages show", Tool: "get_page", Args: []string{"id"}},
	{Path: "alerts list", Tool: "list_notification_rules"},
	{Path: "monitors list", Tool: "list_checks"},
	{Path: "monitors show", Tool: "get_check", Args: []string{"id"}},
	{Path: "post-mortems list", Tool: "list_post_mortems", Flags: map[string]string{"tag": "tags"}},
	{Path: "post-mortems show", Tool: "get_post_mortem", Args: []string{"id"}},
	{Path: "opamp rules list", Tool: "list_sdk_config_rules"},
	{Path: "opamp preview"},
	{Path: "dashboards list", Tool: "list_dashboards"},
	{Path: "dashboards library", Tool: "dashboard_library"},
	{Path: "dashboards export", Tool: "export_dashboard", Args: []string{"id"}},
	{Path: "dashboards validate", Offline: true},
	alerting("slos list", "list_slos", false),
	alerting("slos show", "get_slo", false, "id"),
	alerting("slos series", "get_slo_series", false, "id"),
	alerting("slos preview", "preview_slo", false),
	alerting("channels list", "list_notification_channels", false),
	alerting("teams list", "list_teams", false),
	alerting("schedules list", "list_oncall_schedules", false),
	alerting("schedules show", "get_oncall_schedule", false, "id"),
	alerting("schedules timeline", "get_oncall_timeline", false, "id"),
	alerting("escalation-policies list", "list_escalation_policies", false),
	alerting("contact-methods list", "list_contact_methods", false),
	alerting("notification-chains show", "get_user_notification_rules", false),
	alerting("notification-history list", "list_notification_history", false),
	alerting("oncall now", "get_oncall_now", false),
	alerting("oncall current", "get_current_oncall", false),
	alerting("organization-members list", "list_organization_members", false),
	alerting("status-pages list", "list_status_pages", false),

	{Path: "exceptions archive", Tool: "archive_exceptions", Args: []string{"hashes..."}, Write: true},
	{Path: "exceptions unarchive", Tool: "unarchive_exceptions", Args: []string{"hashes..."}, Write: true},
	{Path: "pages ack", Tool: "acknowledge_page", Args: []string{"id"}, Write: true},
	{Path: "pages resolve", Tool: "resolve_page", Args: []string{"id"}, Write: true},
	{Path: "alerts enable", Tool: "set_notification_rule_enabled", Args: []string{"id"}, Set: map[string]any{"enabled": true}, Write: true},
	{Path: "alerts disable", Tool: "set_notification_rule_enabled", Args: []string{"id"}, Set: map[string]any{"enabled": false}, Write: true},
	{Path: "alerts snooze", Tool: "snooze_notification_rule", Args: []string{"id"}, Flags: map[string]string{"minutes": "duration_minutes"}, Write: true},
	{Path: "monitors run", Tool: "run_check", Args: []string{"id"}, Write: true},
	{Path: "post-mortems create", Tool: "create_post_mortem", Flags: map[string]string{"content-file": "content_md", "tag": "tags", "incident": "incident_id"}, Write: true},
	{Path: "post-mortems update", Tool: "update_post_mortem", Args: []string{"id"}, Flags: map[string]string{"content-file": "content_md", "tag": "tags", "incident": "incident_id"}, Write: true},
	{Path: "endpoints mark-slow", Tool: "set_slow_endpoint", Args: []string{"endpoint"}, Write: true},
	{Path: "opamp rules create", Write: true},
	{Path: "opamp rules update", Write: true},
	{Path: "opamp rules delete", Tool: "delete_sdk_config_rule", Args: []string{"id"}, Write: true},
	{Path: "opamp rules reorder", Tool: "reorder_sdk_config_rules", Args: []string{"ids..."}, Write: true},
	{Path: "dashboards import", Tool: "import_dashboards", Flags: map[string]string{"file": "data"}, Write: true},
	{Path: "dashboards embed", Tool: "create_dashboard_embed", Args: []string{"id"}, Flags: map[string]string{"tag": "tag_filters"}, Write: true},
	{Path: "tokens create", Tool: "create_read_token", Write: true},
	{Path: "tokens list", Tool: "list_personal_access_tokens", Write: true},
	alerting("monitors create", "create_check", true),
	alerting("monitors update", "update_check", true, "id"),
	alerting("monitors delete", "delete_check", true, "id"),
	alerting("slos create", "create_slo", true),
	alerting("slos update", "update_slo", true, "id"),
	alerting("slos delete", "delete_slo", true, "id"),
	alerting("status-pages create", "create_status_page", true),
	alerting("status-pages update", "update_status_page", true, "id"),
	alerting("status-pages delete", "delete_status_page", true, "id"),
	alerting("channels create", "create_notification_channel", true),
	alerting("channels update", "update_notification_channel", true, "id"),
	alerting("channels delete", "delete_notification_channel", true, "id"),
	alerting("channels test", "test_notification_channel", true, "id"),
	alerting("alerts create", "create_notification_rule", true),
	alerting("alerts update", "update_notification_rule", true, "id"),
	alerting("alerts delete", "delete_notification_rule", true, "id"),
	alerting("teams create", "create_team", true),
	alerting("teams update", "update_team", true, "id"),
	alerting("teams delete", "delete_team", true, "id"),
	alerting("teams set-members", "set_team_members", true, "id"),
	alerting("teams set-projects", "set_team_projects", true, "id"),
	alerting("schedules create", "create_oncall_schedule", true),
	alerting("schedules update", "update_oncall_schedule", true, "id"),
	alerting("schedules delete", "delete_oncall_schedule", true, "id"),
	alerting("schedules create-override", "create_oncall_override", true, "id"),
	alerting("schedules delete-override", "delete_oncall_override", true, "id", "child_id"),
	alerting("escalation-policies create", "create_escalation_policy", true),
	alerting("escalation-policies update", "update_escalation_policy", true, "id"),
	alerting("escalation-policies delete", "delete_escalation_policy", true, "id"),
	alerting("contact-methods create", "create_contact_method", true),
	alerting("contact-methods update", "update_contact_method", true, "id"),
	alerting("contact-methods delete", "delete_contact_method", true, "id"),
	alerting("contact-methods test", "test_contact_method", true, "id"),
	alerting("contact-methods verify", "verify_contact_method", true, "id"),
	alerting("contact-methods resend-code", "resend_contact_method_code", true, "id"),
	alerting("notification-chains replace", "set_user_notification_rules", true),

	{Path: "login"}, {Path: "logout"}, {Path: "version"}, {Path: "mcp"},
	{Path: "profiles list"}, {Path: "profiles use"}, {Path: "projects use"},
	{Path: "setup apply"},
	{Path: "slos validate", Offline: true}, {Path: "channels validate", Offline: true}, {Path: "alerts validate", Offline: true},
	{Path: "teams validate", Offline: true}, {Path: "schedules validate", Offline: true}, {Path: "escalation-policies validate", Offline: true},
	{Path: "contact-methods validate", Offline: true}, {Path: "notification-chains validate", Offline: true},
	{Path: "status-pages validate", Offline: true},
}

// Flags every command shares. A value of "" means the flag only shapes CLI
// output or confirmation and has no parameter.
var globalFlags = map[string]string{
	"project": "project_id",
	"output":  "",
	"fields":  "",
	"yes":     "",
}

// CLIFlags are the flags of the traceway CLI. A bare flag span ("--since 30d")
// is translated only when it names one of them, so another tool's flag (a
// Flutter build's --obfuscate) is left alone. The ones mapped to false have no
// parameter.
var CLIFlags = map[string]bool{
	"since": true, "from": true, "to": true, "recorded-at": true, "started-at": true, "page": true, "page-size": true,
	"min-severity": true, "search": true, "search-type": true, "order-by": true, "sort-direction": true,
	"include-archived": true, "interval-minutes": true, "metric-type": true, "whole-range": true, "service": true,
	"trace-id": true, "threshold": true, "aggregation": true, "group-by": true, "tag": true, "name": true, "key": true,
	"file": true, "content-file": true, "minutes": true, "archive-issue": true, "unlink-incident": true,
	"expected-updated-at": true, "organization": true, "incident": true, "offset-ms": true, "reason": true,
	"title": true, "mode": true, "timeframe": true, "expires-in-days": true, "expires-at": true, "theme": true,
	"status": true, "project": true,
	"yes": false, "output": false, "fields": false, "url": false, "profile": false, "username": false, "password": false,
	"password-stdin": false, "token": false, "token-stdin": false, "no-browser": false, "plan": false,
}

// Flags that take no value.
var boolFlags = map[string]bool{
	"include-archived": true, "whole-range": true, "archive-issue": true, "unlink-incident": true, "yes": true,
}

var nouns = func() map[string]bool {
	m := map[string]bool{}
	for _, c := range Commands {
		m[strings.Fields(c.Path)[0]] = true
	}
	return m
}()

// ToMCP rewrites the CLI vocabulary of a markdown text for an agent that
// uses the MCP tools instead:
//
//   - a table with a CLI (or File) column next to an MCP column loses the
//     CLI column;
//   - an inline code span holding a CLI command becomes the tool call, and a
//     span holding one CLI flag becomes the parameter;
//   - a bash block made only of CLI commands becomes a block of tool calls;
//   - a chunk file name becomes its traceway://knowledge resource.
//
// What it cannot rewrite (pipelines, shell variables, commands without a
// tool) stays as it is, for a <!-- mcp --> block in the source to replace.
func ToMCP(text string, kind TextKind) string {
	lines := strings.SplitAfter(text, "\n")
	var out []string
	for i := 0; i < len(lines); i++ {
		line := lines[i]
		trimmed := strings.TrimSpace(line)
		if strings.HasPrefix(trimmed, "```") {
			end := i + 1
			for end < len(lines) && !strings.HasPrefix(strings.TrimSpace(lines[end]), "```") {
				end++
			}
			if end >= len(lines) {
				out = append(out, lines[i:]...)
				break
			}
			out = append(out, translateBlock(lines[i:end+1])...)
			i = end
			continue
		}
		if isTableRow(trimmed) && i+1 < len(lines) && isTableSeparator(strings.TrimSpace(lines[i+1])) {
			end := i + 2
			for end < len(lines) && isTableRow(strings.TrimSpace(lines[end])) {
				end++
			}
			for _, row := range dropCLIColumn(lines[i:end]) {
				out = append(out, linkChunks(dedupe(translateSpans(row, kind))))
			}
			i = end - 1
			continue
		}
		out = append(out, linkChunks(dedupe(translateSpans(line, kind))))
	}
	return strings.Join(out, "")
}

func isTableRow(s string) bool { return strings.HasPrefix(s, "|") && strings.HasSuffix(s, "|") }

func isTableSeparator(s string) bool {
	return isTableRow(s) && strings.Trim(s, "|-: ") == ""
}

// splitRow splits a table row on the pipes that separate cells, not on \|
// or on a pipe inside a code span.
func splitRow(row string) []string {
	var cells []string
	var cell strings.Builder
	inCode := false
	for i := 0; i < len(row); i++ {
		c := row[i]
		switch {
		case c == '\\' && i+1 < len(row):
			cell.WriteByte(c)
			cell.WriteByte(row[i+1])
			i++
			continue
		case c == '`':
			inCode = !inCode
		case c == '|' && !inCode:
			cells = append(cells, cell.String())
			cell.Reset()
			continue
		}
		cell.WriteByte(c)
	}
	return append(cells, cell.String())
}

func dropCLIColumn(rows []string) []string {
	header := splitRow(strings.TrimSpace(rows[0]))
	drop, hasMCP := -1, false
	for i, cell := range header {
		switch name := strings.TrimSpace(cell); {
		case name == "CLI" || name == "CLI command" || name == "File":
			drop = i
		case strings.HasPrefix(name, "MCP"):
			hasMCP = true
		}
	}
	if drop < 0 || !hasMCP {
		return rows
	}
	out := make([]string, len(rows))
	for r, row := range rows {
		nl := ""
		if strings.HasSuffix(row, "\n") {
			nl = "\n"
		}
		cells := splitRow(strings.TrimRight(row, "\n"))
		if drop < len(cells) {
			cells = append(cells[:drop], cells[drop+1:]...)
		}
		out[r] = strings.Join(cells, "|") + nl
	}
	return out
}

var codeSpanRe = regexp.MustCompile("`([^`\n]+)`")

func translateSpans(line string, kind TextKind) string {
	return codeSpanRe.ReplaceAllStringFunc(line, func(span string) string {
		inner := span[1 : len(span)-1]
		unescaped := strings.ReplaceAll(inner, `\|`, "|")
		if strings.HasPrefix(unescaped, "--") {
			if kind == HandWrittenText {
				return span
			}
			if p, ok := translateFlag(unescaped); ok {
				return "`" + p + "`"
			}
			return span
		}
		if call, ok := TranslateCommand(unescaped); ok {
			return "`" + call + "`"
		}
		return span
	})
}

// translateFlag turns one bare flag ("--since 30d", "--recorded-at") into the
// parameter a reader passes instead.
func translateFlag(s string) (string, bool) {
	toks, ok := tokenize(s)
	if !ok || len(toks) > 2 {
		return "", false
	}
	name := strings.TrimPrefix(toks[0], "--")
	if !CLIFlags[name] {
		return "", false
	}
	param := flagParam(name, nil)
	if param == "" {
		return "", false
	}
	if len(toks) == 1 {
		return param, true
	}
	return param + ": " + renderValue(toks[1]), true
}

var snakeFlags = map[string]string{
	"service":      "service_name",
	"minutes":      "duration_minutes",
	"content-file": "content_md",
	"file":         "data",
	"organization": "organization_id",
	"incident":     "incident_id",
}

func flagParam(name string, cmd *Command) string {
	if cmd != nil {
		if p, ok := cmd.Flags[name]; ok {
			return p
		}
	}
	if p, ok := globalFlags[name]; ok {
		return p
	}
	if cmd == nil {
		if name == "tag" {
			return ""
		}
		if p, ok := snakeFlags[name]; ok {
			return p
		}
	}
	return strings.ReplaceAll(name, "-", "_")
}

// lookup finds the longest command path the words start with.
func lookup(words []string) (*Command, int) {
	var best *Command
	n := 0
	for i := range Commands {
		path := strings.Fields(Commands[i].Path)
		if len(path) > len(words) || len(path) <= n {
			continue
		}
		match := true
		for j, w := range path {
			if words[j] != w {
				match = false
				break
			}
		}
		if match {
			best, n = &Commands[i], len(path)
		}
	}
	return best, n
}

// TranslateCommand turns one CLI invocation, with or without the binary name,
// into an MCP tool call such as `get_exception {"hash": "<hash>"}`.
func TranslateCommand(s string) (string, bool) {
	toks, ok := tokenize(s)
	if !ok || len(toks) == 0 {
		return "", false
	}
	if toks[0] == "traceway" || toks[0] == "traceway-write" {
		toks = toks[1:]
	} else if !nouns[toks[0]] {
		return "", false
	}
	cmd, n := lookup(toks)
	if cmd == nil || cmd.Tool == "" {
		return "", false
	}
	if cmd.Path == "metrics query" {
		return translateMetricsQuery(toks[n:])
	}
	params := &orderedParams{}
	rest := toks[n:]
	argi := 0
	for i := 0; i < len(rest); i++ {
		tok := rest[i]
		if strings.HasPrefix(tok, "--") {
			name := strings.TrimPrefix(tok, "--")
			if eq := strings.IndexByte(name, '='); eq >= 0 {
				rest = append(rest[:i+1], append([]string{name[eq+1:]}, rest[i+1:]...)...)
				name = name[:eq]
			}
			param := flagParam(name, cmd)
			hasValue := !boolFlags[name] && i+1 < len(rest) && !strings.HasPrefix(rest[i+1], "--")
			value := "true"
			if hasValue {
				i++
				value = rest[i]
			}
			if param == "" {
				continue
			}
			if !hasValue {
				params.set(param, "true")
				continue
			}
			switch param {
			case "tags":
				params.appendTo(param, renderValue(value))
			case "tag_filters":
				k, v, found := strings.Cut(value, "=")
				if !found {
					return "", false
				}
				params.addToMap(param, k, renderString(v))
			case "data", "content_md":
				params.set(param, "<"+value+">")
			default:
				params.set(param, renderValue(value))
			}
			continue
		}
		if argi >= len(cmd.Args) {
			if len(cmd.Args) > 0 && strings.HasSuffix(cmd.Args[len(cmd.Args)-1], "...") {
				params.appendTo(strings.TrimSuffix(cmd.Args[len(cmd.Args)-1], "..."), renderValue(strings.TrimSuffix(tok, "...")))
				continue
			}
			return "", false
		}
		name := cmd.Args[argi]
		argi++
		if strings.HasSuffix(name, "...") {
			params.appendTo(strings.TrimSuffix(name, "..."), renderValue(strings.TrimSuffix(tok, "...")))
		} else {
			params.set(name, renderValue(tok))
		}
	}
	for k, v := range cmd.Set {
		params.set(k, strconv.FormatBool(v.(bool)))
	}
	return cmd.Tool + params.render(), true
}

func translateMetricsQuery(rest []string) (string, bool) {
	top, query := &orderedParams{}, &orderedParams{}
	for i := 0; i < len(rest); i++ {
		tok := rest[i]
		if !strings.HasPrefix(tok, "--") {
			return "", false
		}
		name := strings.TrimPrefix(tok, "--")
		if boolFlags[name] {
			top.set(flagParam(name, nil), "true")
			continue
		}
		if i+1 >= len(rest) {
			return "", false
		}
		i++
		value := rest[i]
		switch name {
		case "name", "aggregation", "group-by", "promql":
			query.set(strings.ReplaceAll(name, "-", "_"), renderString(value))
		case "threshold":
			query.set(name, renderValue(value))
		case "tag":
			k, v, found := strings.Cut(value, "=")
			if !found {
				return "", false
			}
			query.addToMap("tag_filters", k, renderString(v))
		case "output", "fields":
		default:
			top.set(flagParam(name, nil), renderValue(value))
		}
	}
	if len(query.keys) > 0 {
		top.set("queries", "["+strings.TrimPrefix(query.render(), " ")+"]")
	}
	return "query_metrics" + top.render(), true
}

type orderedParams struct {
	keys   []string
	values map[string]string
	lists  map[string][]string
	maps   map[string][]string
}

func (p *orderedParams) touch(k string) {
	if p.values == nil {
		p.values, p.lists, p.maps = map[string]string{}, map[string][]string{}, map[string][]string{}
	}
	for _, have := range p.keys {
		if have == k {
			return
		}
	}
	p.keys = append(p.keys, k)
}

func (p *orderedParams) set(k, v string)      { p.touch(k); p.values[k] = v }
func (p *orderedParams) appendTo(k, v string) { p.touch(k); p.lists[k] = append(p.lists[k], v) }
func (p *orderedParams) addToMap(k, key, v string) {
	p.touch(k)
	p.maps[k] = append(p.maps[k], renderString(key)+": "+v)
}

func (p *orderedParams) render() string {
	if len(p.keys) == 0 {
		return ""
	}
	parts := make([]string, 0, len(p.keys))
	for _, k := range p.keys {
		var v string
		switch {
		case p.lists[k] != nil:
			v = "[" + strings.Join(p.lists[k], ", ") + "]"
		case p.maps[k] != nil:
			v = "{" + strings.Join(p.maps[k], ", ") + "}"
		default:
			v = p.values[k]
		}
		parts = append(parts, renderString(k)+": "+v)
	}
	return " {" + strings.Join(parts, ", ") + "}"
}

var numberRe = regexp.MustCompile(`^-?[0-9]+(\.[0-9]+)?$`)

func renderValue(v string) string {
	if numberRe.MatchString(v) || v == "true" || v == "false" {
		return v
	}
	return renderString(v)
}

func renderString(v string) string { return strconv.Quote(v) }

// tokenize splits a command line the way a shell would for the simple
// commands the knowledge shows, and refuses anything else: pipes, shell
// variables, substitutions, redirections and optional [brackets].
func tokenize(s string) ([]string, bool) {
	var toks []string
	var cur strings.Builder
	inTok := false
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch c {
		case ' ', '\t':
			if inTok {
				toks = append(toks, cur.String())
				cur.Reset()
				inTok = false
			}
		case '"', '\'':
			end := strings.IndexByte(s[i+1:], c)
			if end < 0 {
				return nil, false
			}
			quoted := s[i+1 : i+1+end]
			if c == '"' && strings.ContainsAny(quoted, "$`") {
				return nil, false
			}
			cur.WriteString(quoted)
			inTok = true
			i += end + 1
		case '|', '$', '`', ';', '&', '(', ')', '[', ']', '{', '}', '\\':
			return nil, false
		case '>':
			if !strings.Contains(cur.String(), "<") {
				return nil, false
			}
			cur.WriteByte(c)
			inTok = true
		default:
			cur.WriteByte(c)
			inTok = true
		}
	}
	if inTok {
		toks = append(toks, cur.String())
	}
	return toks, true
}

// translateBlock rewrites a fenced bash block whose every line is a CLI
// command (or a comment) and returns any other block unchanged.
func translateBlock(block []string) []string {
	fence := strings.TrimSpace(block[0])
	if fence != "```bash" && fence != "```sh" && fence != "```" {
		return block
	}
	indent := block[0][:len(block[0])-len(strings.TrimLeft(block[0], " "))]
	var logical []string
	var cur string
	for _, line := range block[1 : len(block)-1] {
		line = strings.TrimRight(line, "\n")
		if strings.HasSuffix(line, "\\") {
			cur += strings.TrimSuffix(line, "\\")
			continue
		}
		logical = append(logical, cur+line)
		cur = ""
	}
	if cur != "" {
		return block
	}
	var out []string
	sawCommand := false
	for _, line := range logical {
		body := strings.TrimSpace(line)
		if body == "" || strings.HasPrefix(body, "#") {
			out = append(out, line+"\n")
			continue
		}
		comment := ""
		if at := strings.Index(body, " #"); at >= 0 {
			body, comment = strings.TrimSpace(body[:at]), "  "+strings.TrimSpace(body[at:])
		}
		if !strings.HasPrefix(body, "traceway ") && !strings.HasPrefix(body, "traceway-write ") {
			return block
		}
		if offline(body) {
			continue
		}
		call, ok := TranslateCommand(body)
		if !ok {
			return block
		}
		sawCommand = true
		out = append(out, indent+call+comment+"\n")
	}
	if !sawCommand {
		return block
	}
	return append(append([]string{indent + "```\n"}, out...), block[len(block)-1])
}

func offline(line string) bool {
	toks, ok := tokenize(line)
	if !ok || len(toks) < 2 {
		return false
	}
	cmd, _ := lookup(toks[1:])
	return cmd != nil && cmd.Offline
}

var (
	sameSpanRe  = regexp.MustCompile("`([a-z_]+)( \\{[^`]*\\})?` / `([a-z_]+)`")
	sameParenRe = regexp.MustCompile("`([a-z_]+)( \\{[^`]*\\})?` \\((?:MCP )?`([a-z_]+)`\\)")
)

// dedupe folds "`tool {...}` / `tool`" and "`tool {...}` (`tool`)", what a
// "command / tool" pair becomes once the command is translated.
func dedupe(line string) string {
	for _, re := range []*regexp.Regexp{sameSpanRe, sameParenRe} {
		line = re.ReplaceAllStringFunc(line, func(m string) string {
			sub := re.FindStringSubmatch(m)
			if sub[1] != sub[3] {
				return m
			}
			return "`" + sub[1] + sub[2] + "`"
		})
	}
	return line
}
