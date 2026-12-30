"use client";

import { useRef, useState, type KeyboardEvent, type ReactNode } from "react";
import Image from "next/image";

export type ShowcaseSlide = {
  key: string;
  grey: string;
  ink: string;
  line: string;
  image: { src: string; width: number; height: number; alt: string } | null;
};

const STEP_MS = 8000;

export function FleetShowcaseClient({ slides, terminal }: { slides: ShowcaseSlide[]; terminal: ReactNode }) {
  const [active, setActive] = useState(0);
  const [hovered, setHovered] = useState(false);
  const [focused, setFocused] = useState(false);
  const tabs = useRef<(HTMLButtonElement | null)[]>([]);
  const paused = hovered || focused;
  const current = slides[active];

  function select(i: number) {
    setActive(i);
    tabs.current[i]?.focus();
  }

  function onKeyDown(e: KeyboardEvent<HTMLButtonElement>, i: number) {
    const last = slides.length - 1;
    if (e.key === "ArrowRight") {
      e.preventDefault();
      select(i === last ? 0 : i + 1);
    } else if (e.key === "ArrowLeft") {
      e.preventDefault();
      select(i === 0 ? last : i - 1);
    } else if (e.key === "Home") {
      e.preventDefault();
      select(0);
    } else if (e.key === "End") {
      e.preventDefault();
      select(last);
    }
  }

  return (
    <div
      className="overflow-hidden rounded-[16px]"
      style={{ border: "1px solid var(--hair-2)", background: "var(--ink-1)", boxShadow: "0 32px 96px rgba(0, 0, 0, 0.55)" }}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
      onFocus={() => setFocused(true)}
      onBlur={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget as Node | null)) setFocused(false);
      }}
    >
      <style>{`
        @keyframes fleet-fill { from { transform: scaleX(0); } to { transform: scaleX(1); } }
        .fleet-fill { transform-origin: left center; animation-name: fleet-fill; animation-timing-function: linear; animation-fill-mode: forwards; }
        .fleet-tabs { scrollbar-width: none; }
        .fleet-tabs::-webkit-scrollbar { display: none; }
        @media (prefers-reduced-motion: reduce) { .fleet-fill { animation: none; transform: scaleX(1); } }
      `}</style>

      <div
        role="tablist"
        aria-label="Sections of the organization overview"
        className="fleet-tabs flex overflow-x-auto md:grid md:grid-cols-5 md:overflow-visible"
        style={{ borderBottom: "1px solid var(--hair-2)" }}
      >
        {slides.map((s, i) => {
          const on = i === active;
          return (
            <button
              key={s.key}
              ref={(el) => {
                tabs.current[i] = el;
              }}
              type="button"
              role="tab"
              id={`fleet-tab-${s.key}`}
              aria-selected={on}
              aria-controls="fleet-panel"
              tabIndex={on ? 0 : -1}
              onClick={() => setActive(i)}
              onKeyDown={(e) => onKeyDown(e, i)}
              className="relative w-[46%] shrink-0 px-4 py-3.5 text-left transition-colors md:w-auto md:min-w-0 md:px-5 md:py-4"
              style={{ borderLeft: i === 0 ? undefined : "1px solid var(--hair)", background: on ? "var(--ink-2)" : "transparent" }}
            >
              <span aria-hidden className="absolute inset-x-0 top-0 h-[2px] overflow-hidden">
                {on ? (
                  <span
                    key={`${s.key}-${active}`}
                    className="fleet-fill block h-full w-full"
                    style={{
                      background: "var(--cobalt)",
                      animationDuration: `${STEP_MS}ms`,
                      animationPlayState: paused ? "paused" : "running",
                    }}
                    onAnimationEnd={() => setActive((a) => (a + 1) % slides.length)}
                  />
                ) : null}
              </span>
              <span className="block truncate text-[12.5px]" style={{ color: on ? "var(--fg-2)" : "var(--fg-3)" }}>
                {s.grey}
              </span>
              <span
                className="mt-0.5 block text-[14px] font-semibold leading-snug"
                style={{ color: on ? "var(--fg-0)" : "var(--fg-2)" }}
              >
                {s.ink}
              </span>
            </button>
          );
        })}
      </div>

      <div id="fleet-panel" role="tabpanel" aria-labelledby={`fleet-tab-${current.key}`}>
        <div
          className={`relative ${current.image ? "aspect-[1440/944]" : "md:aspect-[1440/944]"}`}
          style={{ background: "#05070c" }}
        >
          {slides.map((s, i) =>
            s.image ? (
              <Image
                key={s.key}
                src={s.image.src}
                alt={i === active ? s.image.alt : ""}
                aria-hidden={i !== active}
                width={s.image.width}
                height={s.image.height}
                priority={i === 0}
                sizes="(min-width: 1240px) 1184px, 100vw"
                className="absolute inset-0 h-full w-full object-cover transition-opacity duration-300"
                style={{ opacity: i === active ? 1 : 0, objectPosition: "left top" }}
              />
            ) : null,
          )}
          {current.image ? null : (
            <div className="relative flex items-center justify-center p-3 md:absolute md:inset-0 md:overflow-hidden md:p-6 lg:p-10">
              {terminal}
            </div>
          )}
        </div>
        <p className="px-5 py-4 text-[14.5px] leading-relaxed text-fg-1 md:px-6 md:text-[15.5px]" style={{ borderTop: "1px solid var(--hair-2)" }}>
          {current.line}
        </p>
      </div>
    </div>
  );
}
