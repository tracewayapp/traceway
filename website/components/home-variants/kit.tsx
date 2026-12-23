// Shared facts and frames for the homepage variants. Every fact here has a source:
// REPLACES = the "replaces" table in ../traceway-marketing/src/tour.mjs and "Why Traceway" in README.md.
// CLOUD = website/components/pricing-plans.tsx and ../traceway-marketing/content/pricing.json.
// PRODUCTS = the 33 products of the sales tour (README "What's in the box" plus Visitor Paths).
import Image from "next/image";
import type { Metadata } from "next";

export const variantMetadata = (n: string): Metadata => ({
  title: `Home variant ${n} · Traceway`,
  robots: { index: false, follow: false },
});

export const REPLACES: { what: string; tools: string[]; href: string }[] = [
  {
    what: "Exceptions, symbolication, mobile crashes",
    tools: ["Sentry"],
    href: "/product/stack-traces",
  },
  {
    what: "Logs, traces, metrics, endpoints",
    tools: ["Datadog", "New Relic", "Dash0"],
    href: "/product/observability",
  },
  {
    what: "Self-hosted, one container",
    tools: [
      "ELK Stack",
      "HyperDX",
      "VictoriaMetrics",
      "VictoriaLogs",
      "VictoriaTraces",
    ],
    href: "https://docs.tracewayapp.com/server",
  },
  { what: "Dashboards", tools: ["Grafana Cloud"], href: "/product/dashboards" },
  {
    what: "RUM, release regressions",
    tools: ["SpeedCurve"],
    href: "/product/rum",
  },
  {
    what: "Session replay",
    tools: ["LogRocket", "PostHog"],
    href: "/product/rum",
  },
  { what: "AI tracing", tools: ["Langfuse"], href: "/product/ai-tracing" },
  {
    what: "Uptime monitors",
    tools: ["Pingdom", "Uptime Kuma"],
    href: "/product/monitors",
  },
  { what: "Status pages", tools: ["Statuspage"], href: "/product/monitors" },
  { what: "On-call", tools: ["PagerDuty"], href: "/product/on-call" },
  {
    what: "Incidents & post-mortems",
    tools: ["incident.io"],
    href: "/product/monitors",
  },
  { what: "SLOs", tools: ["Nobl9"], href: "/product/slos" },
  {
    what: "AI SRE agent, skills, CLI, MCP",
    tools: ["Resolve AI", "Traversal", "Cleric", "Datadog Bits AI SRE"],
    href: "/product/agents",
  },
];

export const ALL_REPLACED_TOOLS = REPLACES.flatMap((r) => r.tools);
export const REPLACED_COUNT = ALL_REPLACED_TOOLS.length; // 24

export const PRODUCTS = [
  "Logs",
  "Traces",
  "Span explorer",
  "Endpoints",
  "Metrics",
  "Dashboards",
  "Exceptions",
  "Symbolication",
  "Mobile crashes",
  "Profiling",
  "RUM",
  "Release regressions",
  "Session replay",
  "Visitor Paths",
  "Remote SDK config",
  "AI tracing",
  "AI conversations",
  "AI outlier finder",
  "AI anomaly alerts",
  "Background jobs",
  "Uptime monitors",
  "Status pages",
  "Incidents & post-mortems",
  "Alerts",
  "On-call",
  "SLOs",
  "Fleet overview",
  "Kubernetes",
  "Agent skills, CLI, MCP",
  "Auto-fix",
  "AI SRE agent",
  "SSO",
  "Self-hosting",
]; // 33

export const CLOUD = {
  free: {
    price: "Free",
    exceptions: "10k exceptions / mo",
    ingest: "1 GB data ingest / mo",
  },
  premium: {
    price: "$24.99",
    per: "/ month",
    exceptions: "1M exceptions / mo",
    ingest: "150 GB data ingest / mo",
    overage: "$0.25 / GB over",
  },
  register: "https://cloud.tracewayapp.com/register",
};

export const DOCKER_RUN = [
  "docker run -d --name traceway \\",
  "  -p 80:80 \\",
  "  -v traceway-data:/data \\",
  '  -e JWT_SECRET="$(openssl rand -hex 32)" \\',
  "  ghcr.io/tracewayapp/traceway:duckdb",
];

export const OTEL_ENV = [
  "OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf",
  "OTEL_EXPORTER_OTLP_ENDPOINT=https://cloud.tracewayapp.com/api/otel",
  'OTEL_EXPORTER_OTLP_HEADERS="Authorization=Bearer <project_token>"',
];

/** A light screenshot inside the white band. */
export function Shot({
  src,
  alt,
  width,
  height,
  className = "",
}: {
  src: string;
  alt: string;
  width: number;
  height: number;
  className?: string;
}) {
  return (
    <div
      className={`rounded-[12px] overflow-hidden bg-white ${className}`}
      style={{
        border: "1px solid var(--hair)",
        boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
      }}
    >
      <Image
        src={src}
        alt={alt}
        width={width}
        height={height}
        sizes="(min-width: 1280px) 1024px, 100vw"
        className="w-full h-auto block"
      />
    </div>
  );
}

/** A screenshot on the black hero (dark or light capture). */
export function HeroShot({
  src,
  alt,
  width,
  height,
  priority = false,
  className = "",
}: {
  src: string;
  alt: string;
  width: number;
  height: number;
  priority?: boolean;
  className?: string;
}) {
  return (
    <Image
      src={src}
      alt={alt}
      width={width}
      height={height}
      sizes="(min-width: 1024px) 58vw, 100vw"
      priority={priority}
      className={`w-full h-auto rounded-[12px] ${className}`}
      style={{
        border: "1px solid var(--hair-2)",
        boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)",
      }}
    />
  );
}

/** The mono "Replaces ..." line that sits under hero buttons. */
export function ReplacesLine({
  tools,
  className = "",
}: {
  tools: string[];
  className?: string;
}) {
  return (
    <p className={`font-mono text-[13px] text-fg-3 ${className}`}>
      Replaces {tools.join(" · ")}
    </p>
  );
}
