import { FaqList } from "@/components/faq-list";
import { FaqStructuredData, type FaqEntry } from "@/components/faq-structured-data";
import { AiCanSeeCard } from "@/components/ai-can-see-card";
import { AI_CAN_SEE_FAQ } from "@/lib/ai-can-see";
import { money, servicesPricing as pricing } from "@/lib/services-pricing";

const { starter, premium } = pricing.cloud;

// Answers taken from /product/dashboards, which says more about both.
const PRODUCT_FAQ: FaqEntry[] = [
  {
    q: "Can Grafana query Traceway, and can I write PromQL?",
    a: "Yes. Every project answers the Prometheus query API, so Grafana adds Traceway as a Prometheus data source with a read-only token, and Traceway dashboard widgets take PromQL too. Metrics still arrive over OpenTelemetry.",
  },
  {
    q: "Is the Traceway dashboard available in Chinese?",
    a: "Yes. The dashboard comes in English and Simplified Chinese (简体中文). Each person picks a language on the sign-in page or under Account, Preferences, and it follows their account to every browser.",
  },
];

// Answers taken from /cloud, /services and the homepage's own sections, so the FAQ says nothing they don't.
const HOSTING_FAQ: FaqEntry[] = [
  {
    q: "Can I self-host Traceway?",
    a: "Yes. Traceway is open source and MIT licensed, and every feature works the same when you run it yourself, with no license cost. One container carries the dashboard, the API and DuckDB, so a single docker run starts it.",
  },
  {
    q: "What is Traceway Cloud?",
    a: `It is the same open-source Traceway, and we run the infrastructure behind it. Starter is free: ${starter.exceptions} exceptions and ${starter.ingestGb} GB a month. Premium is ${money(premium.monthly)} a month for ${premium.exceptions} exceptions and ${premium.ingestGb} GB, plus optional overage at ${money(premium.overagePerGb)} per GB. No per-host or per-seat fees.`,
  },
  {
    q: "Is self-hosted Traceway missing anything compared to Cloud?",
    a: "No. Same product, MIT-licensed.",
  },
  {
    q: "Can I cancel Traceway Cloud anytime?",
    a: "Yes. Cancel from your billing settings and the plan stays active until the end of the period you paid for.",
  },
];

const ITEMS = [...AI_CAN_SEE_FAQ, ...PRODUCT_FAQ, ...HOSTING_FAQ];

// The questions people ask before they try Traceway, with FAQPage structured data for search.
export function HomeFaq() {
  return (
    <section className="wrap pt-20 pb-24 md:pt-24">
      <div className="grid gap-8 md:grid-cols-[minmax(0,4fr)_minmax(0,7fr)] md:gap-16">
        <div>
          <h2>Questions</h2>
          <AiCanSeeCard className="mt-8" />
        </div>
        <FaqList items={ITEMS} />
      </div>
      <FaqStructuredData items={ITEMS} />
    </section>
  );
}
