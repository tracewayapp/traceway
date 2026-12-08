// The copy of /product/fleet. Two-tone headings keep their split: `grey` is the start of the
// sentence, `ink` its payoff. The showcase tabs are labelled with these headings and quote the
// first sentence of each section's paragraph, so keep `grey` short enough for a tab (20 characters).

export type Split = { grey: string; ink: string };

export type Img = { src: string; width: number; height: number; alt: string };

export type TermLine = { ln: string; type: "tx" | "mute" | "ok"; prompt?: boolean; text: string };

export type FleetSection = {
  key: "servers" | "kubernetes" | "monitors" | "switcher" | "click-through";
  title: Split;
  body: string;
  bullets: string[];
};

export type FaqEntry = { q: string; a: string };

export const FLEET_HERO = {
  title: { grey: "Ten projects and sixty machines", ink: "fit on one page." } as Split,
  sub: "Per-project dashboards stop working once you have more than a few. The organization overview sits above all of them and shows every server reporting in, every issue, every monitor and every page that still needs a human. Kubernetes nodes group by cluster next to your plain hosts, and one click opens the dashboard of the box that is on fire.",
  primary: { label: "Get Started", href: "https://docs.tracewayapp.com/learn/organization-overview" },
  secondary: { label: "Try Traceway Cloud", href: "https://cloud.tracewayapp.com/register" },
  replaces: "Replaces Datadog · New Relic · Dash0",
};

// Exactly what these two commands print. The manifest creates the namespace itself, so the
// secret goes in after it; the collector pods start as soon as the secret exists.
export const FLEET_TERMINAL = {
  title: "bash · cluster instrumentation",
  lines: [
    { ln: "1", type: "tx", prompt: true, text: "kubectl apply -f traceway-kubernetes.yaml" },
    { ln: "2", type: "mute", text: "namespace/traceway created" },
    { ln: "3", type: "mute", text: "configmap/traceway-settings created" },
    { ln: "4", type: "mute", text: "serviceaccount/traceway-collector created" },
    { ln: "5", type: "mute", text: "clusterrole.rbac.authorization.k8s.io/traceway-collector created" },
    { ln: "6", type: "mute", text: "clusterrolebinding.rbac.authorization.k8s.io/traceway-collector created" },
    { ln: "7", type: "mute", text: "configmap/traceway-node-agent created" },
    { ln: "8", type: "ok", text: "daemonset.apps/traceway-node-agent created" },
    { ln: "9", type: "mute", text: "configmap/traceway-cluster-agent created" },
    { ln: "10", type: "ok", text: "deployment.apps/traceway-cluster-agent created" },
    { ln: "11", type: "tx", prompt: true, text: "kubectl create secret generic traceway-token -n traceway \\" },
    { ln: "12", type: "tx", text: "    --from-literal=token=$TRACEWAY_PROJECT_TOKEN" },
    { ln: "13", type: "mute", text: "secret/traceway-token created" },
  ] as TermLine[],
};

