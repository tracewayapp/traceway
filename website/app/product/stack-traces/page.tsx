import type { Metadata } from "next";
import Link from "next/link";
import Image from "next/image";
import { ArrowRight} from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FeatureRow } from "@/components/feature-row";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { AuroraBackground } from "@/components/aurora-background";

export const metadata: Metadata = {
  title: "Errors and Stack Traces · Traceway",
  description:
    "Error tracking for backends, browsers and mobile apps: every exception normalized and grouped into one issue, symbolicated to your source and paired with the session replay that led to it.",
};

export default function StackTracesPage() {
  return (
    <main className="relative">
      {/* Hero, left aligned */}
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1>
            Thousands of the same exception <em>collapse into one issue.</em>
          </h1>
          <p className="hero-sub">
            Traceway strips IDs, addresses and paths from every stack trace before
            grouping it, and pairs each issue with the replay that led to it.
          </p>
          <div className="hero-cta-row">
            <Link href="https://docs.tracewayapp.com" className="btn btn-accent">
              Get Started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
              Try Traceway Cloud
            </Link>
          </div>
          <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces Sentry</p>
        </div>
      </section>

      {/* Every exception grouped and ranked, absorbed from home */}
      {/* WHITE BAND: feature sections render on white */}
      <div className="band-light">
        <section className="wrap py-20">
          <SectionHead
            eyebrow="Grouping"
            title={
              <>
                Backend, browser and app errors <em>share one issue list.</em>
              </>
            }
            description="Each issue keeps its full stack trace, its event count and a trend of the last 24 hours."
          />
          <div className="max-w-5xl mx-auto">
            <div
              className="rounded-[12px] overflow-hidden bg-white"
              style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)" }}
            >
              <Image
                src="/images/rum-issues-every-platform.png"
                alt="Organization issues: a browser TypeError, an Android ANR, a native crash and a Kotlin exception, an iOS app hang and a watchdog termination"
                width={2764}
                height={908}
                className="w-full h-auto block"
              />
            </div>
          </div>
        </section>

        {/* Intelligent grouping */}
        <section className="wrap">
          <FeatureRow
            reverse
            eyebrow="Fingerprinting"
            title={
              <>
                The same bug lands in <em>the same group every time.</em>
              </>
            }
            description="Traceway computes its own fingerprint for every error: the stack trace is normalized, then hashed. Memory addresses, UUIDs, IPs, numeric IDs, and dependency versions are stripped first, so runtime noise never splits a group. One root cause means one issue instead of thousands, and alerts key on the same hash, so a new-issue alert fires once per real problem and a regression alert means the same failure is genuinely back."
            bullets={[
              "Error type kept, message text and the user data inside it dropped",
              "Resolved function names excluded, so source maps never reshuffle groups",
              "New-issue and regression alerts fire per group, not per occurrence",
            ]}
            image={{ src: "/images/stack-trace.png", alt: "Error grouping interface" }}
          />
        </section>

        {/* Visual context: pair stack traces with session replay */}
        <section className="wrap">
          <FeatureRow
            eyebrow="Visual context"
            title={
              <>
                Every stack trace comes with <em>the replay that led to it.</em>
              </>
            }
            description="When a backend exception fires, Traceway attaches the session replay or mobile recording the user was generating at that moment. Open the stack trace and the replay is right there. See what the user did, what the UI looked like, and where the code blew up, in one pane."
            bullets={[
              "Web DOM replay linked by trace ID",
              "Flutter and React Native screen recording",
              "Jump from stack frame → exact frame of the replay",
              "Frontend + backend context in one pane",
            ]}
            image={{
              src: "/images/rum-session-replay.png",
              alt: "Session replay of the Northwind checkout at the moment Pay was clicked, the typed email and card number masked",
              width: 2124,
              height: 1224,
            }}
          />
        </section>

        <section id="symbolication" className="wrap border-t border-hair py-16">
          <div className="grid items-start gap-8 md:grid-cols-2 md:gap-16">
            <h2>
              Minified and obfuscated traces <em>point at your own code.</em>
            </h2>
            <div>
              <p className="leading-relaxed text-fg-2">
                Upload source maps, R8 mappings, dSYMs or Dart symbols once per build, and every error from that build
                shows your file names and line numbers.
              </p>
              <Link
                href="/product/symbolication"
                className="mt-6 inline-flex items-center gap-2 text-sm font-medium text-a2 underline-offset-4 hover:underline"
              >
                How the Symbolicator works <ArrowRight className="h-4 w-4" />
              </Link>
            </div>
          </div>
        </section>
      </div>

      <CobaltCall docsHref="https://docs.tracewayapp.com/learn/issues" />


      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" eyebrow="FAQ" title="Questions about stack traces" />
          <div className="mt-4">
            <FaqList
              items={[
                {
                  q: "How does error grouping work?",
                  a: "Every stack trace runs through a normalization pipeline before hashing: the error type is kept while the message text is dropped, absolute paths collapse to file and line, and memory addresses, UUIDs, IPs, emails, numeric IDs, and dependency versions are replaced with placeholders. The result is hashed with SHA-256 into a 16-character fingerprint, so identical logical errors always land in the same issue even when runtime values differ.",
                },
                {
                  q: "Why does grouping matter for alerts?",
                  a: "Alert rules key on the group. A new-issue rule fires the first time a group is seen, not on every occurrence, and a regression rule fires only when an error you already resolved comes back. Stable grouping is what keeps alerts quiet during a flood of duplicates and loud the moment something genuinely new breaks.",
                },
                {
                  q: "How are issues sorted?",
                  a: "By when they were last seen, or by event count. Each row carries a trend of the last 24 hours, so a spike stands out, and a regression alert fires when a resolved issue comes back.",
                },
                {
                  q: "How does grouping handle different environments?",
                  a: "The normalization strips everything environment-specific: absolute file paths, server addresses, hostnames in URLs, and dependency version suffixes. The same bug produces the same group whether it fired on one server or fifty, in staging or in production.",
                },
                {
                  q: "Can I track frontend and mobile errors alongside the backend?",
                  a: "Yes. Browser and mobile (Flutter, React Native, iOS, Android) exceptions land in the same dashboard as your backend ones, and each one carries the session replay or screen recording the user was generating when it fired. Open the stack trace and the exact frame of the replay is one click away. Source maps resolve minified web traces back to original source.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
