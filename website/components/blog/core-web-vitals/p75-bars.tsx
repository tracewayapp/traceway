"use client";
import "./core-web-vitals.css";

import { useState } from "react";

const VISITS = [
  0.99, 1.44, 3.35, 0.94, 2.06, 4.5, 2.12, 2.32, 1.46, 1.19, 2.11, 5.36, 1.31, 1.3, 1.02, 2.08, 2.4, 1.68, 4.79, 2.66,
  1.74, 5.33, 5.38, 1.96, 1.26, 1.81, 1.4, 1.74, 2.33, 1.48, 3.77, 3.05, 4.37, 1.89, 1.96, 1.38, 2.26, 1.09, 2.34, 2.05,
  1.71, 3.81, 1.36, 4.66, 2.34, 4.79, 3.42, 5.03, 2.12, 2.39, 1.33, 1.38, 0.91, 2.27, 1.65, 1.73, 1.73, 1.11, 1.69, 4.21,
  2.31, 3.24, 1.6, 5.48, 4.91, 0.93, 1.28, 4.29, 1.22, 2.21, 2.02, 2.17, 1.77, 5.13, 1.43, 2.03, 5.01, 5.12, 2.75, 1.42,
  2.93, 1.89, 1.07, 2.12, 5.56, 2.83, 2.88, 0.98, 3.19, 2.03, 1.46, 1.86, 2.28, 1.61, 1.5, 2.22, 1.13, 2.2, 3.53, 2.34,
];
const SLOW_PHONES = [4.78, 4.8, 4.99, 5.18, 5.24, 5.31, 5.54, 5.57, 5.77, 5.77, 5.88, 5.93, 6.13, 6.18, 6.34];

const GOOD = 2.5;
const POOR = 4;
const MAX = 7;
const W = 720;
const H = 300;
const PLOT = { left: 46, right: 700, top: 22, bottom: 252 };

const rate = (s: number) => (s <= GOOD ? "good" : s <= POOR ? "ni" : "poor");
const VERDICT = { good: "is good", ni: "needs improvement", poor: "is poor" } as const;
const COLOR = { good: "#2fe0a0", ni: "#ffb21e", poor: "#ff4f7b" } as const;
const y = (s: number) => PLOT.bottom - (s / MAX) * (PLOT.bottom - PLOT.top);
const fmt = (s: number) => `${s.toFixed(2)} s`;

export function P75Bars() {
  const [phones, setPhones] = useState(false);

  const visits = (phones ? [...VISITS, ...SLOW_PHONES] : [...VISITS]).sort((a, b) => a - b);
  const n = visits.length;
  const average = visits.reduce((sum, v) => sum + v, 0) / n;
  const index = Math.ceil(0.75 * n) - 1;
  const p75 = visits[index];
  const step = (PLOT.right - PLOT.left) / n;
  const markX = PLOT.left + (index + 0.5) * step;

  const sentence =
    `p75 is ${fmt(p75)}: ${index + 1} of the ${n} visits were at or under it, and the slowest quarter took longer. ` +
    `That ${VERDICT[rate(p75)]}, while the average, ${fmt(average)}, ${VERDICT[rate(average)]}.`;

  return (
    <div className="cwv-demo">
      <div className="cwv-demo-help">
        The LCP of {n} visits to one page, sorted from the fastest to the slowest. The highlighted bar is the p75.
      </div>

      <div className="cwv-chart">
        <svg viewBox={`0 0 ${W} ${H}`} role="img" aria-label={`${n} visits sorted by LCP. ${sentence}`}>
          {[0, 1, 2, 3, 4, 5, 6, 7].map((s) => (
            <g key={s}>
              <line x1={PLOT.left} x2={PLOT.right} y1={y(s)} y2={y(s)} className="cwv-grid" />
              <text x={PLOT.left - 8} y={y(s) + 4} textAnchor="end" className="cwv-axis">
                {s} s
              </text>
            </g>
          ))}
          {visits.map((v, i) => (
            <rect
              key={i}
              x={PLOT.left + i * step + step * 0.15}
              y={y(v)}
              width={step * 0.7}
              height={PLOT.bottom - y(v)}
              fill={COLOR[rate(v)]}
              opacity={i === index ? 1 : 0.35}
            />
          ))}
          <line x1={PLOT.left} x2={PLOT.right} y1={y(GOOD)} y2={y(GOOD)} className="cwv-line-good" />
          <text x={PLOT.left + 6} y={y(GOOD) - 6} className="cwv-axis">
            good: {GOOD} s or less
          </text>
          <line x1={PLOT.left} x2={PLOT.right} y1={y(POOR)} y2={y(POOR)} className="cwv-line-poor" />
          <text x={PLOT.left + 6} y={y(POOR) - 6} className="cwv-axis">
            poor: over {POOR} s
          </text>
          <line x1={PLOT.left} x2={markX - 12} y1={y(average)} y2={y(average)} className="cwv-line-avg" />
          <text x={markX - 18} y={y(average) - 6} textAnchor="end" className="cwv-label">
            average {fmt(average)}
          </text>
          <line x1={markX} x2={markX} y1={PLOT.top} y2={PLOT.bottom} className="cwv-line-mark" />
          <text x={markX - 8} y={PLOT.top + 12} textAnchor="end" className="cwv-label">
            p75 {fmt(p75)}
          </text>
          <text x={(PLOT.left + PLOT.right) / 2} y={H - 14} textAnchor="middle" className="cwv-axis">
            {n} visits, fastest to slowest
          </text>
        </svg>
      </div>

      <div className="cwv-result" role="status" aria-live="polite">
        {sentence}
      </div>
      <div className="cwv-controls">
        <label className="cwv-switch">
          <input type="checkbox" checked={phones} onChange={(e) => setPhones(e.target.checked)} />
          <span>Add {SLOW_PHONES.length} visits from slow phones</span>
        </label>
      </div>
    </div>
  );
}
