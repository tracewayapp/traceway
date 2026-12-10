import Image from "next/image";
import Link from "next/link";
import {
  Activity,
  ArrowRight,
  Bug,
  Gauge,
  GitBranch,
  Play,
  ScrollText,
} from "lucide-react";
import type { LucideIcon } from "lucide-react";

import { A19CommandBar } from "@/components/home-variants/a19-agent-orbit-client";

// Drawn on a 600 x 600 design box and scaled with container query units, like o10-orbit.tsx.
const S = 600;
const C = S / 2;

// Data from the MCP tool list on /product/mcp; agents from /product/agent-skills.
const DATA: { label: string; icon: LucideIcon; color: string }[] = [
  { label: "Exceptions", icon: Bug, color: "var(--crit)" },
  { label: "Logs", icon: ScrollText, color: "var(--series-4)" },
  { label: "Traces", icon: GitBranch, color: "var(--cobalt)" },
  { label: "Metrics", icon: Activity, color: "var(--ok)" },
  { label: "Endpoints", icon: Gauge, color: "var(--series-2)" },
  { label: "Sessions", icon: Play, color: "var(--series-5)" },
];
const AGENTS = [
  "Claude Code",
  "Cursor",
  "Codex",
  "Copilot",
  "Gemini CLI",
  "OpenCode",
];

const INNER = { r: 138, size: 76, start: -90 };
const OUTER = { r: 248, w: 116, h: 44, start: -60 };

const cq = (px: number) => `${((px / S) * 100).toFixed(3)}cqw`;
const pct = (px: number) => `${((px / S) * 100).toFixed(3)}%`;

function at(r: number, deg: number) {
  const a = (deg * Math.PI) / 180;
  return { left: pct(C + r * Math.cos(a)), top: pct(C + r * Math.sin(a)) };
}

function RingLine({ r }: { r: number }) {
  return (
    <div
      className="absolute rounded-full border border-dashed"
      style={{
        left: pct(C - r),
        top: pct(C - r),
        width: pct(r * 2),
        height: pct(r * 2),
        borderColor: "var(--hair-2)",
      }}
    />
  );
}

function Dot({ r, deg, color }: { r: number; deg: number; color: string }) {
  return (
    <span
      className="absolute -translate-x-1/2 -translate-y-1/2 rounded-full"
      style={{ ...at(r, deg), width: cq(9), height: cq(9), background: color }}
    />
  );
}

const TILE_SHADOW = "0 14px 30px -18px rgba(10, 14, 24, 0.38)";

function TracewayMark() {
  return (
    <svg viewBox="0 0 64 64" fill="none" className="size-full">
      <rect width="64" height="64" rx="14" fill="#0B0E14" />
      <g
        transform="translate(6 6) scale(0.84)"
        stroke="#ffffff"
        strokeWidth="5"
        strokeLinecap="round"
        fill="none"
      >
        <path d="M31.0001 5.16663C45.2678 5.16663 56.8334 16.7322 56.8334 31C56.8334 35.7042 55.5754 40.1191 53.3769 43.9166M12.9168 12.5524C10.4596 14.9548 8.50808 17.8246 7.17709 20.9928C5.8461 24.161 5.16257 27.5635 5.16677 31C5.16677 45.2677 16.7324 56.8333 31.0001 56.8333C35.7044 56.8333 40.1193 55.5752 43.9168 53.3768" />
        <path d="M12.9167 31C12.9167 34.8414 14.1154 38.4038 16.1588 41.3333M31.0001 12.9166C33.7116 12.9178 36.3881 13.5287 38.8315 14.7042C41.2749 15.8796 43.4228 17.5895 45.116 19.7073C46.8093 21.8251 48.0046 24.2965 48.6136 26.9387C49.2225 29.5809 49.2295 32.3263 48.634 34.9715C48.0385 37.6168 46.8557 40.0943 45.1733 42.2207C43.4908 44.347 41.3517 46.0678 38.9142 47.2557C36.4768 48.4435 33.8034 49.0681 31.092 49.083C28.3806 49.098 25.7005 48.503 23.2501 47.3421" />
        <path d="M31 41.3333C33.7406 41.3333 36.3689 40.2446 38.3068 38.3067C40.2446 36.3689 41.3333 33.7405 41.3333 31C41.3333 28.2594 40.2446 25.6311 38.3068 23.6932C36.3689 21.7553 33.7406 20.6666 31 20.6666" />
      </g>
    </svg>
  );
}

