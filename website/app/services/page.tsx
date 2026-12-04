import type { Metadata } from "next";
import { ArrowRight, Check } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { CobaltCall } from "@/components/cobalt-call";
import { FaqList } from "@/components/faq-list";
import { FeatureRow } from "@/components/feature-row";
import { SectionHead } from "@/components/section-head";
import { Terminal } from "@/components/terminal";
import { GITHUB_URL } from "@/lib/links";
import { money, servicesPricing as pricing } from "@/lib/services-pricing";
import { SITE_OPEN_GRAPH } from "@/lib/share";
import { cn } from "@/lib/utils";

const title = "Services · Traceway";
const description =
  "Self-host Traceway for free, or let us run it: Traceway Cloud, a consulting rollout, or dedicated DevOps inside your own cloud.";

export const metadata: Metadata = {
  title,
  description,
  alternates: { canonical: "/services" },
  openGraph: { ...SITE_OPEN_GRAPH, title, description, url: "/services" },
};

const REGISTER_URL = "https://cloud.tracewayapp.com/register";
const DOCS_URL = "https://docs.tracewayapp.com";

type Offer = {
  name: string;
  headline: string;
  items: string[];
  price: string;
  unit?: string;
  priceNote: string;
  cta: { label: string; href: string };
  featured?: boolean;
};

const OFFERS: Offer[] = [
  {
    name: "Traceway Cloud",
    headline: "We host it.",
    items: ["Nothing to install or run", "Set up by your coding agent", "No per-host or per-seat fees"],
    price: money(pricing.cloud.premium.monthly),
    unit: "/mo",
    priceNote: "Premium plan. Starter is free.",
    cta: { label: "Start free", href: REGISTER_URL },
  },
  {
    name: "Consulting",
    headline: "We roll it out with you.",
    items: ["Architecture and process review", "A rollout plan", "Hands-on help, under NDA"],
    price: "Scoped to you",
    priceNote: "One project, 30 to 60 days.",
    cta: { label: "Schedule a call", href: pricing.bookingUrl },
    featured: true,
  },
  {
    name: "Dedicated DevOps",
    headline: "We run it in your cloud.",
    items: ["We run your instance", "In your cloud, on your bill", "In your Slack, under NDA"],
    price: money(pricing.support.monthly),
    unit: "/mo",
    priceNote: `Optional. ${pricing.support.termMonths}-month contract.`,
    cta: { label: "Schedule a call", href: pricing.bookingUrl },
  },
];

// Each row is a job a self-hosting team takes on. The self-hosted line links to
// the page of our docs it comes from; keep the two in step.
type Chore = { job: string; selfHosted: string; href: string; cloud: string };

const CHORES: Chore[] = [
  {
    job: "Sizing",
    selfHosted: "Set memory limits or it gets OOM-killed.",
    href: `${DOCS_URL}/server/hardware-requirements`,
    cloud: "We do it.",
  },
  {
    job: "Scaling out",
    selfHosted: "SQLite and DuckDB run on one server only.",
    href: `${DOCS_URL}/server/minimal#running-more-than-one-instance`,
    cloud: "Already on ClickHouse.",
  },
  {
    job: "Upgrades",
    selfHosted: "Releases every week. Back up, migrate, keep a rollback.",
    href: `${DOCS_URL}/server/upgrade-v2-tables`,
    cloud: "We upgrade.",
  },
  {
    job: "Disk",
    selfHosted: "Trace tables never expire until you add a TTL.",
    href: `${DOCS_URL}/server/upgrade-v2-tables#retention-and-cleanup`,
    cloud: "Our problem.",
  },
  {
    job: "Downtime",
    selfHosted: "When Traceway is down, it can’t page you.",
    href: `${DOCS_URL}/server/capacity-monitoring`,
    cloud: "We watch it.",
  },
  {
    job: "Alerts",
    selfHosted: "Bring your own SMTP server and Twilio account.",
    href: `${DOCS_URL}/learn/on-call`,
    cloud: "Email included.",
  },
  {
    job: "Traffic spikes",
    selfHosted: "Scale ClickHouse, scale the backend, or add Kafka.",
    href: `${DOCS_URL}/server/capacity-monitoring`,
    cloud: "Our call.",
  },
];

const SELF_HOST_REASONS = [
  "Your data can’t leave your network.",
  "You want no ingest limits.",
];

const STEPS = [
  { title: "Intro call", what: "30 minutes on your stack. You leave with a quote." },
  { title: "Analysis", what: "We map your architecture and how you handle incidents." },
  { title: "Plan", what: "What to cover first, who gets paged, where it runs." },
  { title: "Rollout", what: "We work alongside your team until it’s running." },
];

