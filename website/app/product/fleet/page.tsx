import type { Metadata } from "next";

import { CobaltCall } from "@/components/cobalt-call";
import { FaqList } from "@/components/faq-list";
import { FaqStructuredData } from "@/components/faq-structured-data";
import { SectionHead } from "@/components/section-head";
import { FLEET_COBALT, FLEET_FAQ } from "@/components/fleet/fleet-content";
import { FleetHero } from "@/components/fleet/fleet-hero";
import { FleetShowcase } from "@/components/fleet/fleet-showcase";
import { FleetServers } from "@/components/fleet/fleet-servers";
import { FleetKubernetes } from "@/components/fleet/fleet-kubernetes";
import { FleetMonitors } from "@/components/fleet/fleet-monitors";
import { FleetSwitcher } from "@/components/fleet/fleet-switcher";
import { FleetClickThrough } from "@/components/fleet/fleet-click-through";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "Fleet Overview · Traceway";
const DESCRIPTION =
  "See every server, Kubernetes node, issue, monitor and open on-call page from all of your projects on one page, and cover a whole cluster with one manifest.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/fleet" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/fleet", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

// A centred hero over a tabbed showcase whose tabs are the section headings, then every
// section as a row with its bullets as the feature column.
export default function FleetPage() {
  return (
    <main className="relative">
      <FleetHero />
      <FleetShowcase />

      <div className="band-light">
        <FleetServers />
        <FleetKubernetes />
        <FleetMonitors />
        <FleetSwitcher />
        <FleetClickThrough />
      </div>

      <CobaltCall title={FLEET_COBALT.title} description={FLEET_COBALT.description} docsHref={FLEET_COBALT.docsHref} />

      <section className="wrap pt-10 pb-24">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title={FLEET_FAQ.title} />
          <div className="mt-4">
            <FaqList items={FLEET_FAQ.items} />
          </div>
        </div>
        <FaqStructuredData items={FLEET_FAQ.items} />
      </section>
    </main>
  );
}