// A19: data tiles circle a Traceway tile, agent tiles circle both; the claim and the one install below.
export function A19() {
  const dataStep = 360 / DATA.length;
  const agentStep = 360 / AGENTS.length;
  return (
    <section className="overflow-hidden py-20">
      <style>{`
        @keyframes a19-cw { to { transform: rotate(360deg); } }
        @keyframes a19-ccw { to { transform: rotate(-360deg); } }
        @media (prefers-reduced-motion: no-preference) {
          .a19-inner { animation: a19-cw 120s linear infinite; }
          .a19-inner-tile { animation: a19-ccw 120s linear infinite; }
          .a19-outer { animation: a19-ccw 170s linear infinite; }
          .a19-outer-tile { animation: a19-cw 170s linear infinite; }
          .a19-orbit:hover .a19-inner,
          .a19-orbit:hover .a19-inner-tile,
          .a19-orbit:hover .a19-outer,
          .a19-orbit:hover .a19-outer-tile { animation-play-state: paused; }
        }
      `}</style>
      <div className="wrap">
        <div
          className="a19-orbit mx-auto w-full max-w-[560px]"
          aria-hidden="true"
        >
          <div
            className="relative aspect-square w-full"
            style={{ containerType: "inline-size" }}
          >
            <div
              className="absolute rounded-full bg-ink-1"
              style={{
                left: pct(C - 100),
                top: pct(C - 100),
                width: pct(200),
                height: pct(200),
              }}
            />

            <div className="a19-outer absolute inset-0">
              <RingLine r={OUTER.r} />
              <Dot r={OUTER.r} deg={-30} color="var(--cobalt)" />
              <Dot r={OUTER.r} deg={150} color="var(--ok)" />
              {AGENTS.map((name, i) => (
                <div
                  key={name}
                  className="absolute -translate-x-1/2 -translate-y-1/2"
                  style={{
                    ...at(OUTER.r, OUTER.start + i * agentStep),
                    width: cq(OUTER.w),
                    height: cq(OUTER.h),
                  }}
                >
                  <div
                    className="a19-outer-tile flex size-full items-center justify-center gap-[0.8cqw] whitespace-nowrap border border-hair-2 bg-ink-0 font-medium text-fg-0"
                    style={{
                      borderRadius: cq(14),
                      boxShadow: TILE_SHADOW,
                      fontSize: cq(13),
                    }}
                  >
                    {i === 0 ? (
                      <Image
                        src="/images/claudebot.png"
                        alt=""
                        width={152}
                        height={97}
                        style={{
                          width: cq(18),
                          height: "auto",
                          imageRendering: "pixelated",
                        }}
                      />
                    ) : null}
                    {name}
                  </div>
                </div>
              ))}
            </div>

            <div className="a19-inner absolute inset-0">
              <RingLine r={INNER.r} />
              <Dot r={INNER.r} deg={0} color="var(--ok)" />
              <Dot r={INNER.r} deg={180} color="var(--cobalt)" />
              {DATA.map((d, i) => {
                const Icon = d.icon;
                return (
                  <div
                    key={d.label}
                    className="absolute -translate-x-1/2 -translate-y-1/2"
                    style={{
                      ...at(INNER.r, INNER.start + i * dataStep),
                      width: cq(INNER.size),
                      height: cq(INNER.size),
                    }}
                  >
                    <div
                      className="a19-inner-tile flex size-full flex-col items-center justify-center border border-hair-2 bg-ink-0"
                      style={{
                        borderRadius: cq(22),
                        boxShadow: TILE_SHADOW,
                        gap: cq(4),
                      }}
                    >
                      <Icon
                        style={{
                          width: cq(24),
                          height: cq(24),
                          color: d.color,
                        }}
                        strokeWidth={2.2}
                      />
                      <span
                        className="font-mono text-fg-1"
                        style={{ fontSize: cq(10.5) }}
                      >
                        {d.label}
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>

            <div
              className="absolute z-10 -translate-x-1/2 -translate-y-1/2 overflow-hidden"
              style={{
                left: "50%",
                top: "50%",
                width: cq(132),
                height: cq(132),
                borderRadius: cq(30),
                boxShadow: "0 22px 44px -22px rgba(10, 14, 24, 0.55)",
              }}
            >
              <TracewayMark />
            </div>
          </div>
        </div>

        <div className="mx-auto mt-12 max-w-[860px] text-center">
          <h2>
            One install puts your exceptions, logs and traces{" "}
            <em>within reach of every agent you use.</em>
          </h2>
        </div>

        <div className="mx-auto mt-8 max-w-[640px]">
          <A19CommandBar />
          <p className="mt-4 text-center">
            <Link
              href="/product/agents"
              className="inline-flex items-center gap-1.5 text-[14px] font-medium text-a2 hover:underline"
            >
              Traceway for AI agents <ArrowRight className="h-4 w-4" />
            </Link>
          </p>
        </div>
      </div>
    </section>
  );
}
