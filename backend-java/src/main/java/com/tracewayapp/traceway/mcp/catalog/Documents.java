package com.tracewayapp.traceway.mcp.catalog;

import com.tracewayapp.traceway.mcp.text.Knowledge;

import java.util.List;

/** The knowledge chunks served as resources, with the description that tells a model when to read each. */
final class Documents {
    static final List<Resource> READ = List.of(
            document("debug-flow.md", "Debug flow", """
                    The issue-debugging playbook: resolve a reference to a hash, why to fix the LAST occurrence \
                    rather than the group, triage, correlating by trace id, and reporting. Read before debugging \
                    an issue to root cause."""),
            document("performance.md", "Performance reference", """
                    The authoritative performance investigation reference: the loop, reading the latency shape, \
                    marked-slow endpoint accounting, onset pinpointing, and the bottleneck checklist mapping \
                    waterfall shapes to causes. Read before any latency investigation."""),
            document("performance-flow.md", "Performance flow summary", """
                    The condensed 8-step performance loop. The full methodology and checklist live in \
                    traceway://knowledge/performance."""),
            document("url-resolution.md", "Dashboard URL resolution", """
                    How to resolve a pasted Traceway dashboard URL to the right lookup, including the ?t=, \
                    preset, from, and to query params. Read when the user pastes an instance URL."""),
            document("timestamps.md", "By-id lookup timestamps", """
                    Why the by-id detail lookups require a timestamp (partition pruning), the lookup windows, \
                    and how to recover or estimate the timestamp when it is not handed to you."""),
            document("notifications.md", "Notification resolution", """
                    How to resolve a Traceway alert notification: exception notifications (Hash, Exception ID, \
                    Occurred at) versus performance notifications by ruleType. Read when the user pastes an \
                    alert."""),
            document("ground-rules.md", "Ground rules", """
                    Read/write posture, time-window discipline, and output conventions for operating a Traceway \
                    instance."""),
            document("query-recipes.md", "Query recipes", """
                    Ready-made triage queries: what is broken right now, what broke since a deploy, worst \
                    endpoint by latency, errors for one service."""),
            document("learn/overview.md", "Learn Traceway: overview", """
                    How Traceway is organized (organizations, projects, roles, time windows), a map of every \
                    dashboard page, and which learn/* resource covers each part. Read when the user asks how \
                    Traceway works, where something is, or what a term means."""),
            document("learn/issues.md", "Learn: issues and exceptions", """
                    How exceptions are grouped into issues, what the issue and occurrence pages show, search, \
                    archiving and regressions."""),
            document("learn/endpoints-and-tasks.md", "Learn: endpoints and tasks", """
                    Endpoint and task analytics: percentiles, impact score, Apdex, slow-endpoint marks, request \
                    and task detail pages."""),
            document("learn/traces-and-logs.md", "Learn: spans, traces and logs", """
                    The span explorer, whole-trace waterfalls across projects, the distributed trace card, and \
                    log search with severities and trace correlation."""),
            document("learn/metrics-and-dashboards.md", "Learn: metrics and dashboards", """
                    Metric types and aggregations (including rate), dashboards, widgets, templates, import and \
                    export, starring onto the home page."""),
            document("learn/sessions-and-ai.md", "Learn: sessions, AI traces and profiles", """
                    Browser and mobile sessions with replay, AI traces, conversations and users with flagged \
                    content, and continuous profiles."""),
            document("learn/monitors.md", "Learn: monitors, status pages and post-mortems", """
                    Uptime monitors (http, tcp, browser), runs, incidents, public status pages with timeline \
                    updates, and post-mortem documents."""),
            document("learn/alerts.md", "Learn: alerts", "Every alert rule type and its settings, cooldowns, snoozing, channels and notification history."),
            document("learn/on-call.md", "Learn: on-call", """
                    Teams, schedules (layers, rotations, restrictions, overrides), escalation policies, pages \
                    and their lifecycle, contact methods and personal notification rules."""),
            document("learn/rum.md", "Learn: Real User Monitoring", """
                    Browser metrics, Web Vitals, release comparisons, frontend SLOs, sessions, sampling and \
                    agent capability limits."""),
            document("learn/data-collection.md", "Learn: remote SDK config (Data Collection)", """
                    Remote SDK config for browser, Flutter, Android, iOS and React Native projects on the 2.x \
                    SDKs: stream, buffer and off per signal, the defaults, ordered rules with targeting and \
                    rollout, init() and plan ceilings, triggers, recording trigger steps (CSS selectors and URL \
                    paths in a browser, widget selectors and route names in Flutter, view selectors and screen \
                    paths on Android and iOS), captures and their status, preview, and how to verify on a \
                    device."""),
            document("learn/organization.md", "Learn: organization, access and settings", """
                    Organization views, projects and connection, roles and per-project overrides, account, \
                    personal access tokens, settings and agent access."""),
            document("dashboard-embedding.md", "Embed dashboards in another application", """
                    How a host application shows a Traceway dashboard to its own users: the embed-token request, \
                    the backend endpoint and iframe to add to the user's code, per-customer tag filters, \
                    renewal, limits and verification. Read when the user wants to embed or share a dashboard. \
                    Issuing a link needs a personal access token (read is enough) whose owner can write to the \
                    project."""),
            document("tool-map.md", "CLI to MCP tool map", """
                    The 1:1 mapping between traceway CLI commands and this server's MCP tools, plus the few \
                    deliberate differences. Only needed to translate CLI commands a user pastes; the other \
                    resources already name the tools."""));

