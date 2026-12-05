import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { BENCHMARK } from "@/lib/benchmark-data";
import { MODEL_COLOR, rate } from "@/lib/benchmark-format";

const TOP = 4;

// Every number is read from the latest content/benchmarks/*.md, the same file /benchmarks renders.
const { run, models } = BENCHMARK;
const ranked = [...models]
  .map((m) => ({ ...m, pct: rate(m.totals.pass, m.totals.runs) }))
  .sort((a, b) => b.pct - a.pct)
  .slice(0, TOP);

function RunCard() {
  return (
    <div
      className="overflow-hidden rounded-2xl border border-hair-2 bg-ink-0"
      style={{ boxShadow: "0 1px 2px rgba(10,14,24,0.05), 0 24px 56px -30px rgba(10,14,24,0.35)" }}
    >
      <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1 border-b border-hair px-5 py-4 sm:px-6">
        <span className="text-[15px] font-semibold text-fg-0">AI SRE Bench</span>
        <span className="font-mono text-[12px] text-fg-3">
          run {run.date} · {run.cases} cases
        </span>
      </div>

      <ol className="flex flex-col gap-4 px-5 py-5 sm:px-6">
        {ranked.map((m) => (
          <li key={m.key}>
            <div className="flex items-baseline justify-between gap-3">
              <span className="min-w-0 text-[14px] text-fg-0">
                <span className="font-medium">{m.label}</span>{" "}
                <span className="font-mono text-[11.5px] text-fg-3">{m.toolLabel}</span>
              </span>
              <span className="shrink-0 font-mono text-[14px] font-semibold text-fg-0">{m.pct}%</span>
            </div>
            <div className="mt-2 h-2 overflow-hidden rounded-full bg-ink-2">
              <div className="h-full rounded-full" style={{ width: `${m.pct}%`, background: MODEL_COLOR[m.key] }} />
            </div>
          </li>
        ))}
      </ol>

      <div className="border-t border-hair bg-ink-1 px-5 py-3 font-mono text-[11.5px] text-fg-3 sm:px-6">
        pass rate · {run.runsPerCase === 1 ? "one run" : `${run.runsPerCase} runs`} per case · graded by code
      </div>
    </div>
  );
}

// The top of the latest AI SRE Bench run, read from the benchmark file.
export function BenchCard() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap grid items-center gap-12 md:grid-cols-[5fr_6fr] md:gap-16">
        <div>
          <h2 className="max-w-[17ch]">
            We rank the models on real production failures, <em>with every case in the open.</em>
          </h2>
          <Link href="/benchmarks" className="btn btn-accent mt-8">
            See the rankings
            <ArrowRight className="h-4 w-4" />
          </Link>
        </div>
        <div className="min-w-0">
          <RunCard />
        </div>
      </div>
    </section>
  );
}
