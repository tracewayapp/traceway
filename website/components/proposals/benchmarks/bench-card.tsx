import { BENCHMARK } from "@/lib/benchmark-data";
import { MODEL_COLOR, rate } from "@/lib/benchmark-format";

// The top of the latest AI SRE Bench run, read from the same content/benchmarks/*.md the page renders.
// A dark copy of the A06 card (components/agents/bench-card.tsx) for the black hero.
const { run, models } = BENCHMARK;

export function BenchHeroCard({ top = 4 }: { top?: number }) {
  const ranked = [...models]
    .map((m) => ({ ...m, pct: rate(m.totals.pass, m.totals.runs) }))
    .sort((a, b) => b.pct - a.pct)
    .slice(0, top);
  return (
    <div
      className="overflow-hidden rounded-2xl border border-hair-2 bg-ink-1"
      style={{ boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)" }}
    >
      <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1 border-b border-hair px-5 py-4 sm:px-6">
        <span className="text-[15px] font-semibold text-fg-0">
          AI SRE Bench
        </span>
        <span className="font-mono text-[12px] text-fg-3">
          run {run.date} · {run.cases} cases
        </span>
      </div>

      <ol className="m-0 flex list-none flex-col gap-5 px-5 py-6 sm:px-6">
        {ranked.map((m) => (
          <li key={m.key}>
            <div className="flex items-baseline justify-between gap-3">
              <span className="min-w-0 text-[15px] text-fg-0">
                <span className="font-medium">{m.label}</span>{" "}
                <span className="font-mono text-[12px] text-fg-3">
                  {m.toolLabel}
                </span>
              </span>
              <span className="shrink-0 font-mono text-[15px] font-semibold text-fg-0">
                {m.pct}%
              </span>
            </div>
            <div className="mt-2 h-2 overflow-hidden rounded-full bg-ink-3">
              <div
                className="h-full rounded-full"
                style={{ width: `${m.pct}%`, background: MODEL_COLOR[m.key] }}
              />
            </div>
          </li>
        ))}
      </ol>

      <div className="border-t border-hair px-5 py-3 font-mono text-[11.5px] text-fg-3 sm:px-6">
        pass rate ·{" "}
        {run.runsPerCase === 1 ? "one run" : `${run.runsPerCase} runs`} per case
        · graded by code
      </div>
    </div>
  );
}
