import type { Metadata } from "next";
import { ArrowRight, Check } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { CobaltCall } from "@/components/cobalt-call";
import { FaqList } from "@/components/faq-list";
import { SectionHead } from "@/components/section-head";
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

const STEPS = [
  { title: "Intro call", what: "30 minutes on your stack. You leave with a quote." },
  { title: "Analysis", what: "We map your architecture and how you handle incidents." },
  { title: "Plan", what: "What to cover first, who gets paged, where it runs." },
  { title: "Rollout", what: "We work alongside your team until it’s running." },
];

const CALL_POINTS = ["We go through your stack.", "You leave with a quote for the project.", "Everything after it runs under NDA."];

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

function BookingCard() {
  return (
    <div className="band-light rounded-[16px] p-7 shadow-[0_30px_80px_rgba(0,0,0,0.45)] md:p-8">
      <h2 className="text-[24px] font-semibold leading-tight tracking-tight text-[color:var(--fg-0)]">
        Start with a 30-minute call
      </h2>
      <p className="mt-1 text-[14px] text-[color:var(--fg-2)]">with the people who build Traceway</p>
      <ul className="mt-5 grid gap-2.5">
        {CALL_POINTS.map((point) => (
          <li key={point} className="grid grid-cols-[20px_1fr] gap-2.5 text-[16px] leading-snug text-[color:var(--fg-1)]">
            <Check className="mt-0.5 h-[18px] w-[18px] text-[color:var(--ok)]" strokeWidth={2.5} aria-hidden />
            <span>{point}</span>
          </li>
        ))}
      </ul>
      <div className="mt-5 flex justify-between gap-4 border-t border-[color:var(--hair-2)] pt-4 text-[15px] text-[color:var(--fg-1)]">
        <span>One project, 30 to 60 days</span>
        <b className="font-semibold text-[color:var(--fg-0)]">Scoped to you</b>
      </div>
      <a
        href={pricing.bookingUrl}
        target="_blank"
        rel="noopener noreferrer"
        className="btn mt-6 bg-[color:var(--cobalt)] text-white hover:bg-[#1a43c2]"
      >
        Book a 30-minute call <ArrowRight className="h-4 w-4" />
      </a>
    </div>
  );
}

// What each consulting step leaves you with, drawn as a small card under it.
function StepCard({ index }: { index: number }) {
  const rows = [
    null,
    ["Your architecture", "Your incident process"],
    ["What to cover first", "Who gets paged", "Where it runs"],
    null,
  ][index];
  return (
    <div className="rounded-[16px] border border-[color:var(--hair)] bg-[color:var(--ink-0)] p-3 shadow-[0_16px_40px_rgba(10,14,24,0.08)]">
      {index === 0 ? (
        <div className="rounded-[10px] border-2 border-[color:var(--blue-deep)] bg-[#e4eafc] p-3.5 text-[15px] leading-snug">
          <b className="font-semibold text-[color:var(--fg-0)]">A 30-minute call</b>
          <br />
          <span className="text-[color:var(--fg-1)]">with the people who build Traceway</span>
        </div>
      ) : rows ? (
        <ul className="rounded-[10px] border border-[color:var(--hair-2)] text-[15px] text-[color:var(--fg-0)]">
          {rows.map((row) => (
            <li key={row} className="border-b border-[color:var(--hair-2)] px-3.5 py-3 last:border-b-0">
              {row}
            </li>
          ))}
        </ul>
      ) : (
        <div className="flex items-center justify-between gap-2.5 rounded-[10px] border border-[color:var(--hair-2)] p-3.5 text-[15px] text-[color:var(--fg-0)]">
          <span>Side by side</span>
          <span className="rounded-full bg-[#e3f6ee] px-2.5 py-1 font-mono text-[12px] text-[#0a7a55]">under NDA</span>
        </div>
      )}
    </div>
  );
}

function RolloutSteps() {
  return (
    <ol className="step-row">
      {STEPS.map((step, index) => (
        <li key={step.title} className="step-row-item">
          {index > 0 && (
            <>
              <svg className="step-row-arrow step-row-arrow-curve" viewBox="0 0 56 40" aria-hidden="true">
                <path d="M3 30C14 4 38 2 50 20" />
                <path d="M39 16 51 22 53 9" />
              </svg>
              <svg className="step-row-arrow step-row-arrow-down" viewBox="0 0 16 30" aria-hidden="true">
                <path d="M8 1v27" />
                <path d="M2.5 22.5 8 28.5l5.5-6" />
              </svg>
            </>
          )}
          <p className="text-[18px] leading-snug">
            <b className="font-semibold text-[color:var(--fg-0)]">{step.title}</b>
            <br />
            <span className="text-[16px] text-[color:var(--fg-2)]">{step.what}</span>
          </p>
          <StepCard index={index} />
        </li>
      ))}
    </ol>
  );
}

