import Link from "next/link";
import type { Metadata } from "next";
import { ArrowRight, Check } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { TopShade } from "@/components/band-decor";
import { CobaltCall } from "@/components/cobalt-call";
import { CopyCommand } from "@/components/copy-command";
import { FaqList } from "@/components/faq-list";
import { RelatedReading } from "@/components/related-reading";
import { SectionHead } from "@/components/section-head";
import { GITHUB_URL } from "@/lib/links";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const SITE_URL = "https://tracewayapp.com";
const TITLE = "Self-Hosted OpenTelemetry Observability in One Container · Traceway";
const DESCRIPTION =
  "Self-host MIT-licensed logs, traces, metrics, error tracking, session replay, AI tracing, status pages, and on-call in one Docker container with DuckDB or scale to ClickHouse.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: `${SITE_URL}/self-hosted` },
  openGraph: {
    ...SITE_OPEN_GRAPH,
    url: `${SITE_URL}/self-hosted`,
    title: TITLE,
    description: DESCRIPTION,
  },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

const DOCKER_RUN = `docker run -d --name traceway \\
  --restart unless-stopped \\
  -p 80:80 \\
  -v traceway-data:/data \\
  -e JWT_SECRET="$(openssl rand -hex 32)" \\
  ghcr.io/tracewayapp/traceway:duckdb`;

const OTEL_ENV = `OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost/api/otel
OTEL_EXPORTER_OTLP_HEADERS="Authorization=Bearer <project_token>"`;

const STORAGE_TIERS = [
  {
    name: "Single container (DuckDB + SQLite)",
    when: "Startups, side projects, staging, and teams on one VPS",
    footprint: "One container, ~30 MB idle RAM, Cosign-signed image",
    detail:
      "DuckDB stores spans, logs, and metrics in columnar files while SQLite holds accounts and settings. No external databases or Collector required.",
  },
  {
    name: "Embedded Go mode (SQLite)",
    when: "Local dev, internal tools, and single-binary Go apps",
    footprint: "Zero Docker containers, imports tracewaybackend.Run(...)",
    detail:
      "Run the full Traceway dashboard and OTLP receiver right inside your Go process with one package import.",
  },
  {
    name: "Production cluster (ClickHouse + PostgreSQL)",
    when: "High-ingest teams, multi-service fleets, long retention",
    footprint: "Docker Compose or Helm chart on Kubernetes",
    detail:
      "Keep the exact same UI, OTLP endpoints, PromQL/LogQL APIs, and SDKs while moving telemetry storage to ClickHouse.",
  },
];

const MIT_INCLUDED = [
  "Logs, traces, metrics, span explorer, and endpoint impact ranking",
  "Error grouping and JS, Flutter, iOS dSYM, and Android R8 symbolication",
  "Web, Flutter, iOS, and Android session replay with remote trigger rules",
  "OpenTelemetry GenAI and OpenInference LLM tracing with cost alerts",
  "HTTP, TCP, and Playwright monitors, public status pages, and post-mortems",
  "Rotating on-call schedules, escalations, SMS paging, and rolling SLOs",
  "Google, GitHub, and any OIDC SSO provider with zero seat limits",
  "MCP server, CLI, agent skills, and audited agent write access",
];

const FAQ = [
  {
    q: "Is anything held back from self-hosted Traceway compared to Traceway Cloud?",
    a: "No. Traceway is 100% MIT licensed. There is no BSL license, no open-core paywall, and no paid enterprise tier holding back SSO, RBAC, session replay, on-call, or AI tracing.",
  },
  {
    q: "Do I need ClickHouse or an OpenTelemetry Collector on day one?",
    a: "No. The Docker command above runs DuckDB for telemetry and SQLite for accounts and settings. Send OTLP/HTTP directly from your OpenTelemetry SDK. You can move to ClickHouse and PostgreSQL as traffic grows.",
  },
  {
    q: "How does Traceway compare to self-hosting Sentry or the Grafana LGTM stack?",
    a: "Traceway combines error tracking, logs, traces, metrics and on-call in one container. The quick start stores your data in a Docker volume, so you can run it without setting up a separate message queue or database server.",
  },
  {
    q: "Can I preconfigure organizations, users, and project tokens from infrastructure as code?",
    a: "Yes. Point BOOTSTRAP_FILE at a configuration file on first start to provision organizations, users, and projects with operator-chosen tokens automatically.",
  },
  {
    q: "What if we outgrow self-hosting and want managed infrastructure later?",
    a: "You can switch to Traceway Cloud or book a dedicated deployment in your own AWS or GCP account.",
  },
];