function isExternal(href: string) {
  return href.startsWith("http");
}

function OfferCard({ offer }: { offer: Offer }) {
  return (
    <article
      className={cn(
        "flex flex-col rounded-[14px] border p-7 md:p-8",
        offer.featured
          ? "band-light border-transparent bg-[color:var(--ink-0)]"
          : "border-[color:var(--hair-2)] bg-[color:var(--ink-2)]",
      )}
    >
      <p className="text-[15px] font-semibold text-[color:var(--fg-2)]">{offer.name}</p>
      <h3 className="mt-2 text-[28px] font-semibold leading-tight tracking-tight text-[color:var(--fg-0)]">
        {offer.headline}
      </h3>

      <ul className="mt-6 grid gap-3 border-t border-[color:var(--hair-2)] pt-6">
        {offer.items.map((item) => (
          <li key={item} className="grid grid-cols-[20px_1fr] gap-2.5 text-[16px] leading-snug text-[color:var(--fg-0)]">
            <Check className="mt-0.5 h-[18px] w-[18px] text-[color:var(--ok)]" strokeWidth={2.5} aria-hidden />
            <span>{item}</span>
          </li>
        ))}
      </ul>

      <div className="mt-auto pt-8">
        <p className="text-[32px] font-semibold leading-none tracking-tight text-[color:var(--fg-0)]">
          {offer.price}
          {offer.unit ? <span className="text-[16px] font-normal tracking-normal text-[color:var(--fg-2)]">{offer.unit}</span> : null}
        </p>
        <p className="mt-2 text-[15px] text-[color:var(--fg-2)]">{offer.priceNote}</p>
        <a
          href={offer.cta.href}
          className={cn("btn mt-6 w-full justify-center", offer.featured ? "btn-primary" : "btn-ghost")}
          {...(isExternal(offer.cta.href) ? { target: "_blank", rel: "noopener noreferrer" } : {})}
        >
          {offer.cta.label}
          <ArrowRight className="h-4 w-4" />
        </a>
      </div>
    </article>
  );
}

function ChoreTable() {
  return (
    <div>
      <div className="hidden grid-cols-[180px_1fr_200px] gap-8 pb-3 text-[14px] font-semibold text-[color:var(--fg-2)] md:grid">
        <span />
        <span>Self-hosted</span>
        <span>Cloud</span>
      </div>
      <ol className="border-t border-[color:var(--hair-2)]">
        {CHORES.map((chore) => (
          <li
            key={chore.job}
            className="grid grid-cols-[1fr_auto] items-baseline gap-x-6 gap-y-1 border-b border-[color:var(--hair-2)] py-5 md:grid-cols-[180px_1fr_240px] md:gap-8"
          >
            <h3 className="text-[18px] font-semibold text-[color:var(--fg-0)]">{chore.job}</h3>
            <a
              href={chore.href}
              target="_blank"
              rel="noopener noreferrer"
              className="order-3 col-span-2 text-[17px] text-[color:var(--fg-1)] underline decoration-[color:var(--hair-2)] underline-offset-4 hover:decoration-[color:var(--fg-2)] md:order-none md:col-span-1"
            >
              {chore.selfHosted}
            </a>
            <p className="flex items-center gap-2 text-[17px] font-semibold text-[color:var(--fg-0)]">
              <Check className="h-[18px] w-[18px] shrink-0 text-[color:var(--ok)]" strokeWidth={2.5} aria-hidden />
              {chore.cloud}
            </p>
          </li>
        ))}
      </ol>
    </div>
  );
}