export const FLEET_SECTIONS: FleetSection[] = [
  {
    key: "servers",
    title: { grey: "One table ranks", ink: "every server in every project, worst first." },
    body: "The Servers page shows CPU, memory, disk and network for every machine that reported into the organization in the last 30 minutes, and refreshes itself every minute. Rows sort worst-first, and stale outranks warning on purpose, because a box that stopped talking is a bigger unknown than one running warm. A server shows up when it starts reporting and drops off when it stops, so there is nothing to register and nothing to clean up.",
    bullets: [
      "Critical, warning, stale or healthy from live metrics",
      "One chip per state filters the table",
      "Sidebar badges count down monitors and open pages",
      "Search by host, OS, region, cluster or node",
    ],
  },
  {
    key: "kubernetes",
    title: { grey: "One manifest covers", ink: "a whole Kubernetes cluster." },
    body: "Two OpenTelemetry Collector workloads cover the whole cluster: a DaemonSet reads node health, pod resource usage and container logs, and one small Deployment reads cluster state and Kubernetes events. Every node becomes its own server row, grouped under your cluster name. Plain hosts sit in the same table, so a half-migrated fleet still reads as one fleet.",
    bullets: [
      "CPU, memory, disk and network per node",
      "Pod metrics, container logs and cluster events",
      "Group widgets by namespace, node or deployment",
      "Optional gateway holds the only token copy",
    ],
  },
  {
    key: "monitors",
    title: { grey: "Uptime and incidents", ink: "from every project share one page." },
    body: "The Monitors page lists every monitor in the organization with its project, status, 30-day uptime and average latency, above the incident history of all its monitors and status pages. The Issues page does the same for exceptions and labels every issue of the last 24 hours, or of any range you pick, with the project that owns it. You triage the whole organization first and open a project second.",
    bullets: [
      "Uptime, latency and last run per monitor",
      "Ongoing incidents marked in three months of history",
      "Issues from every project in one list",
      "Missed probes never count as uptime",
    ],
  },
  {
    key: "switcher",
    title: { grey: "One switcher lists", ink: "every organization you belong to and its projects." },
    body: "Projects keep telemetry apart, and the organization above them owns members and roles, dashboards, teams, on-call rotations, escalation policies and status pages. If you belong to several organizations, each one keeps its own overview, which makes an organization the right shape for an agency's clients or a company's independent units.",
    bullets: [
      "Organizations as headings, projects nested underneath",
      "Read-only members can open it too",
      "Projects page shows your effective access",
      "Opens at sign-in for multi-project organizations",
    ],
  },
  {
    key: "click-through",
    title: { grey: "Every row opens", ink: "the exact view in the project it came from." },
    body: "Selecting a server opens its project's dashboards filtered to that one machine over the last 30 minutes, on the server dashboard when the project has it installed. The filter is a URL parameter, so you can share the link and it holds through every time-range change you make while digging. Issue and on-call page rows work the same way and open the issue or the page in the project it belongs to.",
    bullets: [
      "Picker lists servers seen in the range",
      "Stacks on widget filters without saving",
      "Page rows open the page that fired",
      "Issue rows open the issue in its project",
    ],
  },
];

export const FLEET_COBALT = {
  title: "Stop paying per host this month.",
  description:
    "Bring your clusters and servers to a 30-minute call and we will show you the overview on your own fleet.",
  docsHref: "https://docs.tracewayapp.com/client/otel/kubernetes",
};