export default function SelfHostedPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative isolate">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="mx-auto max-w-3xl text-center">
            <h1>
              Self-hosted observability <em>in one Docker container.</em>
            </h1>
            <p className="hero-sub mx-auto text-pretty">
              MIT licensed, all of it. Run logs, traces, metrics, errors, session replay, AI tracing, status pages, and on-call on your own box in 90 seconds, with SSO included.
            </p>
            <div className="hero-cta-row justify-center">
              <Link
                href="https://docs.tracewayapp.com/server"
                className="btn btn-accent"
              >
                Read Self-Hosting Docs <ArrowRight className="h-4 w-4" />
              </Link>
              <Link href={GITHUB_URL} target="_blank" rel="noopener noreferrer" className="btn btn-ghost">
                Inspect MIT Repo on GitHub
              </Link>
            </div>
          </div>

          <div className="mx-auto mt-12 grid max-w-5xl grid-cols-1 gap-5 lg:grid-cols-[minmax(0,3fr)_minmax(0,4fr)]">
            <div
              className="flex flex-col rounded-[14px] px-3 py-5 sm:px-5"
              style={{ background: "var(--ink-1)", border: "1px solid var(--hair-2)" }}
            >
              <p className="font-mono text-[11.5px] uppercase tracking-[0.08em] text-fg-3">
                1. Start Traceway (DuckDB + SQLite)
              </p>
              <pre className="mt-3 overflow-x-auto rounded-[10px] p-3.5 font-mono text-[12px] leading-relaxed text-fg-0" style={{ background: "var(--ink-0)", border: "1px solid var(--hair)" }}>
                <code>{DOCKER_RUN}</code>
              </pre>
              <div className="mt-auto pt-3">
                <CopyCommand command={DOCKER_RUN} label="Copy Docker command" className="w-full" />
              </div>
            </div>
            <div
              className="flex flex-col rounded-[14px] px-3 py-5 sm:px-5"
              style={{ background: "var(--ink-1)", border: "1px solid var(--hair-2)" }}
            >
              <p className="font-mono text-[11.5px] uppercase tracking-[0.08em] text-fg-3">
                2. Connect your OpenTelemetry SDK
              </p>
              <p className="mt-3 text-sm text-fg-2">
                Open <code>http://localhost/register</code> and create an account
                and a project. Replace <code>&lt;project_token&gt;</code> with
                the project token in your app’s environment.
              </p>
              <pre className="mt-3 overflow-x-auto rounded-[10px] p-3.5 font-mono text-[12px] leading-relaxed text-fg-0" style={{ background: "var(--ink-0)", border: "1px solid var(--hair)" }}>
                <code>{OTEL_ENV}</code>
              </pre>
              <div className="mt-auto pt-3">
                <CopyCommand command={OTEL_ENV} label="Copy all three settings" className="w-full" />
              </div>
            </div>
          </div>
        </div>
      </section>

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <section className="wrap py-20 md:py-24">
            <SectionHead
              title={
                <>
                  Start small on one box. <em>Scale to ClickHouse without rewriting.</em>
                </>
              }
              description="Choose the build that fits your workload. All three use the same dashboard and OTLP endpoints."
            />
            <div className="mt-10 grid gap-5 md:grid-cols-3">
              {STORAGE_TIERS.map((tier) => (
                <div
                  key={tier.name}
                  className="rounded-[14px] p-6"
                  style={{ background: "var(--ink-1)", border: "1px solid var(--hair)" }}
                >
                  <p className="font-mono text-[11.5px] text-cobalt">{tier.footprint}</p>
                  <h3 className="mt-2 text-[18px] font-semibold text-fg-0">{tier.name}</h3>
                  <p className="mt-2 font-mono text-[12px] text-fg-3">{tier.when}</p>
                  <p className="mt-3 text-[14px] leading-relaxed text-fg-2">{tier.detail}</p>
                </div>
              ))}
            </div>
          </section>
        </div>

        <section className="wrap py-16 md:py-20">
          <SectionHead
            title={
              <>
                100% MIT. <em>No enterprise paywall on self-hosted.</em>
              </>
            }
            description="Every feature on Traceway Cloud runs the exact same code when you host it yourself."
          />
          <ul className="mt-8 grid gap-4 md:grid-cols-2">
            {MIT_INCLUDED.map((item) => (
              <li
                key={item}
                className="flex items-start gap-3 rounded-[12px] p-4 text-[14.5px] text-fg-1"
                style={{ background: "var(--ink-1)", border: "1px solid var(--hair)" }}
              >
                <Check className="mt-0.5 h-4 w-4 shrink-0 text-cobalt" />
                <span>{item}</span>
              </li>
            ))}
          </ul>

          <div className="mt-10 flex flex-wrap gap-3">
            <Link href="/product/observability" className="btn btn-ghost">
              Logs, Traces &amp; Metrics <ArrowRight className="h-3.5 w-3.5" />
            </Link>
            <Link href="/product/session-replay" className="btn btn-ghost">
              Session Replay <ArrowRight className="h-3.5 w-3.5" />
            </Link>
            <Link href="/product/on-call" className="btn btn-ghost">
              On-Call &amp; Monitors <ArrowRight className="h-3.5 w-3.5" />
            </Link>
            <Link href="/cloud" className="btn btn-accent">
              View Traceway Cloud Plans <ArrowRight className="h-3.5 w-3.5" />
            </Link>
          </div>
        </section>
      </div>

      <RelatedReading
        slugs={[
          "sqlite-vs-duckdb",
          "sqlite-observability-stack",
          "break-sqlite-traceway",
        ]}
      />

      <CobaltCall
        title={
          <>
            Run it yourself for $0, <em>or let us run it on Cloud.</em>
          </>
        }
        description="Need help rolling out ClickHouse or migrating off Datadog inside your own VPC? Book a 30-minute engineering call."
        docsHref="https://docs.tracewayapp.com/server"
      />

      <section className="wrap pt-16 pb-24">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Self-hosting questions" />
          <div className="mt-4">
            <FaqList structuredData items={FAQ} />
          </div>
        </div>
      </section>
    </main>
  );
}
