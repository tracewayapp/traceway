// Facts the homepage repeats, kept in one place so every section says the same thing.
// REPLACES is the "replaces" table of ../traceway-marketing/src/tour.mjs and "Why Traceway" in README.md.
// CONTRIBUTORS is a snapshot of the GitHub contributors API (2026-12-31); avatars are in
// public/images/community/<login>.webp. Refresh both when the contributor list grows.

export const CLOUD_REGISTER_URL = "https://cloud.tracewayapp.com/register";

export const REPLACES: { what: string; tools: string[]; href: string }[] = [
  { what: "Exceptions, symbolication, mobile crashes", tools: ["Sentry"], href: "/product/stack-traces" },
  { what: "Logs, traces, metrics, endpoints", tools: ["Datadog", "New Relic", "Dash0"], href: "/product/observability" },
  { what: "Self-hosted, one container", tools: ["ELK Stack", "HyperDX", "VictoriaMetrics", "VictoriaLogs", "VictoriaTraces"], href: "/self-hosted" },
  { what: "Dashboards", tools: ["Grafana Cloud"], href: "/product/dashboards" },
  { what: "RUM, release regressions", tools: ["SpeedCurve"], href: "/product/rum" },
  { what: "Session replay", tools: ["LogRocket", "PostHog"], href: "/product/session-replay" },
  { what: "AI tracing", tools: ["Langfuse"], href: "/product/ai-tracing" },
  { what: "Uptime monitors", tools: ["Pingdom", "Uptime Kuma"], href: "/product/monitors" },
  { what: "Status pages", tools: ["Statuspage"], href: "/product/monitors" },
  { what: "On-call", tools: ["PagerDuty"], href: "/product/on-call" },
  { what: "Incidents & post-mortems", tools: ["incident.io"], href: "/product/monitors" },
  { what: "SLOs", tools: ["Nobl9"], href: "/product/slos" },
  { what: "AI SRE agent, skills, CLI, MCP", tools: ["Resolve AI", "Traversal", "Cleric", "Datadog Bits AI SRE"], href: "/product/agents" },
];

export const ALL_REPLACED_TOOLS = REPLACES.flatMap((r) => r.tools);
export const REPLACED_COUNT = ALL_REPLACED_TOOLS.length; // 24

export const CONTRIBUTORS: { login: string; commits: number }[] = [{"login": "dusanstanojeviccs", "commits": 1086}, {"login": "FrameAutomata", "commits": 54}, {"login": "jstojiljkovic", "commits": 31}, {"login": "pcbeingused33", "commits": 11}, {"login": "dhananjay6561", "commits": 9}, {"login": "vuks19", "commits": 8}, {"login": "kclejeune", "commits": 3}, {"login": "mvanhorn", "commits": 2}, {"login": "The-Kinky-Coder", "commits": 2}, {"login": "ariran5", "commits": 2}, {"login": "al-global-tech", "commits": 2}, {"login": "puri-adityakumar", "commits": 1}, {"login": "ameistad", "commits": 1}, {"login": "deepa-wagent", "commits": 1}, {"login": "FelineStateMachine", "commits": 1}, {"login": "fred-drake", "commits": 1}, {"login": "DaniilPak", "commits": 1}, {"login": "cheikh-sadbouh", "commits": 1}, {"login": "PaiJi", "commits": 1}, {"login": "jperla", "commits": 1}, {"login": "Liriel", "commits": 1}, {"login": "juliasadler", "commits": 1}, {"login": "usernamenenad", "commits": 1}, {"login": "345consulting", "commits": 1}, {"login": "toanalien", "commits": 1}, {"login": "ThomShark", "commits": 1}, {"login": "tatimblin", "commits": 1}, {"login": "Opgeek-1", "commits": 1}, {"login": "yusufkandemir", "commits": 1}, {"login": "abdelrahmanwesamgad", "commits": 1}, {"login": "aiapienthusiast", "commits": 1}, {"login": "baimocn", "commits": 1}, {"login": "daTuzzo", "commits": 1}, {"login": "guglielmo-io", "commits": 1}, {"login": "binyangzhu000-sudo", "commits": 1}, {"login": "robpalumbowow", "commits": 1}, {"login": "sachinkrgarg", "commits": 1}];
