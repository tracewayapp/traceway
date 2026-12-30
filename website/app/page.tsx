import type { Metadata } from "next";

import { CobaltCall } from "@/components/cobalt-call";
import { HomeHero } from "@/components/home/home-hero";
import { ProductCarousel } from "@/components/home/product-carousel";
import { SelfHostStopwatch } from "@/components/home/self-host-stopwatch";
import { ProductCards } from "@/components/home/product-cards";
import { AgentTiles } from "@/components/home/agent-tiles";
import { ContributorWall } from "@/components/home/contributor-wall";
import { CloudHosting } from "@/components/home/cloud-hosting";
import { HomeFaq } from "@/components/home/home-faq";
import { BandOrnaments, TopShade } from "@/components/band-decor";
import { DISCORD_URL, GITHUB_URL } from "@/lib/links";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const SITE_URL = "https://tracewayapp.com";
const TITLE = "Traceway | Open-Source OpenTelemetry Observability & Error Tracking";
const DESCRIPTION =
  "Open-source OpenTelemetry observability for errors, logs, traces, metrics, AI tracing and session replay. Self-host in one MIT container, or run on Traceway Cloud.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

// Structured data for search engines: who makes Traceway, the site, and the product with its two
// public Cloud plans (website/components/pricing-plans.tsx) and its license.
const STRUCTURED_DATA = {
  "@context": "https://schema.org",
  "@graph": [
    {
      "@type": "Organization",
      "@id": `${SITE_URL}/#organization`,
      name: "Traceway",
      url: `${SITE_URL}/`,
      logo: `${SITE_URL}/icon-512.png`,
      sameAs: [GITHUB_URL, DISCORD_URL],
    },
    {
      "@type": "WebSite",
      "@id": `${SITE_URL}/#website`,
      url: `${SITE_URL}/`,
      name: "Traceway",
      publisher: { "@id": `${SITE_URL}/#organization` },
    },
    {
      "@type": "SoftwareApplication",
      "@id": `${SITE_URL}/#software`,
      name: "Traceway",
      description: DESCRIPTION,
      url: `${SITE_URL}/`,
      applicationCategory: "DeveloperApplication",
      operatingSystem: "Linux, macOS, Windows (Docker)",
      license: "https://opensource.org/licenses/MIT",
      codeRepository: GITHUB_URL,
      publisher: { "@id": `${SITE_URL}/#organization` },
      offers: [
        { "@type": "Offer", name: "Traceway Cloud Starter", price: "0", priceCurrency: "USD", url: `${SITE_URL}/cloud` },
        { "@type": "Offer", name: "Traceway Cloud Premium", price: "24.99", priceCurrency: "USD", url: `${SITE_URL}/cloud` },
      ],
    },
  ],
};

export default function Home() {
  return (
    <main className="relative">
      <script
        type="application/ld+json"
        dangerouslySetInnerHTML={{ __html: JSON.stringify(STRUCTURED_DATA).replace(/</g, "\\u003c") }}
      />

      {/* Identical gradient stops keep Chromium painting every tile the same way.
          Solid-color tiles can appear darker on color-managed displays. */}
      <div className="bg-ink-0 bg-linear-to-b from-ink-0 to-ink-0">
        <HomeHero />

        <section className="overflow-x-clip pt-8 pb-24 md:pb-28" aria-label="Product screens">
          <div className="wrap">
            <ProductCarousel />
          </div>
        </section>
      </div>

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <BandOrnaments />
          <SelfHostStopwatch />
        </div>
        <ProductCards />
        <AgentTiles />
        <ContributorWall />
        <CloudHosting />
      </div>

      <CobaltCall
        title={
          <>
            Pick a name <em>and cancel it.</em>
          </>
        }
        description="On a 30-minute call we walk through the Traceway page behind each tool you run today."
      />

      <HomeFaq />
    </main>
  );
}
