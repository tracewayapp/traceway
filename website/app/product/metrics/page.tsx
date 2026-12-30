import type { Metadata } from "next";
import Link from "next/link";
import { ArrowRight} from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FeatureRow } from "@/components/feature-row";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { AuroraBackground } from "@/components/aurora-background";

export const metadata: Metadata = {
  title: "OpenTelemetry Metrics and Dashboards | Traceway",
  description:
    "Chart application and host metrics in Traceway. Filter OpenTelemetry series by tags, compare instances and build dashboards for your services.",
};

export default function MetricsPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1>
            Measure what matters, <em>without the bill shock.</em>
          </h1>
          <p className="hero-sub">
            Application metrics via OpenTelemetry, automatic server metrics,
            and flexible widget dashboards, all included, with no per-metric
            billing and no surprise overages.
          </p>
          <div className="hero-cta-row">
            <Link href="https://docs.tracewayapp.com/learn/metrics" className="btn btn-accent">
              Get Started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
              Try Traceway Cloud
            </Link>
          </div>
        </div>
      </section>

      {/* Application metrics */}
      {/* WHITE BAND: feature sections render on white */}
      <div className="band-light">
        <section className="wrap">
          <FeatureRow
            title={<>Page speed <em>as your visitors see it</em></>}
            description="Server metrics cannot tell you that a page took five seconds to appear on a phone. Browser projects get a ready-made Web Performance dashboard that shows how fast pages load and react for real visitors, split by page, release and device. From a slow number you can open the visits behind it, or set a target for it."
            image={{ src: "/images/rum-dashboard.png", alt: "Frontend Web Performance dashboard with controlled-demo browser telemetry", width: 2880, height: 1888 }}
            cta={<Link href="/product/rum" className="btn btn-ghost">Explore Real User Monitoring <ArrowRight className="h-4 w-4" /></Link>}
          />
        </section>

        <section className="wrap">
          <FeatureRow
            title={
              <>
                Application metrics <em>via OpenTelemetry</em>
              </>
            }
            description="Emit Counter, Gauge, and Histogram metrics through the OpenTelemetry SDK you already have. Traceway ingests OTLP natively, preserves units and dimensional tags, and bills nothing per metric."
            bullets={[
              "OTLP/HTTP and OTLP/gRPC ingestion",
              "Counter / Gauge / Histogram preserved natively",
              "Dimensional tags become facet filters",
              "No per-metric billing",
            ]}
            image={{ src: "/images/metrics-application-dashboard.png", alt: "Application metrics dashboard", width: 2880, height: 1888 }}
          />
        </section>

        {/* Server metrics */}
        <section className="wrap">
          <FeatureRow
            reverse
            title="CPU, memory, disk, network. One line to install"
            description={
              <>
                The <Link href="https://github.com/tracewayapp/traceway-otel-agent" style={{ color: "var(--a2)", textDecoration: "underline" }}>Traceway OTel Agent</Link> is a pre-built OpenTelemetry Collector distribution that scrapes host metrics every 60 seconds and ships them to your project over OTLP/HTTP. Install with a single curl, no config file required.
              </>
            }
            bullets={[
              "One-line install on Linux (systemd), macOS (launchd), or Windows",
              "CPU, memory, load, disk, filesystem, network",
              "60-second collection interval via hostmetricsreceiver",
              "Runs alongside your apps, no code changes",
              "Also tails any log files you point it at (opt-in)",
            ]}
            image={{ src: "/images/metrics-server-runtime.png", alt: "Server metrics dashboard", width: 2880, height: 1888 }}
          />
        </section>

        {/* Dashboards */}
        <section className="wrap">
          <FeatureRow
            title={
              <>
                Dashboards that match <em>your team&apos;s mental model</em>
              </>
            }
            description="Build a dashboard once and apply it across every project in your organization. Each dashboard is a plain JSON document, so you can edit it as code, keep it in your repo, or import the Grafana dashboards you already have."
            bullets={[
              "One dashboard, applied across projects",
              "Template marketplace: OTel host agent, Go runtime, ClickHouse, DuckDB",
              "PromQL in widgets, and a Prometheus API for Grafana",
              "Import existing Grafana dashboards with their queries",
              "Search and add anything with ⌘K",
            ]}
            image={{ src: "/images/metrics-dashboards.png", alt: "Traceway dashboards", width: 2880, height: 1888 }}
          />
        </section>
      </div>

      <RelatedReading slugs={["sqlite-observability-stack", "sqlite-vs-duckdb", "break-sqlite-traceway"]} />

      <CobaltCall docsHref="https://docs.tracewayapp.com/learn/metrics" />


      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" title="Questions about metrics" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "How do I emit an application metric?",
                  a: (
                    <>
                      <p>
                        Point any OpenTelemetry SDK at{" "}
                        <code>/api/otel/v1/metrics</code>. OTLP/HTTP and
                        OTLP/gRPC are both supported natively. Counter, Gauge,
                        and Histogram metric types are ingested as-is, and
                        dimensional tags become facet filters in the dashboard.
                      </p>
                      <p>
                        If you&apos;re instrumenting from scratch, the
                        OpenTelemetry metrics SDK is the recommended path for
                        every language we support.
                      </p>
                    </>
                  ),
                },
                {
                  q: "What host metrics are collected automatically?",
                  a: (
                    <>
                      <p>
                        The{" "}
                        <Link href="https://github.com/tracewayapp/traceway-otel-agent" style={{ color: "var(--a2)", textDecoration: "underline" }}>
                          Traceway OTel Agent
                        </Link>{" "}
                        is a pre-built OpenTelemetry Collector distribution that
                        you install on the host with a single curl. It scrapes
                        CPU, memory, load, disk, filesystem, and network
                        metrics via the upstream{" "}
                        <code>hostmetricsreceiver</code> every 60 seconds and
                        ships them to your Traceway project over OTLP/HTTP.
                        Per-process metrics are opt-in via{" "}
                        <code>TRACEWAY_PROCESS_NAMES</code>.
                      </p>
                      <p>
                        No config file to write. You set{" "}
                        <code>TRACEWAY_TOKEN</code> and the installer wires up
                        systemd/launchd/Windows service for you. In-process Go
                        runtime metrics (goroutines, heap objects, GC) are
                        emitted separately by the Go client SDK if you use it.
                      </p>
                    </>
                  ),
                },
                {
                  q: "Do custom metrics count toward my event limit?",
                  a: "No. Metrics are included at no additional event cost. Only issues, HTTP requests, and background tasks count toward your event limit. This means you can emit thousands of custom metrics without worrying about billing.",
                },
                {
                  q: "Can I query metrics with PromQL or from Grafana?",
                  a: (
                    <>
                      <p>
                        Yes. Each project answers the Prometheus HTTP API, so
                        Grafana can add it as a Prometheus data source with a
                        read-only token, and any dashboard widget can take a
                        PromQL query instead of a metric. Queries run on the
                        Prometheus engine over the same OpenTelemetry metrics,
                        with nothing to send twice.{" "}
                        <Link href="https://docs.tracewayapp.com/learn/promql" style={{ color: "var(--a2)", textDecoration: "underline" }}>
                          How to connect Grafana
                        </Link>
                      </p>
                    </>
                  ),
                },
                {
                  q: "Can I query metrics by tag or dimension?",
                  a: "Yes. Every tag becomes a facet you can filter on; dashboards let you build per-dimension chart panels. For example, a `plan` tag on a signups metric lets you chart signups broken down by plan, region, or tenant.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
