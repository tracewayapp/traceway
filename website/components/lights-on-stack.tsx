"use client";

import { useEffect, useRef, useState } from "react";
import Image from "next/image";

// Bottom layer first, so the last one sits on top of the stack.
const LAYERS = [
  {
    src: "/images/home/metrics-application-dashboard.webp",
    alt: "Dashboards: Go runtime widgets",
  },
  {
    src: "/images/home/trace-waterfall.webp",
    alt: "Trace waterfall across four services",
  },
  {
    src: "/images/home/span-explorer.webp",
    alt: "Span explorer with P50, P95 and P99 over time",
  },
  {
    src: "/images/home/home-hero-overview.webp",
    alt: "Endpoints: total time per endpoint",
  },
  {
    src: "/images/home/home-hero-issues.webp",
    alt: "Issues: exception groups with trend lines",
  },
];

const MAX_STRETCH = 70;
const TOGGLE_AT = 34;

// A pull cord that switches the section's light: drag it down past TOGGLE_AT (or click it, or
// press Enter on it). The stretch and sway are a damped spring, written to CSS variables.
function PullCord({ on, onToggle }: { on: boolean; onToggle: () => void }) {
  const cordRef = useRef<HTMLDivElement>(null);
  const state = useRef({
    pull: 0,
    sway: 0,
    vp: 0,
    vs: 0,
    raf: 0,
    drag: null as null | { x: number; y: number; max: number },
    suppressClick: false,
  });

  useEffect(() => {
    const s = state.current;
    return () => cancelAnimationFrame(s.raf);
  }, []);

  const apply = () => {
    const s = state.current;
    cordRef.current?.style.setProperty("--pull", `${s.pull.toFixed(1)}px`);
    cordRef.current?.style.setProperty("--sway", `${s.sway.toFixed(2)}deg`);
  };

  const springBack = (kick: number) => {
    const s = state.current;
    if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      s.pull = s.sway = 0;
      apply();
      return;
    }
    s.vp = kick;
    cancelAnimationFrame(s.raf);
    const step = () => {
      s.vp = (s.vp - s.pull * 0.12) * 0.84;
      s.pull += s.vp;
      s.vs = (s.vs - s.sway * 0.072) * 0.9;
      s.sway += s.vs;
      apply();
      if (
        Math.abs(s.pull) + Math.abs(s.vp) + Math.abs(s.sway) + Math.abs(s.vs) >
        0.05
      )
        s.raf = requestAnimationFrame(step);
      else {
        s.pull = s.sway = s.vp = s.vs = 0;
        apply();
      }
    };
    s.raf = requestAnimationFrame(step);
  };

  const tug = () => {
    const s = state.current;
    s.pull = 26;
    s.sway = (Math.random() - 0.5) * 8;
    s.vs = 0;
    apply();
    springBack(-4);
  };

  return (
    <div ref={cordRef} className="lights-cord">
      <span className="lights-cord-links" />
      <button
        type="button"
        className="lights-cord-handle"
        aria-pressed={on}
        aria-label={
          on
            ? "Pull the cord to turn the lights off"
            : "Pull the cord to turn the lights on"
        }
        onPointerDown={(e) => {
          e.preventDefault();
          e.currentTarget.setPointerCapture(e.pointerId);
          cancelAnimationFrame(state.current.raf);
          state.current.drag = { x: e.clientX, y: e.clientY, max: 0 };
        }}
        onPointerMove={(e) => {
          const s = state.current;
          if (!s.drag) return;
          const dy = Math.max(0, e.clientY - s.drag.y);
          s.pull = MAX_STRETCH * (1 - Math.exp(-dy / MAX_STRETCH));
          s.sway = Math.max(
            -14,
            Math.min(
              14,
              (-Math.atan2(e.clientX - s.drag.x, 140 + s.pull) * 180) / Math.PI,
            ),
          );
          s.drag.max = Math.max(s.drag.max, dy);
          apply();
        }}
        onPointerUp={() => {
          const s = state.current;
          if (!s.drag) return;
          const moved = s.drag.max;
          s.drag = null;
          s.suppressClick = true;
          if (moved > TOGGLE_AT || moved < 5) onToggle();
          if (moved < 5) tug();
          else springBack(-4);
        }}
        onPointerCancel={() => {
          state.current.drag = null;
          springBack(0);
        }}
        onClick={() => {
          if (state.current.suppressClick) {
            state.current.suppressClick = false;
            return;
          }
          onToggle();
          tug();
        }}
      />
      <span className="lights-cord-cap">{on ? "On" : "Pull"}</span>
    </div>
  );
}

function Bulb() {
  return (
    <svg viewBox="0 0 60 92" className="lights-bulb" aria-hidden>
      <path
        className="glass"
        d="M30 3C15.6 3 5 14 5 28c0 9.6 5 15.6 9.4 20.6 3.3 3.8 5.6 7 5.6 11.4V64h20v-4c0-4.4 2.3-7.6 5.6-11.4C50 43.6 55 37.6 55 28 55 14 44.4 3 30 3z"
      />
      <path className="filament" d="M23 62V44l3-6 4 6 4-6 3 6v18" />
      <rect className="neck" x="19" y="64" width="22" height="18" rx="3" />
      <path className="thread" d="M19 70h22M19 76h22" />
      <path className="neck" d="M25 82h10l-2 7h-6z" />
    </svg>
  );
}

// The black box that closes the white band on /cant-my-ai-just-do-this: a dark, flat stack of
// Traceway screens that lifts apart and lights up when the cord is pulled.
export function LightsOnStack() {
  const [on, setOn] = useState(false);

  return (
    <div
      className={`lights-on dark-tile${on ? " is-on" : ""}`}
      style={{ background: "#05070c" }}
    >
      <span className="lights-glow" aria-hidden />
      <PullCord on={on} onToggle={() => setOn((v) => !v)} />
      <div className="lights-copy">
        <Bulb />
        <h2 className="lights-headline" aria-live="polite">
          <span className="lights-dark-line" aria-hidden={on}>
            Bugs happen where your AI can&apos;t look.
          </span>
          <span className="lights-lit-line" aria-hidden={!on}>
            Traceway turns the <em>lights on.</em>
          </span>
        </h2>
        <span className="lights-label">
          Issues · Endpoints · Spans · Traces · Dashboards
        </span>
      </div>
      <div className="lights-stack">
        {LAYERS.map((layer, i) => (
          <div
            key={layer.src}
            className="lights-layer"
            style={{ "--i": i } as React.CSSProperties}
          >
            <div className="lights-frame">
              <Image
                src={layer.src}
                alt={layer.alt}
                width={1800}
                height={1180}
                sizes="(min-width: 1024px) 520px, 80vw"
              />
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}
