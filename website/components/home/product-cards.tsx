import Link from "next/link";
import Image from "next/image";

import { ALL_REPLACED_TOOLS, REPLACED_COUNT } from "@/lib/home-facts";

type Card = {
  title: string;
  replaces: string;
  href: string;
  src: string;
  width: number;
  height: number;
  alt: string;
};

const CARDS: Card[] = [
  { title: "Logs", replaces: "ELK Stack", href: "/product/logs", src: "/images/home/card-logs.webp", width: 1000, height: 656,
    alt: "The Logs page in light mode: log volume by severity over time, a search bar with filters, and the log lines with their service and trace" },
  { title: "Traces", replaces: "Dash0", href: "/product/traces", src: "/images/home/card-traces.webp", width: 1000, height: 656,
    alt: "A trace in light mode: the span waterfall across two services with the failed spans in red and the selected span's attributes beside it" },
  { title: "Endpoints", replaces: "Datadog", href: "/product/observability", src: "/images/home/card-endpoints.webp", width: 1000, height: 656,
    alt: "The Endpoints page in light mode: total time per endpoint over 24 hours and a table of calls, typical, slow and awful latency with an impact rating" },
  { title: "Exceptions", replaces: "Sentry", href: "/product/stack-traces", src: "/images/home/card-exceptions.webp", width: 1000, height: 656,
    alt: "The Issues page in light mode: exception groups from every project with their trend, event count and when they were last seen" },
  { title: "Session replay", replaces: "LogRocket · PostHog", href: "/product/session-replay", src: "/images/home/card-session-replay.webp", width: 1000, height: 656,
    alt: "The Sessions page in light mode: recorded browser sessions with their user, the rule that recorded them, duration and version" },
  { title: "Web Vitals", replaces: "SpeedCurve", href: "/product/rum", src: "/images/home/card-web-vitals.webp", width: 1000, height: 656,
    alt: "The Web Performance dashboard in light mode: Largest Contentful Paint, Interaction to Next Paint and Cumulative Layout Shift with their good, needs improvement and poor ratings" },
  { title: "Dashboards", replaces: "Grafana Cloud", href: "/product/dashboards", src: "/images/home/card-dashboards.webp", width: 1000, height: 656,
    alt: "A Checkout dashboard in light mode with orders per second, payment latency p95 and peak queue depth" },
  { title: "Status pages", replaces: "Statuspage", href: "/product/monitors", src: "/images/home/card-status-pages.webp", width: 1000, height: 656,
    alt: "A public status page in light mode with 90 days of uptime per service and the past incidents below" },
  { title: "AI tracing", replaces: "Langfuse", href: "/product/ai-tracing", src: "/images/home/card-ai-tracing.webp", width: 1000, height: 656,
    alt: "The AI Conversations page in light mode: conversations with their user, turns, tools, models, cost and flagged terms" },
];

const ROW_CSS = `
.product-cards-row {
  --product-cards-inset: max(20px, calc((100% - 1240px) / 2 + 28px));
  padding-inline: var(--product-cards-inset);
  scroll-padding-inline: var(--product-cards-inset);
  scroll-snap-type: x mandatory;
  overflow-x: auto;
  overscroll-behavior-x: contain;
  scrollbar-width: thin;
  scrollbar-color: var(--hair-2) transparent;
}
.product-cards-card { scroll-snap-align: start; width: 280px; }
@media (min-width: 768px) { .product-cards-card { width: 360px; } }
`;

// A horizontal row of product cards, each a screenshot that links to its product page and
// names the tool it replaces; the full list of replaced tools closes the section.
export function ProductCards() {
  return (
    <>
    <style>{ROW_CSS}</style>
    <section className="py-20 md:py-28">
      <div className="wrap">
        <h2 className="max-w-[18ch]">
          Each of these <em>used to be a separate tool.</em>
        </h2>
      </div>

      <ul className="product-cards-row mt-12 flex gap-5 pb-6" aria-label="Traceway products and the tools they replace">
        {CARDS.map((card) => (
          <li key={card.title} className="product-cards-card shrink-0">
            <Link href={card.href} className="group block">
              <div
                className="relative aspect-[1440/944] overflow-hidden rounded-[12px] bg-white"
                style={{ border: "1px solid var(--hair)", boxShadow: "0 14px 36px rgba(15, 23, 42, 0.12)" }}
              >
                <Image
                  src={card.src}
                  alt={card.alt}
                  width={card.width}
                  height={card.height}
                  sizes="(max-width: 767px) 280px, 360px"
                  className="absolute inset-0 h-full w-full object-cover object-top transition-transform duration-500 group-hover:scale-[1.03]"
                />
              </div>
              <h3 className="mt-4 text-[17px] font-semibold leading-snug tracking-[-0.01em] text-fg-0">{card.title}</h3>
              <p className="mt-1 font-mono text-[12px] text-fg-3">Replaces {card.replaces}</p>
            </Link>
          </li>
        ))}
      </ul>

      <div className="wrap">
        <p className="mt-6 max-w-[760px] font-mono text-[12px] leading-[1.8] text-fg-3">
          <span className="text-fg-0">All {REPLACED_COUNT}:</span> {ALL_REPLACED_TOOLS.join(" · ")}
        </p>
      </div>
    </section>
    </>
  );
}
