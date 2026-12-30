import type { Metadata } from "next";
import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { AuroraBackground } from "@/components/aurora-background";
import { PricingPlans } from "@/components/pricing-plans";
import { ComplianceStrip } from "@/components/compliance-strip";
import { CobaltCall } from "@/components/cobalt-call";
import { REPLACED_COUNT } from "@/components/home-variants/kit";
import { CostSlider } from "@/components/proposals/cloud/cost-slider";
import { WeRunThis } from "@/components/proposals/cloud/we-run-this";
import { CancelReceipt } from "@/components/proposals/cloud/cancel-receipt";

export const metadata: Metadata = {
  title: "Traceway Cloud Pricing and Plan Limits",
  description:
    "Compare Starter, Premium and Enterprise plans for hosted Traceway, including monthly data ingest, exceptions, team members, monitors and overage pricing.",
};

export default function CloudPage() {
  return (
    <main className="relative">
      <section
        className="hero hero-product relative isolate"
        data-proposal="cloud-hero"
        data-code="SITE"
        data-title="Plans under the headline"
      >
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="mx-auto flex max-w-3xl flex-col items-center pt-6 text-center">
            <h1>
              Pay for exceptions and data, <em>never for hosts or seats.</em>
            </h1>
            <p className="hero-sub mx-auto text-pretty">
              Traceway Cloud runs Traceway for you. Start on Starter and move to
              Premium when your volume grows.
            </p>
            <p className="mt-5 font-mono text-[13px] text-fg-3">
              You replace {REPLACED_COUNT} tools.
            </p>
          </div>
          <div className="mt-12 md:mt-14">
            <PricingPlans />
          </div>
        </div>
      </section>

      <div className="band-light">
        <CostSlider />
        <WeRunThis />
        <CancelReceipt />

        <section
          className="wrap py-20"
          data-proposal="cloud-compliance"
          data-code="SITE"
          data-title="SOC 2 and ISO 27001"
        >
          <SectionHead
            align="center"
            title={
              <>
                SOC 2 Type II and ISO 27001 audits{" "}
                <em>are underway for Cloud.</em>
              </>
            }
            description="Cloud runs on AWS with your data encrypted at rest, and we share the current audit status under NDA."
          />
          <div className="mx-auto mt-2 max-w-2xl">
            <ComplianceStrip />
          </div>
        </section>
      </div>

      <div data-proposal="cloud-call" data-code="C01" data-title="Book a call">
        <CobaltCall
          title="Cancel one subscription this month."
          description="Bring your current bills to a 30-minute call and we will show you which tools Traceway replaces first."
          docsHref="https://docs.tracewayapp.com/client"
        />
      </div>

      <section
        className="wrap pt-16 pb-24"
        data-proposal="cloud-faq"
        data-code="SITE"
        data-title="Questions about Cloud"
      >
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Questions about Traceway Cloud" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "What counts toward my limits?",
                  a: "Exceptions and the data you ingest (logs, traces and metrics) count, and nothing is charged per host or per seat.",
                },
                {
                  q: "What happens when I reach a limit?",
                  a: "The dashboard warns you at 80%. At the limit, new data for that meter is paused until your next billing period or until you upgrade. On Premium you can turn on overages and keep ingesting data at $0.25 per GB.",
                },
                {
                  q: "How does Enterprise pricing work?",
                  a: "It is a custom plan. Tell us your volume and we size the limits and the price to it, billed monthly or annually.",
                },
                {
                  q: "Can I cancel anytime?",
                  a: "Yes. Cancel from your billing settings and the plan stays active until the end of the period you paid for.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
