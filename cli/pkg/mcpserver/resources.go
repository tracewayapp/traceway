package mcpserver

import (
	"context"
	"slices"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/tracewayapp/traceway/cli/v2/pkg/mcpserver/knowledge"
)

// knowledgeResources maps each embedded chunk to its resource URI and a
// description that tells the model when to read it. The chunks are served in
// the MCP flavor (knowledge.Render), which names tools instead of commands.
var knowledgeResources = []struct {
	uri, file, name, description string
}{
	{
		uri: "traceway://knowledge/debug-flow", file: "debug-flow.md", name: "Debug flow",
		description: "The issue-debugging playbook: resolve a reference to a hash, why to fix the LAST occurrence rather than the group, triage, correlating by trace id, and reporting. Read before debugging an issue to root cause.",
	},
	{
		uri: "traceway://knowledge/performance", file: "performance.md", name: "Performance reference",
		description: "The authoritative performance investigation reference: the loop, reading the latency shape, marked-slow endpoint accounting, onset pinpointing, and the bottleneck checklist mapping waterfall shapes to causes. Read before any latency investigation.",
	},
	{
		uri: "traceway://knowledge/performance-flow", file: "performance-flow.md", name: "Performance flow summary",
		description: "The condensed 8-step performance loop. The full methodology and checklist live in traceway://knowledge/performance.",
	},
	{
		uri: "traceway://knowledge/url-resolution", file: "url-resolution.md", name: "Dashboard URL resolution",
		description: "How to resolve a pasted Traceway dashboard URL to the right lookup, including the ?t=, preset, from, and to query params. Read when the user pastes an instance URL.",
	},
	{
		uri: "traceway://knowledge/timestamps", file: "timestamps.md", name: "By-id lookup timestamps",
		description: "Why the by-id detail lookups require a timestamp (partition pruning), the lookup windows, and how to recover or estimate the timestamp when it is not handed to you.",
	},
	{
		uri: "traceway://knowledge/notifications", file: "notifications.md", name: "Notification resolution",
		description: "How to resolve a Traceway alert notification: exception notifications (Hash, Exception ID, Occurred at) versus performance notifications by ruleType. Read when the user pastes an alert.",
	},
	{
		uri: "traceway://knowledge/ground-rules", file: "ground-rules.md", name: "Ground rules",
		description: "Read/write posture, time-window discipline, and output conventions for operating a Traceway instance.",
	},
	{
		uri: "traceway://knowledge/query-recipes", file: "query-recipes.md", name: "Query recipes",
		description: "Ready-made triage queries: what is broken right now, what broke since a deploy, worst endpoint by latency, errors for one service.",
	},
	{
		uri: "traceway://knowledge/learn", file: "learn/overview.md", name: "Learn Traceway: overview",
		description: "How Traceway is organized (organizations, projects, roles, time windows), a map of every dashboard page, and which learn/* resource covers each part. Read when the user asks how Traceway works, where something is, or what a term means.",
	},
	{
		uri: "traceway://knowledge/learn/issues", file: "learn/issues.md", name: "Learn: issues and exceptions",
		description: "How exceptions are grouped into issues, what the issue and occurrence pages show, search, archiving and regressions.",
	},
	{
		uri: "traceway://knowledge/learn/endpoints-and-tasks", file: "learn/endpoints-and-tasks.md", name: "Learn: endpoints and tasks",
		description: "Endpoint and task analytics: percentiles, impact score, Apdex, slow-endpoint marks, request and task detail pages.",
	},
	{
		uri: "traceway://knowledge/learn/traces-and-logs", file: "learn/traces-and-logs.md", name: "Learn: spans, traces and logs",
		description: "The span explorer, whole-trace waterfalls across projects, the distributed trace card, and log search with severities and trace correlation.",
	},
	{
		uri: "traceway://knowledge/learn/metrics-and-dashboards", file: "learn/metrics-and-dashboards.md", name: "Learn: metrics and dashboards",
		description: "Metric types and aggregations (including rate), dashboards, widgets, templates, import and export, starring onto the home page.",
	},
	{
		uri: "traceway://knowledge/learn/sessions-and-ai", file: "learn/sessions-and-ai.md", name: "Learn: sessions, AI traces and profiles",
		description: "Browser and mobile sessions with replay, AI traces, conversations and users with flagged content, and continuous profiles.",
	},
	{
		uri: "traceway://knowledge/learn/monitors", file: "learn/monitors.md", name: "Learn: monitors, status pages and post-mortems",
		description: "Uptime monitors (http, tcp, browser), runs, incidents, public status pages with timeline updates, and post-mortem documents.",
	},
	{
		uri: "traceway://knowledge/learn/alerts", file: "learn/alerts.md", name: "Learn: alerts",
		description: "Every alert rule type and its settings, cooldowns, snoozing, channels and notification history.",
	},
	{
		uri: "traceway://knowledge/learn/on-call", file: "learn/on-call.md", name: "Learn: on-call",
		description: "Teams, schedules (layers, rotations, restrictions, overrides), escalation policies, pages and their lifecycle, contact methods and personal notification rules.",
	},
	{
		uri: "traceway://knowledge/learn/rum", file: "learn/rum.md", name: "Learn: Real User Monitoring",
		description: "Browser metrics, Web Vitals, release comparisons, frontend SLOs, sessions, sampling and agent capability limits.",
	},
	{
		uri: "traceway://knowledge/learn/data-collection", file: "learn/data-collection.md", name: "Learn: remote SDK config (Data Collection)",
		description: "Remote SDK config for browser, Flutter, Android, iOS and React Native projects on the 2.x SDKs: stream, buffer and off per signal, the defaults, ordered rules with targeting and rollout, init() and plan ceilings, triggers, recording trigger steps (CSS selectors and URL paths in a browser, widget selectors and route names in Flutter, view selectors and screen paths on Android and iOS), captures and their status, preview, and how to verify on a device.",
	},
	{
		uri: "traceway://knowledge/learn/organization", file: "learn/organization.md", name: "Learn: organization, access and settings",
		description: "Organization views, projects and connection, roles and per-project overrides, account, personal access tokens, settings and agent access.",
	},
	{
		uri: "traceway://knowledge/dashboard-embedding", file: "dashboard-embedding.md", name: "Embed dashboards in another application",
		description: "How a host application shows a Traceway dashboard to its own users: the embed-token request, the backend endpoint and iframe to add to the user's code, per-customer tag filters, renewal, limits and verification. Read when the user wants to embed or share a dashboard. Issuing a link needs a personal access token (read is enough) whose owner can write to the project.",
	},
	{
		uri: "traceway://knowledge/tool-map", file: "tool-map.md", name: "CLI to MCP tool map",
		description: "The 1:1 mapping between traceway CLI commands and this server's MCP tools, plus the few deliberate differences. Only needed to translate CLI commands a user pastes; the other resources already name the tools.",
	},
}

