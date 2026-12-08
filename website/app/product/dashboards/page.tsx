import type { Metadata } from "next";
import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";

import { CobaltCall } from "@/components/cobalt-call";
import { BandOrnaments } from "@/components/band-decor";
import { DashboardsHero } from "@/components/dashboards/dashboards-hero";
import { PrDiff } from "@/components/dashboards/pr-diff";
import { ApplyToProjects } from "@/components/dashboards/apply-to-projects";
import { StackDefaults } from "@/components/dashboards/stack-defaults";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "Dashboards as Code · Traceway";
const DESCRIPTION =
  "Every Traceway dashboard is one JSON document: edit it in the UI, keep it in your repository, sync it from CI, apply it to every project and import Grafana dashboards.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/dashboards" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/dashboards", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

export default function DashboardsPage() {
  return (
    <main className="relative">
      <DashboardsHero />

      <div className="band-light">
        <div className="relative">
          <BandOrnaments />
          <PrDiff />
        </div>
        <ApplyToProjects />
        <StackDefaults />
      </div>

      <CobaltCall
        title="Fix it once for every project."
        description="Bring your projects to a 30-minute call and we will build the dashboard they share."
        docsHref="https://docs.tracewayapp.com/learn/dashboards"
      />

      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead
            align="center"
            title="Questions about dashboards as code"
          />
          <div className="mt-4">
            <FaqList
              items={[
                {
                  q: "What does the dashboard JSON look like?",
                  a: (
                    <>
                      <p>
                        A dashboard is one document with a{" "}
                        <code>schemaVersion</code>, a name, and a{" "}
                        <code>widgets</code> array. Each widget carries its
                        type (line chart, area, stacked area, bar, single
                        value, gauge, table) and one or more sources: a metric
                        name, an aggregation, optional tag filters, and an
                        optional group-by that splits the chart into one
                        series per tag value. Array order is display order.
                      </p>
                    </>
                  ),
                },
                {
                  q: "How do I sync dashboards from CI?",
                  a: (
                    <>
                      <p>
                        Export the dashboard once, commit the JSON to your
                        repo, and have CI post it to{" "}
                        <code>/api/dashboards/import</code> with{" "}
                        <code>{`"mode": "upsert"`}</code> and a personal access
                        token. Upsert matches dashboards by name, so the job
                        idempotent. Re-running it converges every
                        environment to the file in your repository.
                      </p>
                    </>
                  ),
                },
                {
                  q: "What happens when someone edits a dashboard in the UI?",
                  a: "The UI edits the exact same JSON document the API serves. There is no separate representation. If you treat your repo as the source of truth, the next CI upsert brings the dashboard back to the committed state; if you prefer UI-first, just export after editing and commit the result.",
                },
                {
                  q: "How faithful is the Grafana import?",
                  a: "Panels and Prometheus queries are converted on a best-effort basis, and every compromise is reported in the import dialog: rate() approximations, dropped regex matchers, unsupported panel types. You end up with a normal Traceway dashboard you can keep editing, never a black box.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