// Self-hosted on white, Cloud on black: one row per job a self-hosting team takes on.
function ChoreTable() {
  return (
    <div>
      <div className="hidden md:grid md:grid-cols-[180px_minmax(0,1fr)_minmax(0,0.8fr)]">
        <span />
        <span className="rounded-tl-[16px] bg-white px-6 pt-5 pb-3 font-mono text-[13px] text-[color:var(--fg-2)]">
          When you self-host
        </span>
        <span className="rounded-tr-[16px] bg-[#0a0d14] px-6 pt-5 pb-3 font-mono text-[13px] text-[#9fb4ff]">
          On Traceway Cloud
        </span>
      </div>
      <ol className="grid gap-4 md:gap-0">
        {CHORES.map((chore, index) => {
          const last = index === CHORES.length - 1;
          return (
            <li
              key={chore.job}
              className="grid overflow-hidden rounded-[14px] md:grid-cols-[180px_minmax(0,1fr)_minmax(0,0.8fr)] md:overflow-visible md:rounded-none"
            >
              <h3 className="bg-white px-5 pt-4 text-[17px] font-semibold text-[color:var(--fg-0)] md:bg-transparent md:px-0 md:py-5">
                {chore.job}
              </h3>
              <a
                href={chore.href}
                target="_blank"
                rel="noopener noreferrer"
                className={cn(
                  "bg-white px-5 pt-1 pb-4 text-[16px] text-[color:var(--fg-1)] underline decoration-[color:var(--hair-2)] underline-offset-4 hover:decoration-[color:var(--fg-2)] md:border-t md:border-[color:var(--hair)] md:px-6 md:py-5",
                  last && "md:rounded-bl-[16px]",
                )}
              >
                {chore.selfHosted}
              </a>
              <p
                className={cn(
                  "flex items-center gap-2.5 bg-[#0a0d14] px-5 py-4 text-[16px] font-semibold text-white md:border-t md:border-white/10 md:px-6 md:py-5",
                  last && "md:rounded-br-[16px]",
                )}
              >
                <Check className="h-4 w-4 shrink-0 text-[#22e0a8]" strokeWidth={3} aria-hidden />
                {chore.cloud}
              </p>
            </li>
          );
        })}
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
      <section className="hero relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10 grid items-center gap-12 lg:grid-cols-[minmax(0,1.1fr)_minmax(0,1fr)] lg:gap-14">
          <h1 className="text-[clamp(48px,7.4vw,100px)] leading-[0.96] tracking-[-0.045em]">
            We roll Traceway out <em>with your team.</em>
          </h1>
          <BookingCard />
        </div>
      </section>

      <section id="offers" className="wrap pt-10 pb-24">
        <SectionHead
          title={
            <>
              Run it yourself, <em>or let us.</em>
            </>
          }
          description="Traceway is open source. Self-hosting costs nothing but your time."
        />
        <div className="grid items-stretch gap-5 lg:grid-cols-3">
          {OFFERS.map((offer) => (
            <OfferCard key={offer.name} offer={offer} />
          ))}
        </div>
      </section>

      <div className="band-light">
        <section id="consulting" className="wrap py-20 md:py-28">
          <SectionHead
            className="mb-14"
            title={
              <>
                Consulting goes from the first call to a running rollout <em>in 30 to 60 days.</em>
              </>
            }
          />
          <RolloutSteps />
        </section>
      </div>

      <div className="band-light" style={{ background: "var(--ink-2)" }}>
        <section id="self-hosted-vs-cloud" className="wrap py-20 md:py-28">
          <SectionHead
            title={
              <>
                Self-hosting is free. <em>Running it is a job.</em>
              </>
            }
          />
          <ChoreTable />
          <p className="mt-10 text-[17px] text-[color:var(--fg-1)]">
            Self-host when your data can’t leave your network, or when you want no ingest limits. Still don’t want the
            pager?{" "}
            <a href="#offers" className="font-semibold text-[color:var(--a2)] hover:underline">
              Dedicated DevOps
            </a>{" "}
            runs it in your cloud for {support}/mo.
          </p>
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
              structuredData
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
