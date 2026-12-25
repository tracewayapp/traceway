import Image from "next/image";

type Card = { src: string; width: number; height: number; alt: string; fit?: "contain" };

const ROW_A: Card[] = [
  { src: "/images/marquee/home-hero-issues.webp", width: 900, height: 590, alt: "Issues grouped by exception with trends" },
  { src: "/images/marquee/performance-endpoints-impact-table.webp", width: 900, height: 564, alt: "Endpoints ranked by impact" },
  { src: "/images/marquee/span-explorer.webp", width: 900, height: 584, alt: "Span explorer with P50, P95 and P99 over time" },
  { src: "/images/marquee/trace-waterfall.webp", width: 900, height: 584, alt: "A checkout trace across four services with a failed payment call" },
  { src: "/images/marquee/dashboards-page.webp", width: 900, height: 563, alt: "A Go runtime dashboard" },
  { src: "/images/marquee/monitors-list.webp", width: 900, height: 563, alt: "Monitors with uptime and latency" },
  { src: "/images/marquee/oncall-schedule.webp", width: 900, height: 429, alt: "An on-call schedule for the week", fit: "contain" },
];

const ROW_B: Card[] = [
  { src: "/images/marquee/slos-list.webp", width: 900, height: 563, alt: "SLOs with error budget and burn rate" },
  { src: "/images/marquee/rum-slow-sessions.webp", width: 900, height: 688, alt: "Web performance dashboard with LCP, INP and CLS" },
  { src: "/images/marquee/organization-overview.webp", width: 900, height: 1121, alt: "Servers of a Kubernetes cluster with CPU, memory and disk" },
  { src: "/images/marquee/span-latency.webp", width: 900, height: 584, alt: "Span duration distribution with P50 and P95 marked" },
  { src: "/images/marquee/oncall-pages.webp", width: 900, height: 420, alt: "Open on-call pages with severity, escalation level and status", fit: "contain" },
  { src: "/images/marquee/monitors-detail.webp", width: 900, height: 563, alt: "A monitor with uptime, latency and run history" },
  { src: "/images/marquee/slos-detail.webp", width: 900, height: 563, alt: "An SLO with its SLI and error budget charts" },
];

const CSS = `
.marquee-row { overflow: hidden; }
.marquee-track {
  display: flex;
  width: max-content;
  gap: 20px;
  padding-right: 20px;
  animation: marquee-left 110s linear infinite;
}
.marquee-row-b .marquee-track { animation-name: marquee-right; animation-duration: 130s; }
.marquee-row:hover .marquee-track { animation-play-state: paused; }
.marquee-card { width: 270px; }
@media (min-width: 768px) { .marquee-card { width: 440px; } }
@keyframes marquee-left { from { transform: translateX(0); } to { transform: translateX(-50%); } }
@keyframes marquee-right { from { transform: translateX(-50%); } to { transform: translateX(0); } }
@media (prefers-reduced-motion: reduce) {
  .marquee-track { animation: none; }
  .marquee-row-b .marquee-track { transform: translateX(-12%); }
}
`;

function Row({ cards, className }: { cards: Card[]; className: string }) {
  // The cards are drawn twice so the loop has no seam; the copy is hidden from assistive tech.
  const loop = [...cards, ...cards];
  return (
    <div className={`marquee-row ${className}`}>
      <div className="marquee-track">
        {loop.map((c, i) => {
          const copy = i >= cards.length;
          return (
            <div
              key={`${c.src}-${i}`}
              aria-hidden={copy}
              className="marquee-card relative aspect-[16/10] shrink-0 overflow-hidden rounded-[12px] border border-hair-2 bg-ink-1"
              style={{ boxShadow: "0 18px 48px rgba(0, 0, 0, 0.45)" }}
            >
              <Image
                src={c.src}
                alt={copy ? "" : c.alt}
                width={c.width}
                height={c.height}
                sizes="(max-width: 767px) 270px, 440px"
                className={`absolute inset-0 h-full w-full ${c.fit === "contain" ? "object-contain p-3" : "object-cover object-top"}`}
              />
            </div>
          );
        })}
      </div>
    </div>
  );
}

export function ProductMarquee() {
  return (
    <div className="relative overflow-hidden">
      <style>{CSS}</style>
      <div className="flex flex-col gap-5 py-4">
        <Row cards={ROW_A} className="marquee-row-a" />
        <Row cards={ROW_B} className="marquee-row-b" />
      </div>
    </div>
  );
}