    static final List<Resource> WRITE = List.of(
            document("write-setup.md", "Write setup", "CLI/MCP authentication, project context, permissions and confirmation."),
            document("alert-configuration.md", "Configure alerting", "Channels, alert rule types, notification history and routing to escalation policies."),
            document("monitor-configuration.md", "Configure monitors", "Configure HTTP and TCP monitors and manage existing browser monitors."),
            document("slo-configuration.md", "Configure SLOs", """
                    SLO documents per indicator kind, preview, update and delete semantics, and the burn-rate \
                    rules that read an SLO."""),
            document("oncall-configuration.md", "Configure on-call", "Teams, membership, schedules, rotations, overrides and escalation policy definitions."),
            document("personal-notifications.md", "Personal notification delivery", "Own contact methods, SMS verification and high/low urgency notification chains."),
            document("incident-actions.md", "Incident actions", "Issue archiving, page acknowledgment/resolution, monitor runs, post-mortems and slow endpoints."),
            document("sdk-configuration.md", "SDK configuration", """
                    Browser, Flutter, iOS, Android and React Native collection rules, targeting, sampling, \
                    replay, configuration preview, and how to write recording trigger steps: CSS selectors and \
                    URL paths in a browser, widget selectors and route names in Flutter, view selectors and \
                    screen paths in iOS and Android."""),
            document("dashboard-building.md", "Build dashboards from code", """
                    Metric discovery, chart selection, JSON authoring and verification for instrumented \
                    codebases. Includes CLI commands and MCP tool arguments."""),
            document("operations.md", "Operating with write access", """
                    The three opt-in levels for agent writes, what each write tool changes, the rules for every \
                    write, and playbooks for pages, flapping alerts, confirming fixes, post-mortems and slow \
                    endpoints. Read before your first write."""));

    /** AI SRE runs only on Traceway Cloud; the published skills, the same for every install, leave it out. */
    static final Resource AI_SRE =
            document("ai-sre.md", "AI SRE (Traceway Cloud)", """
                    Traceway Cloud's AI SRE agent: its status and reports, investigating an issue, turning it on \
                    or off, and the monthly maximum.""");

    private Documents() {}

    private static Resource document(String chunk, String name, String description) {
        return Resource.markdown(Knowledge.resourceUri(chunk), name, description, Knowledge.chunk(chunk));
    }
}
