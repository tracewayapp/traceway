import type { Metadata } from "next";

import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { FaqStructuredData } from "@/components/faq-structured-data";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { TopShade } from "@/components/band-decor";
import { StackTracesHero } from "@/components/stack-traces/stack-traces-hero";
import { StackTracesIssueList } from "@/components/stack-traces/stack-traces-issue-list";
import { StackTracesGrouping } from "@/components/stack-traces/stack-traces-grouping";
import { StackTracesReplay } from "@/components/stack-traces/stack-traces-replay";
import { StackTracesSymbolication } from "@/components/stack-traces/stack-traces-symbolication";
import { STACK_CALL, STACK_FAQ, STACK_FAQ_TITLE } from "@/components/stack-traces/stack-traces-content";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "Errors and Stack Traces · Traceway";
const DESCRIPTION =
  "Error tracking for backends, browsers and mobile apps: every exception normalized, grouped into one issue and symbolicated to your source, and browser and app errors paired with the replay that led to them.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/stack-traces" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/stack-traces", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

export default function StackTracesPage() {
  return (
    <main className="relative">
      <StackTracesHero />

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <StackTracesIssueList />
        </div>
        <StackTracesGrouping />
        <StackTracesReplay />
        <StackTracesSymbolication />
      </div>

      <RelatedReading slugs={["reliable-apps-crash-so-why-does-go-recover-panics", "system-design-of-a-symbolicator", "deep-dive-into-the-sourcemaps"]} />

      <CobaltCall title={STACK_CALL.title} description={STACK_CALL.description} docsHref={STACK_CALL.docsHref} />

      <section className="wrap pt-10 pb-24">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title={STACK_FAQ_TITLE} />
          <div className="mt-4">
            <FaqList items={STACK_FAQ} />
          </div>
        </div>
      </section>
      <FaqStructuredData items={STACK_FAQ} />
    </main>
  );
}