export default function ServicesPage() {
  const support = money(pricing.support.monthly);
  const term = pricing.support.termMonths;
  const premium = pricing.cloud.premium;
  const starter = pricing.cloud.starter;

  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1 className="max-w-4xl">
            Run it yourself, <em>or let us.</em>
          </h1>
          <p className="hero-sub">Traceway is open source. Self-hosting costs nothing but your time.</p>
        </div>
      </section>

      <section id="offers" className="wrap pb-20">
        <div className="grid items-stretch gap-5 lg:grid-cols-3">
          {OFFERS.map((offer) => (
            <OfferCard key={offer.name} offer={offer} />
          ))}
        </div>
      </section>

      <div className="band-light">
        <section id="self-hosted-vs-cloud" className="wrap pt-20 pb-10">
          <SectionHead
            title={
              <>
                Self-hosting is free. <em>Running it is a job.</em>
              </>
            }
          />
          <ChoreTable />
        </section>

        <section className="wrap">
          <FeatureRow
            title={
              <>
                Your .env file, <em>or our sign-up page.</em>
              </>
            }
            description="Self-hosted, you set all of this first. On Cloud, you sign up."
            cta={
              <a href={REGISTER_URL} target="_blank" rel="noopener noreferrer" className="btn btn-primary">
                Start on Cloud <ArrowRight className="h-4 w-4" />
              </a>
            }
          >
            <Terminal
              title=".env · self-hosted"
              lines={[
                { content: "JWT_SECRET=…" },
                { content: "DUCKDB_MEMORY_LIMIT=2GB" },
                { content: "DUCKDB_RETENTION_DAYS=30" },
                { content: "STORAGE_TYPE=s3" },
                { content: "S3_BUCKET=…  S3_REGION=…" },
                { content: "S3_ACCESS_KEY=…  S3_SECRET_KEY=…" },
                { content: "SMTP_ENABLED=true" },
                { content: "SMTP_HOST=…  SMTP_PORT=…  SMTP_FROM=…" },
                { content: "SMTP_USERNAME=…  SMTP_PASSWORD=…" },
                { content: "TWILIO_ACCOUNT_SID=…  TWILIO_AUTH_TOKEN=…" },
                { content: "MONITORING_TRACEWAY_URL=<token>@https://…" },
              ]}
            />
          </FeatureRow>
        </section>

        <section className="wrap pb-20">
          <SectionHead title="Self-host when:" className="mb-8" />
          <div className="grid gap-x-12 gap-y-4 md:grid-cols-3">
            {SELF_HOST_REASONS.map((reason) => (
              <p
                key={reason}
                className="border-t border-[color:var(--hair-2)] pt-5 text-[20px] font-semibold leading-snug text-[color:var(--fg-0)]"
              >
                {reason}
              </p>
            ))}
          </div>
          <p className="mt-10 text-[18px] text-[color:var(--fg-1)]">
            Still don’t want the pager?{" "}
            <a href="#offers" className="font-semibold text-[color:var(--a2)] hover:underline">
              Dedicated DevOps
            </a>{" "}
            runs it in your cloud for {support}/mo.
          </p>
        </section>

        <section className="wrap border-t border-[color:var(--hair)] py-16 md:py-24">
          <SectionHead title="Consulting: four steps, 30 to 60 days." className="mb-8" />
          <ol className="border-t border-[color:var(--hair-2)]">
            {STEPS.map((step, index) => (
              <li
                key={step.title}
                className="grid grid-cols-[40px_1fr] gap-x-3 gap-y-1 border-b border-[color:var(--hair-2)] py-5 md:grid-cols-[48px_180px_1fr] md:gap-6"
              >
                <span className="text-[20px] font-semibold text-[color:var(--fg-2)]">{index + 1}</span>
                <h3 className="text-[18px] font-semibold text-[color:var(--fg-0)]">{step.title}</h3>
                <p className="col-start-2 text-[17px] text-[color:var(--fg-1)] md:col-start-auto">{step.what}</p>
              </li>
            ))}
          </ol>
        </section>
      </div>

      <CobaltCall
        description="30 minutes. Bring your architecture, leave knowing what fits."
        links={[
          { label: "Start on Cloud", text: "cloud.tracewayapp.com", href: REGISTER_URL },
          { label: "Run it yourself", text: "github.com/tracewayapp/traceway", href: GITHUB_URL },
          { label: "Take the overview", text: "Traceway overview (PDF)", href: "/downloads/traceway-detect-and-fix.pdf" },
        ]}
      />

      <section className="wrap py-20">
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Quick Q&A" />
          <FaqList
            items={[
              {
                q: "What does Cloud cost?",
                a: `Starter is free: ${starter.exceptions} exceptions and ${starter.ingestGb} GB a month. Premium is ${money(premium.monthly)} a month for ${premium.exceptions} exceptions and ${premium.ingestGb} GB, plus optional overage at ${money(premium.overagePerGb)} per GB. No per-host or per-seat fees.`,
              },
              {
                q: "Is self-hosted Traceway missing anything?",
                a: "No. Same product, MIT-licensed.",
              },
              {
                q: "How much does consulting cost?",
                a: "It depends on your team and your architecture. Book a call and we’ll scope it.",
              },
              {
                q: "Do I need consulting to use Traceway?",
                a: "No. Your coding agent can set it up with our AI skills.",
              },
              {
                q: "Can I get Dedicated DevOps on Cloud?",
                a: `No need: on Cloud we run the infrastructure. Dedicated DevOps is ${support} a month on a ${term}-month contract, for teams that self-host.`,
              },
              {
                q: "Can I start on Cloud and get consulting later?",
                a: "Yes. Consulting works on Cloud and self-hosted.",
              },
            ]}
          />
        </div>
      </section>
    </main>
  );
}