var writeResources = []struct {
	uri, file, name, description string
}{
	{uri: "traceway://knowledge/write-setup", file: "write-setup.md", name: "Write setup", description: "CLI/MCP authentication, project context, permissions and confirmation."},
	{uri: "traceway://knowledge/alert-configuration", file: "alert-configuration.md", name: "Configure alerting", description: "Channels, alert rule types, notification history and routing to escalation policies."},
	{uri: "traceway://knowledge/monitor-configuration", file: "monitor-configuration.md", name: "Configure monitors", description: "Configure HTTP and TCP monitors and manage existing browser monitors."},
	{uri: "traceway://knowledge/slo-configuration", file: "slo-configuration.md", name: "Configure SLOs", description: "SLO documents per indicator kind, preview, update and delete semantics, and the burn-rate rules that read an SLO."},
	{uri: "traceway://knowledge/oncall-configuration", file: "oncall-configuration.md", name: "Configure on-call", description: "Teams, membership, schedules, rotations, overrides and escalation policy definitions."},
	{uri: "traceway://knowledge/personal-notifications", file: "personal-notifications.md", name: "Personal notification delivery", description: "Own contact methods, SMS verification and high/low urgency notification chains."},
	{uri: "traceway://knowledge/incident-actions", file: "incident-actions.md", name: "Incident actions", description: "Issue archiving, page acknowledgment/resolution, monitor runs, post-mortems and slow endpoints."},
	{uri: "traceway://knowledge/sdk-configuration", file: "sdk-configuration.md", name: "SDK configuration", description: "Browser, Flutter, iOS, Android and React Native collection rules, targeting, sampling, replay, configuration preview, and how to write recording trigger steps: CSS selectors and URL paths in a browser, widget selectors and route names in Flutter, view selectors and screen paths in iOS and Android."},

	{
		uri: "traceway://knowledge/dashboard-building", file: "dashboard-building.md", name: "Build dashboards from code",
		description: "Metric discovery, chart selection, JSON authoring and verification for instrumented codebases. Includes CLI commands and MCP tool arguments.",
	},
	{
		uri: "traceway://knowledge/operations", file: "operations.md", name: "Operating with write access",
		description: "The three opt-in levels for agent writes, what each write tool changes, the rules for every write, and playbooks for pages, flapping alerts, confirming fixes, post-mortems and slow endpoints. Read before your first write.",
	},
}

// sreResource is the AI SRE guide, served only by a Traceway Cloud server, which
// alone has the AI SRE tools. The published skills leave AI SRE out: they are
// the same for every install, self-hosted included.
var sreResource = struct{ uri, file, name, description string }{
	uri: "traceway://knowledge/ai-sre", file: "ai-sre.md", name: "AI SRE (Traceway Cloud)",
	description: "Traceway Cloud's AI SRE agent: its status and reports, investigating an issue, turning it on or off, and the monthly maximum.",
}

func addResources(srv *mcp.Server, allowWrite, cloud bool) {
	resources := knowledgeResources
	if allowWrite {
		resources = append(slices.Clone(knowledgeResources), writeResources...)
	}
	if cloud {
		resources = append(slices.Clone(resources), sreResource)
	}
	for _, r := range resources {
		text := knowledge.Render(r.file, knowledge.MCP)
		uri := r.uri
		srv.AddResource(&mcp.Resource{
			URI:         uri,
			Name:        r.name,
			Description: r.description,
			MIMEType:    "text/markdown",
			Size:        int64(len(text)),
		}, func(_ context.Context, _ *mcp.ReadResourceRequest) (*mcp.ReadResourceResult, error) {
			return &mcp.ReadResourceResult{
				Contents: []*mcp.ResourceContents{{URI: uri, MIMEType: "text/markdown", Text: text}},
			}, nil
		})
	}
}
