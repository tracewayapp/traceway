"use client";

import { useEffect, useState } from "react";
import Image from "next/image";

type Slide = {
  src: string;
  width: number;
  height: number;
  alt: string;
  product: string;
};

const SLIDES: Slide[] = [
  {
    src: "/images/home/home-hero-issues.webp",
    width: 1800,
    height: 1180,
    alt: "Issues: exception groups with a trend line, event count and last seen time",
    product: "Issues",
  },
  {
    src: "/images/home/home-hero-overview.webp",
    width: 1800,
    height: 1180,
    alt: "Endpoints: total time per endpoint stacked over time, with calls, typical, slow and awful latency and a Critical impact badge",
    product: "Endpoints",
  },
  {
    src: "/images/home/span-explorer.webp",
    width: 1800,
    height: 1168,
    alt: "Span explorer: P50, P95 and P99 duration of one database query over time, above the matching spans",
    product: "Spans",
  },
  {
    src: "/images/home/trace-waterfall.webp",
    width: 1800,
    height: 1168,
    alt: "Trace waterfall: one checkout with 13 spans across four services, with the failed payment call marked in red",
    product: "Traces",
  },
  {
    src: "/images/home/metrics-application-dashboard.webp",
    width: 1800,
    height: 1299,
    alt: "Dashboards: Go runtime widgets for goroutines, heap objects, GC cycles, GC pause, CPU and memory",
    product: "Dashboards",
  },
  {
    src: "/images/home/rum-dashboard.webp",
    width: 1800,
    height: 1375,
    alt: "Web performance dashboard: LCP, INP and CLS at p75 and p95 with good, needs improvement and poor ratings",
    product: "RUM",
  },
  {
    src: "/images/home/monitors-list.webp",
    width: 1800,
    height: 1125,
    alt: "Monitors: HTTP and TCP checks with status, uptime, average latency and last run",
    product: "Monitors",
  },
  {
    src: "/images/home/slos-list.webp",
    width: 1800,
    height: 1125,
    alt: "SLOs: objectives with target, window, current SLI, error budget left, burn rate and status",
    product: "SLOs",
  },
];

const INTERVAL_MS = 6500;

// Where a slide sits relative to the front one: 0 is the front, 1 and -1 peek
// out on either side, 2 and -2 sit further back, the rest wait behind the front.
function placement(offset: number) {
  const abs = Math.abs(offset);
  const side = Math.sign(offset);
  if (abs === 0) return { transform: "translateX(-50%) scale(1)", zIndex: 40, opacity: 1, shadow: "0 32px 80px rgba(0, 0, 0, 0.6)" };
  if (abs === 1) return { transform: `translateX(calc(-50% + ${side * 12}%)) scale(0.9)`, zIndex: 30, opacity: 1, shadow: "0 16px 40px rgba(0, 0, 0, 0.45)" };
  if (abs === 2) return { transform: `translateX(calc(-50% + ${side * 21}%)) scale(0.8)`, zIndex: 20, opacity: 1, shadow: "none" };
  return { transform: "translateX(-50%) scale(0.72)", zIndex: 10, opacity: 0, shadow: "none" };
}

export function ProductCarousel() {
  const [front, setFront] = useState(0);
  const [paused, setPaused] = useState(false);
  const n = SLIDES.length;

  useEffect(() => {
    if (paused) return;
    if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) return;
    const timer = setInterval(() => setFront((i) => (i + 1) % n), INTERVAL_MS);
    return () => clearInterval(timer);
  }, [paused, front, n]);

  return (
    <div onMouseEnter={() => setPaused(true)} onMouseLeave={() => setPaused(false)} onFocus={() => setPaused(true)} onBlur={() => setPaused(false)}>
      <div className="relative mx-auto max-w-[1240px]">
        <div className="mx-auto w-[86%] md:w-[72%] aspect-[1600/1050]" />
        {SLIDES.map((slide, i) => {
          let offset = (i - front + n) % n;
          if (offset > n / 2) offset -= n;
          const p = placement(offset);
          const isFront = offset === 0;
          const isVisibleInDeck = Math.abs(offset) <= 2;
          const hiddenOnPhone = Math.abs(offset) === 2 ? "hidden md:block" : "";
          return (
            <button
              key={slide.src}
              type="button"
              onClick={() => setFront(i)}
              aria-label={isFront ? slide.alt : `Show ${slide.product}`}
              tabIndex={isFront || !isVisibleInDeck ? -1 : 0}
              aria-hidden={!isVisibleInDeck}
              className={`absolute left-1/2 top-0 w-[86%] md:w-[72%] aspect-[1600/1050] overflow-hidden rounded-[12px] border border-hair-2 bg-ink-1 ${hiddenOnPhone} ${isFront ? "cursor-default" : "cursor-pointer"}`}
              style={{
                transform: p.transform,
                zIndex: p.zIndex,
                opacity: p.opacity,
                boxShadow: p.shadow,
                transition: "transform 450ms cubic-bezier(0.4, 0, 0.2, 1), opacity 450ms ease, box-shadow 450ms ease",
              }}
            >
              {isVisibleInDeck && (
                <Image
                  src={slide.src}
                  alt={slide.alt}
                  width={slide.width}
                  height={slide.height}
                  sizes="(max-width: 767px) 86vw, min(72vw, 893px)"
                  priority={i === 0}
                  fetchPriority={i === 0 ? "high" : "low"}
                  className="absolute inset-0 h-full w-full object-cover object-top"
                />
              )}
            </button>
          );
        })}
      </div>

      <div className="mt-10 md:mt-12 overflow-x-auto">
        <ul className="mx-auto flex w-max min-w-full justify-start md:justify-center gap-1 px-1" role="tablist" aria-label="Product screens">
          {SLIDES.map((slide, i) => {
            const active = i === front;
            return (
              <li key={slide.src} role="presentation">
                <button
                  type="button"
                  role="tab"
                  aria-selected={active}
                  onClick={() => setFront(i)}
                  className="relative block whitespace-nowrap px-3.5 py-3 font-mono text-[14px] tracking-[0.02em] transition-colors hover:text-fg-1"
                  style={{ color: active ? "#ffffff" : "var(--fg-3)", fontWeight: active ? 700 : 500 }}
                >
                  {slide.product}
                  <span
                    aria-hidden
                    className="absolute inset-x-3.5 bottom-0 h-[2px] rounded-full transition-opacity"
                    style={{ background: "#ffffff", opacity: active ? 1 : 0 }}
                  />
                </button>
              </li>
            );
          })}
        </ul>
      </div>
    </div>
  );
}
