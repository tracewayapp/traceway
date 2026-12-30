import Link from "next/link";
import Image from "next/image";
import type { Metadata } from "next";
import { ArrowRight } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { TopShade } from "@/components/band-decor";
import { CobaltCall } from "@/components/cobalt-call";
import { FaqList } from "@/components/faq-list";
import { FeatureRow } from "@/components/feature-row";
import { RelatedReading } from "@/components/related-reading";
import { SectionHead } from "@/components/section-head";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "Open-Source Session Replay for Web & Mobile · Traceway";
const DESCRIPTION =
  "Self-host MIT-licensed session replay for web, Flutter, iOS and Android over OpenTelemetry. Record only broken sessions with remote trigger rules, mask inputs by default, and jump straight to backend traces.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "https://tracewayapp.com/product/session-replay" },
  openGraph: {
    ...SITE_OPEN_GRAPH,
    url: "https://tracewayapp.com/product/session-replay",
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

const FAQ = [
  {
    q: "How is Traceway session replay different from LogRocket, PostHog, or Sentry?",
    a: "Traceway is MIT-licensed and runs in one Docker container alongside your backend logs, OpenTelemetry traces, metrics, and error tracking. Instead of uploading every visit or paying per-replay tier upgrades, devices keep a local ring buffer and upload clips only when a remote rule matches.",
  },
  {
    q: "Are form inputs and sensitive fields masked by default?",
    a: "Yes. Password fields and form inputs are masked in the browser before anything leaves the device. Add the traceway-mask or traceway-blank CSS class to any element that holds private customer data, and mobile SDKs mask text inputs and custom widgets on-device too.",
  },
  {
    q: "Which platforms support Traceway session replay?",
    a: "Web apps (React, Next.js, Vue, Svelte, vanilla JS, jQuery) capture DOM snapshots over OpenTelemetry. Mobile and desktop apps capture replay on Flutter, iOS, and Android, linked directly to symbolicated crashes, ANRs, and app hangs.",
  },
  {
    q: "Can I change what gets recorded without shipping a new release?",
    a: "Yes. Remote SDK configuration rules decide which users, app versions, errors, or slow requests trigger a replay upload. Clients pick up rule changes within about five minutes without a new build.",
  },
  {
    q: "Does self-hosted session replay require a separate storage cluster?",
    a: "No. Start with one container using DuckDB and SQLite, and move to ClickHouse and PostgreSQL when your ingest volume grows. Every session replay feature is included under the MIT license.",
  },
];

export default function SessionReplayPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="lg:flex lg:items-center lg:gap-14">
            <div className="shrink-0 lg:w-[44%]">
              <h1>
                Open-source session replay <em>linked straight to your traces.</em>
              </h1>
              <p className="hero-sub">
                Watch what the user clicked right before the crash across web, Flutter, iOS, and Android, then open the backend spans and logs from the same request.
              </p>
              <div className="hero-cta-row">
                <Link
                  href="https://docs.tracewayapp.com/learn/sessions"
                  className="btn btn-accent"
                >
                  Start Recording <ArrowRight className="h-4 w-4" />
                </Link>
                <Link
                  href="https://cloud.tracewayapp.com/register"
                  className="btn btn-ghost"
                >
                  Try Traceway Cloud
                </Link>
              </div>
              <p className="mt-6 font-mono text-[12px] text-fg-3">
                Replaces LogRocket · PostHog · Sentry Replay ·{" "}
                <Link href="/product/rum" className="underline hover:text-fg-1">
                  Real User Monitoring
                </Link>{" "}
                ·{" "}
                <Link href="/product/flutter-session-replay" className="underline hover:text-fg-1">
                  Flutter Replay
                </Link>
              </p>
            </div>
            <div className="mt-12 lg:mt-0 lg:flex-1">
              <Image
                src="/images/rum-session-replay.png"
                alt="Traceway session replay player with synchronized timeline, network calls, console logs, and exception markers"
                width={2124}
                height={1224}
                sizes="(min-width: 1024px) 56vw, 100vw"
                priority
                fetchPriority="high"
                className="w-full h-auto rounded-[12px]"
                style={{
                  border: "1px solid var(--hair-2)",
                  boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)",
                }}
              />
            </div>
          </div>
        </div>
      </section>

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <section className="wrap py-20 md:py-24">
            <FeatureRow
              title={
                <>
                  Keep the ring buffer on-device.{" "}
                  <em>Upload only when something breaks.</em>
                </>
              }
              description="Recording 100% of sessions inflates bills and buries real bugs in noise. Traceway buffers the last minutes locally on the browser or phone and uploads the clip only when an exception, failed API call, or custom rule fires."
              bullets={[
                "Trigger on errors, failed requests, or slow interactions",
                "Target specific users, routes, or app versions remotely",
                "Change rules from the dashboard without shipping a new build",
              ]}
            >
              <div
                className="rounded-[12px] overflow-hidden bg-white"
                style={{
                  border: "1px solid var(--hair)",
                  boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
                }}
              >
                <Image
                  src="/images/rum-ring-buffer.png"
                  alt="On-device ring buffer diagram showing local session capture uploaded only when a trigger condition matches"
                  width={2362}
                  height={1482}
                  sizes="(min-width: 1024px) 560px, 100vw"
                  className="w-full h-auto block"
                />
              </div>
            </FeatureRow>
          </section>
        </div>

        <section className="wrap py-16 md:py-20">
          <FeatureRow
            reverse
            title={
              <>
                Console, network, and backend traces{" "}
                <em>on the same scrub timeline.</em>
              </>
            }
            description="Every click, console error, and fetch call sits on the playback timeline. Click a failed network request to open the distributed OpenTelemetry waterfall and server logs from that exact user action."
            bullets={[
              "W3C traceparent links browser replay to backend spans",
              "Form inputs masked in the browser before upload",
              "Full replay support for web, Flutter, iOS, and Android",
            ]}
          >
            <div
              className="rounded-[12px] overflow-hidden bg-white"
              style={{
                border: "1px solid var(--hair)",
                boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
              }}
            >
              <Image
                src="/images/rum-sessions-triggers.png"
                alt="Sessions list filtered by recording trigger rule showing user, version, and duration"
                width={2880}
                height={1888}
                sizes="(min-width: 1024px) 560px, 100vw"
                className="w-full h-auto block"
              />
            </div>
          </FeatureRow>
        </section>

        <section className="wrap py-16 md:py-20">
          <SectionHead
            align="center"
            title={
              <>
                Part of one frontend and mobile{" "}
                <em>observability workflow.</em>
              </>
            }
            description="Pair session replay with Core Web Vitals, release regressions, mobile symbolication, and Flutter replay inside the same MIT deployment."
          />
          <div className="mt-10 grid gap-5 md:grid-cols-3">
            <Link
              href="/product/rum"
              className="rounded-[14px] p-6 transition-colors"
              style={{ background: "var(--ink-1)", border: "1px solid var(--hair)" }}
            >
              <h3 className="text-[17px] font-semibold text-fg-0">
                Real User Monitoring
              </h3>
              <p className="mt-2 text-[14px] text-fg-2">
                Track LCP, INP, CLS, Visitor Paths, and release-by-release speed regressions from every real visit.
              </p>
            </Link>
            <Link
              href="/product/flutter-session-replay"
              className="rounded-[14px] p-6 transition-colors"
              style={{ background: "var(--ink-1)", border: "1px solid var(--hair)" }}
            >
              <h3 className="text-[17px] font-semibold text-fg-0">
                Flutter Session Replay
              </h3>
              <p className="mt-2 text-[14px] text-fg-2">
                Watch wireframe or MP4 mobile sessions beside Dart-symbolicated stack traces on iOS, Android, and desktop.
              </p>
            </Link>
            <Link
              href="/self-hosted"
              className="rounded-[14px] p-6 transition-colors"
              style={{ background: "var(--ink-1)", border: "1px solid var(--hair)" }}
            >
              <h3 className="text-[17px] font-semibold text-fg-0">
                Self-Host in One Container
              </h3>
              <p className="mt-2 text-[14px] text-fg-2">
                Keep user replays inside your own infrastructure with one Docker command and zero enterprise paywalls.
              </p>
            </Link>
          </div>
        </section>
      </div>

      <RelatedReading
        slugs={[
          "flutter-session-replay",
          "how-frontend-observability-works",
          "core-web-vitals-in-plain-words",
        ]}
      />

      <CobaltCall
        title={
          <>
            Stop paying extra <em>just to see what the user clicked.</em>
          </>
        }
        description="Session replay ships inside Traceway under MIT, or on Traceway Cloud starting at $24.99/month."
        docsHref="https://docs.tracewayapp.com/learn/sessions"
      />

      <section className="wrap pt-16 pb-24">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Session replay questions" />
          <div className="mt-4">
            <FaqList structuredData items={FAQ} />
          </div>
        </div>
      </section>
    </main>
  );
}
