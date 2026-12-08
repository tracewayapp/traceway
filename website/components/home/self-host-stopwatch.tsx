import Link from "next/link";
import { ArrowRight, Github } from "lucide-react";

import { SelfHostCommand } from "@/components/home/self-host-command";
import { GITHUB_URL } from "@/lib/links";

const LICENSE_URL = `${GITHUB_URL}/blob/main/LICENSE`;

const CX = 70;
const CY = 84;
const ARC_R = 42;
const ARC_LEN = 2 * Math.PI * ARC_R;

// A two-minute dial stopped at 90 seconds: the cobalt arc sweeps three quarters of the face.
function Stopwatch({ className }: { className?: string }) {
  const ticks = Array.from({ length: 60 }, (_, i) => {
    const a = (i * 6 * Math.PI) / 180;
    const major = i % 5 === 0;
    const r1 = major ? 49 : 51;
    return {
      x1: CX + r1 * Math.sin(a),
      y1: CY - r1 * Math.cos(a),
      x2: CX + 55 * Math.sin(a),
      y2: CY - 55 * Math.cos(a),
      major,
    };
  });

  return (
    <svg viewBox="0 0 140 152" className={className} aria-hidden>
      <rect x={CX - 7} y={6} width={14} height={9} rx={2.5} fill="#0b0e16" />
      <rect x={CX - 3} y={13} width={6} height={10} fill="#0b0e16" />
      <rect
        x={CX - 4}
        y={12}
        width={8}
        height={12}
        rx={2}
        fill="#0b0e16"
        transform={`rotate(45 ${CX} ${CY})`}
      />
      <circle cx={CX} cy={CY} r={62} fill="#ffffff" stroke="rgba(10,14,24,0.12)" strokeWidth={1} />
      <circle cx={CX} cy={CY} r={62} fill="none" stroke="#0b0e16" strokeWidth={3} />
      {ticks.map((t, i) => (
        <line
          key={i}
          x1={t.x1}
          y1={t.y1}
          x2={t.x2}
          y2={t.y2}
          stroke={t.major ? "#353d4e" : "#ccd2de"}
          strokeWidth={t.major ? 1.6 : 1}
          strokeLinecap="round"
        />
      ))}
      <circle cx={CX} cy={CY} r={ARC_R} fill="none" stroke="#eff1f5" strokeWidth={7} />
      <circle
        cx={CX}
        cy={CY}
        r={ARC_R}
        fill="none"
        stroke="#1f4fe0"
        strokeWidth={7}
        strokeLinecap="round"
        strokeDasharray={`${ARC_LEN * 0.75} ${ARC_LEN}`}
        transform={`rotate(-90 ${CX} ${CY})`}
      />
      <circle cx={CX - ARC_R} cy={CY} r={6} fill="#ffffff" stroke="#1f4fe0" strokeWidth={3} />
      <text
        x={CX}
        y={CY + 8}
        textAnchor="middle"
        style={{ fontFamily: "var(--font-body)" }}
        fontWeight={700}
        fontSize={24}
        letterSpacing="-0.03em"
        fill="#0b0e16"
      >
        90s
      </text>
    </svg>
  );
}

// The ribbon covers the corner, so the dots and the command start past it. Phones drop the line
// numbers to keep the command on three rows.
const CSS = `
.stopwatch-term .term-body { padding-left: 64px; }
@media (max-width: 767px) {
  .stopwatch-term .term-body { padding-left: 40px; }
  .stopwatch-term .term-line { grid-template-columns: 1fr; }
  .stopwatch-term .ln { display: none; }
}`;

// Self-hosting in 90 seconds: the one command in a terminal, a stopwatch stopped at 90s on one
// corner and the MIT license ribbon across the other.
export function SelfHostStopwatch() {
  return (
    <section className="py-20">
      <div className="wrap grid items-center gap-14 md:grid-cols-[10fr_11fr]">
        <div>
          <h2>
            From docker run <em>to your own dashboard in 90 seconds.</em>
          </h2>
          <p className="muted mt-4 max-w-[440px] text-pretty">
            One container carries the dashboard, the API and DuckDB, so nothing else needs starting.
          </p>
          <div className="mt-8 flex flex-wrap gap-3">
            <Link href="https://docs.tracewayapp.com/server" className="btn btn-accent">
              Self-hosting guide <ArrowRight className="h-4 w-4" />
            </Link>
            <Link
              href={GITHUB_URL}
              target="_blank"
              rel="noopener noreferrer"
              className="btn btn-ghost"
            >
              <Github className="h-4 w-4" /> Star on GitHub
            </Link>
          </div>
        </div>

        <div className="relative pt-[76px] md:pt-24">
          <style>{CSS}</style>
          <div className="stopwatch-term term relative">
            <div className="term-head pl-[72px] md:pl-[96px]">
              <span className="tdot" style={{ background: "#ff5a5f" }} />
              <span className="tdot" style={{ background: "#ffd166" }} />
              <span className="tdot" style={{ background: "#22e0a8" }} />
            </div>
            <div className="term-body">
              <div className="term-line">
                <span className="ln">1</span>
                <span className="tx">
                  <SelfHostCommand max={13} promptClassName="cmd" />
                </span>
              </div>
              <div className="term-line">
                <span className="ln">2</span>
                <span className="mute"># then open http://localhost/register</span>
              </div>
            </div>
            {/* Centred on the corner's diagonal; the card's rounded clip trims both ends. */}
            <Link
              href={LICENSE_URL}
              target="_blank"
              rel="noopener noreferrer"
              aria-label="Traceway is MIT licensed: read the license"
              className="absolute left-[-55px] top-[14px] z-10 flex h-[32px] w-[170px] -rotate-45 items-center justify-center bg-cobalt text-white transition-[filter] hover:brightness-110 md:left-[-66px] md:top-[19px] md:h-[40px] md:w-[210px]"
            >
              <span className="font-sans text-[20px] font-extrabold leading-none tracking-[-0.02em] md:text-[26px]">
                MIT
              </span>
            </Link>
          </div>
          <Stopwatch className="absolute right-2 top-0 z-10 w-[104px] drop-shadow-[0_18px_28px_rgba(10,14,24,0.28)] md:-right-6 md:w-[136px]" />
        </div>
      </div>
    </section>
  );
}
