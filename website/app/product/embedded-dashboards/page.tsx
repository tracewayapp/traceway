import type { Metadata } from "next";
import Link from "next/link";
import Image from "next/image";
import { ArrowRight } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FeatureRow } from "@/components/feature-row";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { Terminal } from "@/components/terminal";
import { AuroraBackground } from "@/components/aurora-background";

export const metadata: Metadata = {
  title: "Embedded Dashboards · Traceway",
  description:
    "Embed a read-only Traceway dashboard in your customer portal or admin panel. Your backend requests a signed link scoped to one customer, and your page shows it in an iframe.",
};

const embedDocs = "https://docs.tracewayapp.com/learn/dashboards#share-and-embed-a-dashboard";

function Partial({ src, alt, width, height, max = 600 }: { src: string; alt: string; width: number; height: number; max?: number }) {
  return (
    <div className="flex items-center justify-center p-4 md:p-7">
      <Image
        src={src}
        alt={alt}
        width={width}
        height={height}
        sizes={`(min-width: 768px) ${max}px, 100vw`}
        className="w-full h-auto rounded-[10px]"
        style={{ maxWidth: max, border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
      />
    </div>
  );
}

const LIMITS = [
  { what: "Who issues links", value: "Your backend, with a read-only token" },
  { what: "Link lifetime", value: "5 minutes by default, up to 90 days" },
  { what: "Time range", value: "Relative or fixed, signed into the link" },
  { what: "Customer filter", value: "Up to 20 tags, overrides widget filters" },
  { what: "What reaches the browser", value: "Chart data, not metric names or filters" },
  { what: "Taking a link back", value: "Unassign the dashboard from the project" },
];

export default function EmbeddedDashboardsPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="lg:flex lg:items-center lg:gap-14">
            <div className="shrink-0 lg:w-[42%]">
              <h1>
                Your customers see their own metrics <em>inside your app.</em>
              </h1>
              <p className="hero-sub">
                Build the dashboard in Traceway once. Your backend asks for a link scoped to one customer, and your page
                shows it in an iframe.
              </p>
              <div className="hero-cta-row">
                <Link href={embedDocs} className="btn btn-accent">
                  Get Started <ArrowRight className="h-4 w-4" />
                </Link>
                <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
                  Try Traceway Cloud
                </Link>
              </div>
              <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces Grafana Cloud</p>
            </div>
            <div className="mt-12 lg:mt-0 lg:flex-1">
              <Image
                src="/images/dashboards-customer-embed.webp"
                alt="Northstar’s operations console showing its own shipment volume, handoff time and on-time dispatch rate in an embedded Traceway dashboard"
                width={1450}
                height={1050}
                sizes="(min-width: 1024px) 58vw, 100vw"
                priority
                fetchPriority="high"
                className="w-full h-auto rounded-[12px]"
                style={{ border: "1px solid var(--hair-2)", boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)" }}
              />
            </div>
          </div>
        </div>
      </section>

      <div className="band-light">
        <section id="share" className="wrap scroll-mt-24">
          <FeatureRow
            title={
              <>
                Pick how long the link works <em>and how much history it shows.</em>
              </>
            }
            description="The timeframe ends when the viewer opens the link, so a week-old link still shows this week."
            bullets={["Links last up to 90 days", "Any window up to two years", "Light or dark theme"]}
          >
            <Partial
              src="/images/embedded-dashboards-share-dialog.png"
              alt="Share Dashboard dialog: shared for 30 days with a Last 7 days timeframe, the share link, its expiry and the request to embed it from a backend"
              width={1020}
              height={1026}
              max={460}
            />
          </FeatureRow>
        </section>

        <section id="request" className="wrap scroll-mt-24">
          <div className="feature-row">
              <div className="feat-copy">
                <h2>
                  One request from your backend <em>returns the link for one customer.</em>
                </h2>
                <p>
                  The customer filter is signed into the link, so the browser cannot ask for another account.
                </p>
                <ul className="feat-bullets">
                  <li>Any language, one HTTP POST</li>
                  <li>Renew without a blank frame</li>
                  <li>Same API when you self-host</li>
                </ul>
                <div className="mt-8">
                  <Link href={embedDocs} className="btn btn-ghost">
                    Read the embedding guide <ArrowRight className="h-4 w-4" />
                  </Link>
                </div>
              </div>
              <Terminal
                title="bash · your backend"
                lines={[
                  { type: "cmd", content: "curl -X POST \"$TRACEWAY_URL/api/dashboards/42/embed-token?projectId=$PROJECT&timeframe=7d&theme=light\" \\" },
                  { type: "cmd", content: "  -H \"Authorization: Bearer $TRACEWAY_EMBED_TOKEN\" \\" },
                  { type: "cmd", content: "  -d '{\"tagFilters\": {\"account_id\": \"northstar\"}}'" },
                  { type: "mute", content: "" },
                  { type: "ok", content: "{\"embedPath\": \"/embed/dashboard?dashboard=0b56…#token=eyJ…\"," },
                  { type: "ok", content: " \"expiresInSeconds\": 300}" },
                  { type: "mute", content: "" },
                  { type: "mute", content: "# your page: <iframe src=\"https://cloud.tracewayapp.com/embed/dashboard?…\">" },
                ]}
              />
          </div>
        </section>

        <section id="limits" className="wrap py-20 scroll-mt-24">
          <SectionHead
            title={
              <>
                A link shows one dashboard <em>and nothing else in your account.</em>
              </>
            }
          />
          <div className="max-w-3xl mx-auto overflow-hidden rounded-[12px]" style={{ border: "1px solid var(--hair)" }}>
            <table className="w-full text-left text-[15px]">
              <tbody>
                {LIMITS.map((row, i) => (
                  <tr key={row.what} style={i ? { borderTop: "1px solid var(--hair)" } : undefined}>
                    <th scope="row" className="w-[42%] px-5 py-4 align-top font-medium text-fg-2">
                      {row.what}
                    </th>
                    <td className="px-5 py-4 text-fg-0">{row.value}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>

        <section id="agents" className="wrap pb-20 scroll-mt-24">
          <div className="grid items-start gap-8 md:grid-cols-2 md:gap-16">
            <h2>
              Your coding agent can <em>wire the embed in for you.</em>
            </h2>
            <div>
              <p className="leading-relaxed text-fg-2">
                The Traceway setup skill and the write MCP server know the embedding guide, so an agent can add the
                backend route and the iframe to your app and issue a test link.
              </p>
              <Link
                href="/product/agents"
                className="mt-6 inline-flex items-center gap-2 text-sm font-medium text-a2 underline-offset-4 hover:underline"
              >
                Traceway for AI agents <ArrowRight className="h-4 w-4" />
              </Link>
            </div>
          </div>
        </section>
      </div>

      <CobaltCall title="Ship a customer dashboard this week." docsHref={embedDocs} />

      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" title="Questions about embedded dashboards" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "Can one customer see another customer's data?",
                  a: "Not through the link. The tag filters are signed into it and override any filter saved on a widget, and the embed page never sends its own query: Traceway rebuilds each widget's query from the stored dashboard.",
                },
                {
                  q: "Can I revoke a link?",
                  a: "A single link cannot be revoked, because Traceway stores nothing per link. Unassigning the dashboard from the project stops every link for it. That is why an embed keeps the five-minute default and renews.",
                },
                {
                  q: "What token does my backend need?",
                  a: "A read-only personal access token (twp_). It can be created without an expiry, and issuing a link does not need Agent Access.",
                },
                {
                  q: "Does it work on a self-hosted instance?",
                  a: "Yes. The embed page and the API are part of the open-source server, so the iframe points at your own Traceway origin.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
