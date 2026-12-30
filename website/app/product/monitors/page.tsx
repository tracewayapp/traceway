import type { Metadata } from "next";

import { TopShade } from "@/components/band-decor";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { FaqList } from "@/components/faq-list";
import { FaqStructuredData } from "@/components/faq-structured-data";
import { SectionHead } from "@/components/section-head";
import { MonitorsHero } from "@/components/monitors/monitors-hero";
import { MonitorsProbes } from "@/components/monitors/monitors-probes";
import { MonitorsPlaywright } from "@/components/monitors/monitors-playwright";
import { MonitorsEvidence } from "@/components/monitors/monitors-evidence";
import { MonitorsStatus } from "@/components/monitors/monitors-status";
import { MonitorsTimeline } from "@/components/monitors/monitors-timeline";
import { MonitorsPostmortem } from "@/components/monitors/monitors-postmortem";
import { MonitorsPaging } from "@/components/monitors/monitors-paging";
import { MONITORS_CLOSE, MONITORS_FAQ, MONITORS_FAQ_TITLE } from "@/components/monitors/monitors-content";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "Monitors · Traceway";
const DESCRIPTION =
  "Traceway monitors probe your site with HTTP, TCP and real-browser Playwright checks, publish status pages with incident timelines, keep internal post-mortems, and open on-call pages that resolve themselves on recovery.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/monitors" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/monitors", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

export default function MonitorsPage() {
  return (
    <main className="relative">
      <MonitorsHero />

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <MonitorsProbes />
        </div>
        <MonitorsPlaywright />
        <MonitorsEvidence />
        <MonitorsStatus />
        <MonitorsTimeline />
        <MonitorsPostmortem />
        <MonitorsPaging />
      </div>

      <RelatedReading slugs={["sqlite-vs-duckdb", "why-error-is-17", "reliable-apps-crash-so-why-does-go-recover-panics"]} />

      <CobaltCall title={MONITORS_CLOSE.title} description={MONITORS_CLOSE.description} docsHref={MONITORS_CLOSE.docsHref} />

      <section className="wrap pt-10 pb-24">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title={MONITORS_FAQ_TITLE} />
          <div className="mt-4">
            <FaqList items={MONITORS_FAQ} />
          </div>
        </div>
        <FaqStructuredData items={MONITORS_FAQ} />
      </section>
    </main>
  );
}
