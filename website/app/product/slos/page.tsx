import type { Metadata } from "next";

import { TopShade } from "@/components/band-decor";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { FaqStructuredData } from "@/components/faq-structured-data";
import { SlosAlerts } from "@/components/slos/slos-alerts";
import { SlosBuckets } from "@/components/slos/slos-buckets";
import { SlosBudget } from "@/components/slos/slos-budget";
import { SLOS_CALL, SLOS_FAQ, SLOS_META } from "@/components/slos/slos-content";
import { SlosFaq } from "@/components/slos/slos-faq";
import { SlosFrontend } from "@/components/slos/slos-frontend";
import { SlosHero } from "@/components/slos/slos-hero";
import { SlosIndicators } from "@/components/slos/slos-indicators";
import { SlosSessions } from "@/components/slos/slos-sessions";
import { SlosSpans } from "@/components/slos/slos-spans";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = SLOS_META.title;
const DESCRIPTION = SLOS_META.description;

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/slos" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/slos", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

export default function SlosPage() {
  return (
    <main className="relative">
      <SlosHero />

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <SlosFrontend />
        </div>
        <SlosIndicators />
        <SlosSessions />
        <SlosSpans />
        <SlosBudget />
        <SlosAlerts />
        <SlosBuckets />
      </div>

      <RelatedReading slugs={["core-web-vitals-in-plain-words", "why-error-is-17", "sqlite-vs-duckdb"]} />

      <CobaltCall title={SLOS_CALL.title} description={SLOS_CALL.description} docsHref={SLOS_CALL.docsHref} />

      <SlosFaq />
      <FaqStructuredData items={SLOS_FAQ} />
    </main>
  );
}
