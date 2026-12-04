import type { Metadata } from "next";
import Link from "next/link";
import Image from "next/image";
import { ArrowRight } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FeatureRow } from "@/components/feature-row";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { AuroraBackground } from "@/components/aurora-background";
import { TracingShowcase } from "@/components/tracing-showcase";

export const metadata: Metadata = {
  title: "Logs, Traces & Metrics · Traceway",
  description:
    "Send OpenTelemetry logs, traces and metrics to one endpoint. Search spans, chart any numeric attribute with its percentiles, filter by anything, save searches for the team and tail logs live in Traceway.",
};

const otelDocs = "https://docs.tracewayapp.com/client/otel";

function Shot({ src, alt, width, height }: { src: string; alt: string; width: number; height: number }) {
  return (
    <div
      className="rounded-[12px] overflow-hidden bg-white"
      style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)" }}
    >
      <Image src={src} alt={alt} width={width} height={height} className="w-full h-auto block" />
    </div>
  );
}

function MoreLink({ href, children }: { href: string; children: React.ReactNode }) {
  return (
    <div className="mt-6">
      <Link href={href} className="text-[15px] text-[color:var(--a2)] hover:underline">
        {children} →
      </Link>
    </div>
  );
}

export default function ObservabilityPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1 className="max-w-4xl">
            Find the slow span, <em>then read what it logged.</em>
          </h1>
          <p className="hero-sub">
            Point any OpenTelemetry SDK or Collector at Traceway. Logs, traces and metrics land in one project,
            linked by the trace ID they were sent with.
          </p>
          <div className="hero-cta-row">
            <Link href={otelDocs} className="btn btn-accent">
              Get Started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
              Try Traceway Cloud
            </Link>
          </div>
          <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces Datadog · New Relic · Dash0</p>
        </div>
      </section>

      <section className="wrap pb-16 sm:pb-20" aria-label="The span explorer">
        <TracingShowcase />
      </section>

      <div className="band-light">
        <section id="span-explorer" className="wrap pt-20 scroll-mt-24">
          <SectionHead
            eyebrow="Span explorer"
            title={
              <>
                A slow product page and a failed email <em>show up in the same trace.</em>
              </>
            }
            description="Fourteen spans across two services show where the time went: 931 ms loading reviews, 663 ms fetching recommendations, then an SMTP call that failed."
          />
          <Shot
            src="/images/observability-span-waterfall.png"
            alt="A trace of orders.send_confirmation_email across shop-backend and shop-worker: GET /api/products/:id takes 1.6 s, load_reviews 931 ms, recommendations.fetch 663 ms with its details open, and smtp.send fails after 323 ms"
            width={2940}
            height={1660}
          />
          <MoreLink href="/product/traces">Search spans and follow traces</MoreLink>
        </section>

        <section id="volume" className="wrap pt-20 scroll-mt-24">
          <SectionHead
            eyebrow="Log volume"
            title={
              <>
                A volume chart stacked by severity <em>shows the spike before you read a line.</em>
              </>
            }
            description="Hover a bar for its counts, and drag across a few to zoom the whole page into them."
          />
          <Shot
            src="/images/logs-volume-chart.png"
            alt="The log volume chart, with a tooltip showing error, warning and info counts for one minute"
            width={2684}
            height={454}
          />
          <MoreLink href="/product/logs">Everything the Logs page does</MoreLink>
        </section>

        <section id="filters" className="wrap py-20 scroll-mt-24">
          <SectionHead
            eyebrow="Filters"
            title={
              <>
                Filter by any attribute <em>and every chart follows.</em>
              </>
            }
            description="Equals, contains, their negations and key exists work the same on logs and on spans."
          />
          <div className="max-w-5xl mx-auto">
            <div className="md:flex md:items-start">
              <div className="relative z-0 md:mt-24 md:w-[56%]">
                <Shot src="/images/logs-severity-filter.png" alt="Severity threshold dropdown" width={1148} height={748} />
              </div>
              <div className="relative z-10 mt-6 md:-ml-[14%] md:mt-0 md:w-[58%]">
                <Shot
                  src="/images/logs-filter-dialog-negative.png"
                  alt="Attribute filter dialog with the Not equals operator selected"
                  width={1020}
                  height={740}
                />
              </div>
            </div>
            <div className="relative z-20 mt-6 md:mx-auto md:-mt-12 md:w-[76%]">
              <Shot
                src="/images/logs-filter-pills-zoom.png"
                alt="Filter pills: a not equals, an equals and a key exists filter"
                width={1454}
                height={72}
              />
            </div>
          </div>
        </section>

        <section id="charts" className="wrap pb-20 scroll-mt-24">
          <SectionHead
            eyebrow="Attribute charts"
            title={
              <>
                Any number in a log or span <em>becomes a chart with its percentiles.</em>
              </>
            }
            description="Choose Chart values on an attribute to draw P50, P95 and P99 over time, or the whole distribution."
          />
          <Shot
            src="/images/logs-attribute-chart.png"
            alt="The distribution of payment latency from the payments logs, with P50, P95 and P99 marked"
            width={2620}
            height={500}
          />
          <MoreLink href="/product/traces">Chart span latency in the span explorer</MoreLink>
        </section>

        <section id="dashboards" className="wrap pb-20 scroll-mt-24">
          <SectionHead
            eyebrow="Dashboards"
            title={
              <>
                Failed orders and payment latency rise together <em>on the same dashboard.</em>
              </>
            }
            description="Your own metrics sit next to host metrics, and every dashboard is JSON you can keep in your repository."
          />
          <Shot
            src="/images/observability-checkout-dashboard.png"
            alt="The Checkout dashboard: failed orders rise while paid orders drop, payment latency p95 climbs past 900 ms at the same time, and peak queue depth is 69"
            width={2340}
            height={744}
          />
          <MoreLink href="/product/dashboards">Dashboards as code</MoreLink>
        </section>

        <section id="saved" className="wrap scroll-mt-24">
          <FeatureRow
            eyebrow="Saved filters"
            title={
              <>
                Save a search once <em>and the whole team gets the same chart.</em>
              </>
            }
            description="A saved filter keeps the search, its filters and the chart, on the Logs and Spans pages."
            bullets={["Shared with the project", "With or without the time range", "One click to restore"]}
          >
            <div className="flex items-center justify-center p-6 md:p-10">
              <Image
                src="/images/logs-saved-filters.png"
                alt="The saved filters menu with three shared filters, the active one checked"
                width={832}
                height={726}
                className="w-full max-w-[416px] h-auto rounded-[10px]"
                style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
              />
            </div>
          </FeatureRow>
        </section>

        <section id="live" className="wrap scroll-mt-24">
          <FeatureRow
            reverse
            eyebrow="Live tail"
            title={
              <>
                Watch new logs come in <em>while you test your app.</em>
              </>
            }
            description="Hit Live and new records stream in at the top, with every filter still applied."
            bullets={["One click to start or stop", "Filters apply to the tail", "Keeps up under bursts"]}
          >
            <div className="flex items-center justify-center p-10 md:p-16">
              <Image
                src="/images/logs-live-button-zoom.png"
                alt="The Live button, active"
                width={594}
                height={144}
                className="w-full max-w-[420px] h-auto rounded-[10px]"
                style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
              />
            </div>
          </FeatureRow>
        </section>

        <section id="templates" className="wrap py-20 scroll-mt-24">
          <SectionHead
            eyebrow="Message templates"
            title={
              <>
                Hover a highlighted value <em>to see the attribute it came from.</em>
              </>
            }
          />
          <div className="overflow-hidden rounded-[12px] bg-white" style={{ border: "1px solid var(--hair)" }}>
            <Image
              src="/images/logs-template-tooltip.png"
              alt="A templated log message with the parameter name shown in a tooltip"
              width={2620}
              height={152}
              className="w-full h-auto block"
            />
          </div>
          <p className="mt-8 text-[15px] text-fg-2">
            More on each signal:{" "}
            <Link href="/product/logs" className="text-[color:var(--a2)] hover:underline">Logs</Link>,{" "}
            <Link href="/product/traces" className="text-[color:var(--a2)] hover:underline">Traces</Link> and{" "}
            <Link href="/product/metrics" className="text-[color:var(--a2)] hover:underline">Metrics</Link>.
          </p>
        </section>
      </div>

      <CobaltCall docsHref={otelDocs} />

      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" eyebrow="FAQ" title="Questions about logs, traces and metrics" />
          <div className="mt-4">
            <FaqList
              items={[
                {
                  q: "Do I need a Traceway SDK on the backend?",
                  a: "No. Backends use the OpenTelemetry SDK or Collector you already have and export over OTLP/HTTP to Traceway.",
                },
                {
                  q: "Does Traceway accept OTLP over gRPC?",
                  a: "No. Traceway serves OTLP over HTTP, in protobuf or JSON. Set OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf, because several SDKs default to gRPC.",
                },
                {
                  q: "How are logs linked to traces?",
                  a: "A log exported with a trace ID shows up on that trace's page with its service and span. A span ID narrows a log search to one operation.",
                },
                {
                  q: "Can I keep sending to another backend too?",
                  a: "Yes. A Collector can export the same data to Traceway and to any other OTLP destination while you compare them.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