export const FLEET_FAQ: { title: string; items: FaqEntry[] } = {
  title: "Questions about fleets and clusters",
  items: [
    {
      q: "What counts as an instance?",
      a: "Any machine that reports server metrics under its own service.name, which Traceway stores as the server_name tag. That can be a VM running the OTel Agent, a bare-metal box or a Kubernetes node. Instances are discovered from the metrics themselves, so there is nothing to register and nothing to delete when a machine goes away.",
    },
    {
      q: "How do I add a VM or bare-metal server?",
      a: "Run the Traceway OTel Agent installer on it with your project token: one curl command on Linux and macOS, or a PowerShell script on Windows. The agent runs as a system service, scrapes CPU, memory, disk, filesystem and network every 60 seconds, and the server appears within about a minute. It reports under the machine's hostname unless you set TRACEWAY_SERVICE_NAME, so give every host a distinct name.",
    },
    {
      q: "Can I use an OpenTelemetry Collector I already run?",
      a: "Yes. Any collector with the hostmetrics receiver works when it exports OTLP/HTTP to your instance's /api/otel endpoint with the project token and gives every machine its own service.name. Turn on system.cpu.utilization, system.memory.utilization and system.filesystem.utilization as well, because the receiver leaves all three off by default. The Traceway OTel Agent and the Kubernetes manifests already do this for you.",
    },
    {
      q: "Are pods instances?",
      a: "No, nodes are. A pod moves, restarts and gets a new name on every rollout, so a list of pods as instances would be noise. The node agent names each instance after its node, and pod identity stays on the metrics as k8s.pod.name, k8s.namespace.name and k8s.deployment.name for dashboards to group by. Applications keep their own service.name, so an API stays one service in Endpoints and Issues whichever node it lands on.",
    },
    {
      q: "Can one organization hold several clusters?",
      a: "Yes, and several clusters can even share one project. Each cluster reports its own k8s.cluster.name, and the Servers page groups by it. Machines without a cluster name collect under Not in a Kubernetes cluster, so a migration in progress still reads as one fleet instead of two tools.",
    },
    {
      q: "Do I need the OTel Agent as well as the Kubernetes collectors?",
      a: "Not on the same machine. The agent is a host service for VMs and bare metal, and the DaemonSet covers the nodes of a cluster with the same host metrics plus pod metrics, container logs and cluster state. Most fleets run both, each on its own machines.",
    },
    {
      q: "Can I install the Kubernetes collectors with Helm?",
      a: "Yes. If you already run the upstream open-telemetry/opentelemetry-collector chart, the values files in examples/kubernetes/helm install the same node agent and cluster agent as two releases. They expect the same traceway-token Secret and traceway-settings ConfigMap as the plain manifest, and they turn on the utilization metrics that the chart's hostMetrics preset leaves disabled.",
    },
    {
      q: "Why does a server show no CPU, memory or disk?",
      a: "Usually because the utilization metrics are switched off. The Servers page reads system.cpu.utilization, system.memory.utilization and system.filesystem.utilization, and the OpenTelemetry hostmetrics receiver disables all three by default, so a hand-written collector config has to enable each one. If a whole cluster shows up as a single row instead of one per node, its service.name is not set per node.",
    },
    {
      q: "How current is it?",
      a: "The Servers table covers the last 30 minutes, refreshes itself every minute and has a Refresh button. A server turns stale after three minutes of silence. A refresh that fails keeps the last good snapshot on screen with a warning, and a project that cannot be read never takes the others down with it.",
    },
    {
      q: "Can I get paged when a server runs out of memory or disk?",
      a: "Yes. A Metric Threshold rule on system.memory.utilization or system.filesystem.utilization, with the max aggregation and Group By Tags set to server_name, checks every server on its own and names the one that crossed the line. Send the rule to an escalation policy and it pages whoever is on call. On a cluster, a rule on k8s.container.restarts catches a crash-looping deployment as well.",
    },
    {
      q: "Does the overview leak data across teams?",
      a: "No. It only shows the organization's own projects, which every member of that organization can already open, so read-only members can open it without gaining anything. Per-project role overrides still decide who can change what, and the Projects page lists your effective access on each project. Nothing is shared between separate organizations.",
    },
    {
      q: "How long are server metrics kept?",
      a: "With ClickHouse storage, raw points are kept for 7 days, one-minute rollups for 30 days, one-hour rollups for a year and daily rollups with no expiry, and charts over long ranges read the rollups. The single-container SQLite and DuckDB builds keep telemetry for 30 days by default, which SQLITE_RETENTION_DAYS or DUCKDB_RETENTION_DAYS changes. The Servers page itself always shows the last 30 minutes.",
    },
    {
      q: "Is this a paid feature?",
      a: "No. The organization overview and the Kubernetes manifests are part of self-hosted Traceway, which is open source, and of every Traceway Cloud plan, the free one included. Plans differ in how much data you can send and how many projects, members and monitors you get, and every plan has the same views.",
    },
    {
      q: "Does Traceway charge per host or per seat?",
      a: "No. Traceway Cloud plans are sized by exceptions and gigabytes ingested, so a server costs only the data it sends and there is no fee per teammate. Starter is free with 10,000 exceptions and 1 GB a month, and Premium is $24.99 a month with 1 million exceptions, 150 GB and optional overage at $0.25 per GB. Self-hosting has no license cost at all.",
    },
  ],
};

export function fleetSection(key: FleetSection["key"]): FleetSection {
  const s = FLEET_SECTIONS.find((x) => x.key === key);
  if (!s) throw new Error(`Unknown fleet section ${key}`);
  return s;
}

/** The first sentence of a section's paragraph (the showcase quotes it under each capture). */
export function firstSentence(text: string): string {
  const end = text.indexOf(". ");
  return end === -1 ? text : text.slice(0, end + 1);
}
