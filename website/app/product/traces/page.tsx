import type { Metadata } from "next";
import Link from "next/link";
import Image from "next/image";
import { ArrowRight, Braces, GitBranch, Radio } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { FeatureRow } from "@/components/feature-row";
import { AuroraBackground } from "@/components/aurora-background";
import { TracingShowcase } from "@/components/tracing-showcase";

export const metadata: Metadata = {
  title: "OpenTelemetry Tracing & Span Explorer | Traceway",
  description: "Search OpenTelemetry spans by service, duration, status and attributes, chart their latency and save the searches you repeat. Follow a trace across services, inspect its waterfall and read correlated logs in Traceway.",
};

const tracingDocs = "https://docs.tracewayapp.com/client/otel/traces";

export default function TracesPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1 className="max-w-5xl">
            Search any span <em>and follow its whole trace.</em>
          </h1>
          <p className="hero-sub">
            Find the slow query, failed request or background job, and chart how
            its latency changed. Open its trace to see the services involved,
            where the time went and what the logs say, all connected by the
            original OpenTelemetry trace ID.
          </p>
          <div className="hero-cta-row">
            <Link href={tracingDocs} className="btn btn-accent">
              Connect OpenTelemetry <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
              Try Traceway Cloud
            </Link>
          </div>
          <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces Datadog · New Relic · Dash0</p>
        </div>
      </section>

      <section className="wrap pb-16 sm:pb-20" aria-label="Explore tracing in Traceway">
        <TracingShowcase />
      </section>

      <div className="band-light">
        <section className="wrap py-16 sm:py-20" aria-label="OpenTelemetry features">
          <SectionHead
            title={<>Keep the context <em>your tools already send.</em></>}
            description="Send traces from your existing OpenTelemetry SDK or Collector over OTLP/HTTP. Your services keep their trace IDs, span IDs and parent relationships."
          />
          <div className="grid gap-10 md:grid-cols-3">
            {[
              {
                icon: Radio,
                title: "Search beyond HTTP",
                text: "Database calls, internal operations, producers and consumers are all searchable spans. Filter the work itself, even when it has no endpoint or task page.",
              },
              {
                icon: GitBranch,
                title: "Follow service boundaries",
                text: "See one trace across services and the projects you can access in your organization. Expand branches, spot errors and jump straight to a selected span.",
              },
              {
                icon: Braces,
                title: "Preserve the OTel detail",
                text: "Original OTLP payloads retain typed attributes, resource and scope metadata, events and span links. Retrieve a stored span through the OTLP export API when you need its full payload.",
              },
            ].map(({ icon: Icon, title, text }) => (
              <div key={title} className="border-t border-hair-2 pt-6">
                <Icon className="mb-5 h-5 w-5 text-a2" aria-hidden="true" />
                <h3 className="text-xl">{title}</h3>
                <p className="mt-3 text-sm leading-relaxed text-fg-2">{text}</p>
              </div>
            ))}
          </div>
        </section>

        <section className="wrap pb-16 sm:pb-20" aria-label="Correlated logs">
          <SectionHead
            title={<>When a request fails, <em>its logs sit right under the trace.</em></>}
            description="Read logs carrying the same trace ID alongside the waterfall. See the emitting service and span, then expand a record for its attributes. Logs stay scoped to the selected project."
          />
          <figure className="max-w-5xl mx-auto">
            <div className="overflow-hidden rounded-[10px] bg-white" style={{ border: "1px solid var(--hair)" }}>
              <Image
                src="/images/observability-trace-logs.png"
                alt="Four logs of the failed checkout: charging card, a payment provider timeout after 950 ms, the order failing with a 504 and the gateway returning 502, each with its span"
                width={2290}
                height={470}
                sizes="(min-width: 1024px) 1024px, 100vw"
                className="w-full h-auto block"
              />
            </div>
            <figcaption className="mt-4 text-sm leading-relaxed text-fg-2">
              A 950 ms payment timeout, the failed order and the gateway&apos;s 502, each with the span that logged it.
            </figcaption>
          </figure>
        </section>

        <section id="impact" className="wrap py-16 sm:py-20 scroll-mt-24" aria-label="Endpoint ranking">
          <SectionHead
            title={<>Every endpoint is ranked <em>by how much it hurts your users.</em></>}
            description="The score takes the worst of five signals, so one bad error rate or tail latency is enough to put an endpoint first."
          />
          <div className="max-w-5xl mx-auto">
            <div
              className="rounded-[12px] overflow-hidden bg-white"
              style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)" }}
            >
              <Image
                src="/images/traces-endpoints-impact.png"
                alt="Endpoints of checkout-api: total time per endpoint over 12 hours, and a table with calls, typical, slow and awful latency, where POST /api/checkout is ranked High impact"
                width={2126}
                height={996}
                className="w-full h-auto block"
              />
            </div>
          </div>
        </section>

        <section id="expected-performance" className="wrap scroll-mt-24" aria-label="Expected performance">
          <FeatureRow
            reverse
            title={<>Tell Traceway which routes are slow on purpose <em>and why.</em></>}
            description="Requests count as slow after 750 ms. A route that waits on a payment provider or an LLM gets an offset and a written reason."
            bullets={["Offset raises both thresholds", "Reason shown on the endpoint", "Ranking stays honest"]}
          >
            <div className="flex items-center justify-center p-4 md:p-7">
              <Image
                src="/images/traces-expected-performance.png"
                alt="Expected Performance dialog for POST /api/checkout: a 1000 ms offset with the reason that it waits on the payment provider"
                width={1020}
                height={816}
                className="w-full h-auto rounded-[10px]"
                style={{ maxWidth: 460, border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
              />
            </div>
          </FeatureRow>
        </section>

        <section className="wrap border-t border-hair py-16" aria-label="Browser tracing">
          <div className="grid items-start gap-8 md:grid-cols-2 md:gap-16">
            <h2>From the browser <em>to the backend.</em></h2>
            <div>
              <p className="leading-relaxed text-fg-2">
                The Traceway browser SDK propagates W3C trace context on configured
                requests. When your backend instrumentation continues that context,
                captured errors and sessions can carry the same trace ID. Add session
                replay to see what the user was doing alongside the technical context.
              </p>
              <Link href="https://docs.tracewayapp.com/client/js-sdk/distributed-tracing" className="mt-6 inline-flex items-center gap-2 text-sm font-medium text-a2 underline-offset-4 hover:underline">
                Set up browser-to-backend tracing <ArrowRight className="h-4 w-4" />
              </Link>
            </div>
          </div>
        </section>
      </div>

      <RelatedReading slugs={["traces-vs-spans", "traceway-2-0", "why-error-is-17"]} />

      <CobaltCall docsHref={tracingDocs} />


      <section className="wrap py-16 sm:py-20" aria-label="Tracing questions">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Questions about tracing" />
          <FaqList structuredData items={[
            {
              q: "Can I use my existing OpenTelemetry instrumentation?",
              a: "Yes. Send traces with an OpenTelemetry SDK or Collector using OTLP over HTTP, in protobuf or JSON format. Traceway keeps the original trace and span IDs. Backend tracing works independently of the Traceway browser SDK.",
            },
            {
              q: "What can I search in the span explorer?",
              a: "Search received spans by name, service, span kind, status, minimum or maximum duration, trace ID and attributes within a time range. An attribute filter can match a value exactly, contain it, exclude either, or check whether the key exists at all. HTTP calls, database queries, internal spans and messaging operations are all available. Open a result to view its trace with that span selected.",
            },
            {
              q: "Can I chart span latency?",
              a: "Yes. A chart above the results draws the P50, P95 and P99 duration of every span the search matches, plus average, minimum, maximum, sum and count if you want them. Switch it to Distribution to see durations on a log scale, where cache hits and misses or fast and slow paths show up as separate humps. Any numeric attribute, such as rows returned, can be charted the same way, and dragging across the chart zooms into that time range.",
            },
            {
              q: "What is the Impact Score?",
              a: "A 0 to 100 score per endpoint that takes the worst of five signals: an Apdex variant, error rate, P99 latency, client errors and error volume. Requests under 750 ms are satisfied and under 1.5 s tolerated, unless you give the endpoint an expected performance offset. Alert rules can fire when the score or the error rate crosses a threshold.",
            },
            {
              q: "Can I save a span search?",
              a: "Yes. Saved filters keep the search, its attribute filters and the chart, with or without the time range, and are shared with everyone in the project. Applying one restores the whole search in a click.",
            },
            {
              q: "How are spans connected across services?",
              a: "Your instrumentation propagates W3C trace context between services. Spans in the same trace share a trace ID, and parent span IDs describe their relationships. Traceway assembles that trace across the projects you can access in the selected organization.",
            },
            {
              q: "Are span links the same as parent-child relationships?",
              a: "No. OpenTelemetry span links can reference spans in the same trace or a different trace, for example in a batch or asynchronous workflow. Traceway preserves those links in the original OTLP payload and export. They do not merge separate traces into one waterfall. Whether a queue consumer continues a trace or links to it depends on your instrumentation.",
            },
            {
              q: "How do logs connect to a trace?",
              a: "Export logs with a trace ID and, when available, a span ID. The trace page shows matching logs in the selected project and surrounding time window, with their service and span names. A span ID lets you narrow a log search to a specific operation.",
            },
            {
              q: "Can I connect browser errors and session replay?",
              a: "Yes. Configure W3C propagation in the Traceway browser SDK and context extraction in your backend instrumentation. Errors and sessions carrying that trace ID can be correlated with the backend trace. For cross-origin requests, allow the destination in the SDK and permit traceparent and tracestate in your server's CORS policy.",
            },
          ]} />
        </div>
      </section>
    </main>
  );
}
