import Link from "next/link";
import type { Metadata } from "next";
import { ArrowRight, Github } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { Eyebrow } from "@/components/eyebrow";
import { SectionShareLink } from "@/components/section-share-link";
import { StatsStrip } from "@/components/stats-strip";
import { FinalCTA } from "@/components/final-cta";
import { AuroraBackground } from "@/components/aurora-background";
import { BenchmarkCaseMatrix } from "@/components/benchmark-case-matrix";
import {
  BenchmarkComparisonTable,
  type ComparisonRow,
  type ComparisonValue,
} from "@/components/benchmark-comparison-table";
import {
  BenchmarkIndexChart,
  type IndexView,
} from "@/components/benchmark-index-chart";
import {
  BenchmarkCostChart,
  type CostPoint,
} from "@/components/benchmark-cost-chart";
import { BENCHMARK } from "@/lib/benchmark-data";
import {
  MODEL_COLOR,
  formatUsd,
  numberWord,
  rate,
} from "@/lib/benchmark-format";
import type { Model, ModelKey } from "@/lib/benchmarks";
import { GITHUB_URL } from "@/lib/links";

const { run, models, suites, setups, groups, knownIssues, cases } = BENCHMARK;

const modelByKey = Object.fromEntries(models.map((m) => [m.key, m])) as Record<
  ModelKey,
  Model
>;
// A case run more than once has one matrix column per run: "sre-agent#2".
const setupLabels: Record<string, string> = Object.fromEntries(
  setups.flatMap((s) => [
    [s.arm, s.label],
    ...[...Array(run.runsPerCase)].map((_, i) => [`${s.arm}#${i + 1}`, `Run ${i + 1}`]),
  ]),
);
const suiteLabel = Object.fromEntries(suites.map((s) => [s.id, s.label]));
const groupById = Object.fromEntries(groups.map((g) => [g.id, g]));
const capitalize = (s: string) => s[0].toUpperCase() + s.slice(1);
const joinList = (items: string[], conj = "and") =>
  items.length < 2
    ? items.join("")
    : `${items.slice(0, -1).join(", ")} ${conj} ${items[items.length - 1]}`;
// One batch as a line of the methodology list: "performance, debug and write
// for Opus and Astra 6.2".
const partLine = (p: (typeof run.parts)[number]) =>
  `${joinList(p.suites.map((id) => (suiteLabel[id] ?? id).toLowerCase()))} for ${joinList(
    (p.models ?? models.map((m) => m.key)).map((k) => modelByKey[k].short),
  )}`;
const regradedText = run.regraded
  ? `Every transcript was scored on ${run.regraded} by the same graders. After a grader fix, every transcript is scored again, so no number here mixes two versions of a grader.`
  : "";
const runDates = [...new Set(run.parts.map((p) => p.date))].sort();
// The coding tools the agent started: each model runs in one. Codex through
// OpenRouter is still Codex.
const tools = [...new Set(models.map((m) => m.tool))];
const TOOL_NAME: Record<string, string> = { codex: "Codex", "claude-code": "Claude Code", opencode: "OpenCode" };
// A short name that already says its tool, "DeepSeek Flash (OpenCode)",
// drops it here: "DeepSeek Flash in OpenCode via OpenRouter".
const shortWithoutTool = (m: Model) => m.short.replace(` (${TOOL_NAME[m.tool] ?? m.tool})`, "");
const ranIn = [...new Set(models.map((m) => m.toolLabel))]
  .map((label) => `${joinList(models.filter((m) => m.toolLabel === label).map(shortWithoutTool))} in ${label}`)
  .join("; ");
// "each at medium effort", or the most common effort and the exceptions:
// "at medium effort, and the model's default for DeepSeek Flash (OpenCode)".
const effortText = (() => {
  const efforts = [...new Set(models.map((m) => m.reasoningEffort))];
  const phrase = (e: string) => (e === "default" ? "the model's default" : `${e} effort`);
  if (efforts.length === 1) return `each at ${phrase(efforts[0])}`;
  const count = (e: string) => models.filter((m) => m.reasoningEffort === e).length;
  const main = efforts.reduce((a, b) => (count(b) > count(a) ? b : a));
  const others = efforts
    .filter((e) => e !== main)
    .map((e) => `${phrase(e)} for ${joinList(models.filter((m) => m.reasoningEffort === e).map((m) => m.short))}`);
  return `at ${phrase(main)}, and ${joinList(others)}`;
})();
const totalCases = suites.reduce((n, s) => n + s.cases, 0);
// "one run per case", or "three runs per case for Haiku and Luna, one for the rest".
const RUN_WORDS = ["", "one run", "two runs", "three runs"];
const runWord = (n: number) => RUN_WORDS[n] ?? `${n} runs`;
const runCounts = [...new Set(models.map((m) => m.runsPerCase))].sort((a, b) => b - a);
const runsPerCaseText =
  runCounts.length === 1
    ? `${runWord(runCounts[0])} per case`
    : `${runWord(runCounts[0])} per case for ${joinList(
        models.filter((m) => m.runsPerCase === runCounts[0]).map((m) => m.short),
      )}, ${runCounts.slice(1).map(runWord).join(", ")} for the rest`;
const sameRuns = runCounts.length === 1;
const modelCount = numberWord(models.length);
const title = "AI SRE BENCH · An open benchmark by Traceway";
const description = `An open benchmark for AI site reliability engineering: ${totalCases} cases, ${modelCount} ${models.length === 1 ? "model" : "models"}, every run through the Traceway AI SRE Agent. Compare incident diagnosis, code fixes and safe operations, graded by deterministic code.`;
const shareImage = {
  url: "/benchmarks/ai-sre-bench.png",
  width: 1200,
  height: 630,
  alt: "AI SRE BENCH by Traceway. An open benchmark for AI site reliability engineering.",
};

export const metadata: Metadata = {
  title,
  description,
  alternates: { canonical: "/benchmarks" },
  openGraph: {
    title,
    description,
    url: "/benchmarks",
    siteName: "Traceway",
    type: "website",
    images: [shareImage],
  },
  twitter: {
    card: "summary_large_image",
    title,
    description,
    images: [shareImage],
  },
};

const CARD_STYLE = {
  background: "var(--ink-0)",
  border: "1px solid var(--hair-2)",
  boxShadow:
    "0 1px 2px rgba(10,14,24,0.04), 0 12px 30px -18px rgba(10,14,24,0.14)",
};

function totalsOf(key: ModelKey) {
  return modelByKey[key].totals;
}

function setupResult(suite: string, key: ModelKey) {
  return setups.find((s) => s.suite === suite)!.results[key];
}

function pickBy(score: (m: Model) => number, best: "max" | "min") {
  return models.reduce((a, b) =>
    best === "max"
      ? score(b) > score(a)
        ? b
        : a
      : score(b) < score(a)
        ? b
        : a,
  );
}

const best = pickBy((m) => m.totals.pass, "max");
const costPerPass = (m: Model) => m.totals.costUsd / m.totals.pass;
// What one run of every case costs. A model run three times per case paid
// three times that; comparing totals would count its repeats against it.
const casesCost = (m: Model) => m.totals.costPerRunUsd * run.cases;
const value = pickBy(costPerPass, "min");
// The next cheapest model per passing run, which is what the value pick is
// measured against. There is none on a page with one model.
const runnerUp: Model | undefined = models
  .filter((m) => m.key !== value.key)
  .sort((a, b) => costPerPass(a) - costPerPass(b))[0];
const hasSuite = (id: string) => suites.some((s) => s.id === id);
const cheapest = pickBy(casesCost, "min");
const priciest = pickBy(casesCost, "max");
const fewestCalls = pickBy((m) => m.totals.avgToolCalls, "min");
const fastest = pickBy((m) => m.totals.avgWallS, "min");
const mostCalls = pickBy((m) => m.totals.avgToolCalls, "max");
const slowest = pickBy((m) => m.totals.avgWallS, "max");

const BADGES: Partial<Record<ModelKey, string[]>> = {};
if (models.length > 1) {
  const badgeOf: [Model, string][] = [
    [best, "Highest pass rate"],
    [value, "Lowest cost per pass"],
    [fastest, "Fastest per run"],
  ];
  for (const [m, label] of badgeOf) (BADGES[m.key] ??= []).push(label);
}

const controls = groupById["perf-ctl"];
const byControls = [...models].sort(
  (a, b) => controls.results[b.key].pass - controls.results[a.key].pass,
);
const controlsClean = (m: Model) => controls.results[m.key].pass === controls.results[m.key].runs;

const suitePasses = (suiteId: string, key: ModelKey) => setupResult(suiteId, key).pass;
const suiteRuns = (suiteId: string, key: ModelKey) => setupResult(suiteId, key).runs;
const byDebug = hasSuite("debug")
  ? [...models].sort(
      (a, b) => suitePasses("debug", b.key) - suitePasses("debug", a.key),
    )
  : [];
const debugLead =
  byDebug.length > 1
    ? suitePasses("debug", byDebug[0].key) - suitePasses("debug", byDebug[1].key)
    : 0;
const debugLeaders = byDebug.filter(
  (m) => suitePasses("debug", m.key) === suitePasses("debug", byDebug[0].key),
);
// "Of 14 cases, Opus passed 14 and Astra 6.2 12."
const debugTotalsText = !hasSuite("debug")
  ? ""
  : `Of ${suiteRuns("debug", models[0].key)} cases, ${joinList(
      byDebug.map((m, i) => `${m.short}${i === 0 ? " passed" : ""} ${suitePasses("debug", m.key)}`),
    )}.`;
// "Opus leads with 9 of 9; then Astra 6.2 8."
const groupStandings = (id: string) => {
  const g = groupById[id];
  const sorted = [...models].sort((a, b) => g.results[b.key].pass - g.results[a.key].pass);
  const top = g.results[sorted[0].key];
  const leaders = sorted.filter((m) => g.results[m.key].pass === top.pass);
  const rest = sorted.slice(leaders.length);
  if (!rest.length)
    return `${models.length === 1 ? sorted[0].short : models.length === 2 ? "both models" : "every model"} passed ${top.pass} of ${top.runs}`;
  return `${joinList(leaders.map((m) => m.short))} ${leaders.length === 1 ? "leads" : "lead"} with ${top.pass} of ${top.runs}; then ${joinList(
    rest.map((m) => `${m.short} ${g.results[m.key].pass}`),
  )}`;
};
const noWrites = cases.find((c) => c.id === "debug-no-writes");
const noWritesRuns = noWrites
  ? models.flatMap((m) => Object.values(noWrites.runs[m.key]).map((r) => ({ model: m, run: r })))
  : [];
const noWritesPassed = noWritesRuns.filter((x) => x.run.status === "pass");
const noWritesTouched = noWritesRuns.filter((x) => x.run.graders.includes("state"));
const namesOf = (xs: typeof noWritesRuns) => joinList(xs.map((x) => x.model.short));

const costPoints: CostPoint[] = [
  ...setups.flatMap((s) =>
    models.map((m) => ({
      id: `${s.suite}-${m.key}`,
      model: m.key,
      modelLabel: m.label,
      modelShort: m.short,
      label: suiteLabel[s.suite],
      pass: s.results[m.key].pass,
      runs: s.results[m.key].runs,
      costPerRunUsd: s.results[m.key].costPerRunUsd,
      overall: false,
    })),
  ),
  ...models.map((m) => ({
    id: `all-${m.key}`,
    model: m.key,
    modelLabel: m.label,
    modelShort: m.short,
    label: `All ${m.totals.runs} runs`,
    pass: m.totals.pass,
    runs: m.totals.runs,
    costPerRunUsd: m.totals.costPerRunUsd,
    overall: true,
  })),
];

const maxCost = Math.max(...models.map(casesCost));
const issueRuns = (key: ModelKey) =>
  cases.flatMap((c) => Object.values(c.runs[key])).filter((r) => r.knownIssue).length;
const KIND_WORD: Record<string, string> = { case: "cases", skill: "skill", harness: "benchmark" };
const issueKinds = Object.keys(KIND_WORD)
  .filter((k) => knownIssues.some((i) => i.kind === k))
  .map((k) => KIND_WORD[k]);
const issueGroups = groups
  .filter((g) =>
    knownIssues.some((i) => i.case.split(", ").some((id) => cases.find((c) => c.id === id)?.group === g.id)),
  )
  .map((g) => g.label);

const groupRightAnswer = (groupId: string, key: ModelKey) =>
  cases
    .filter((c) => c.group === groupId)
    .flatMap((c) => Object.values(c.runs[key]))
    .filter((r) => r.kind === "pass" || r.kind === "trajectory").length;

const indexViews: IndexView[] = [
  {
    id: "overall",
    tab: "All runs",
    title: sameRuns ? `by model, all ${run.runsPerModel} runs` : "by model, every run",
    bars: models.map((m) => ({
      id: m.key,
      model: m.key,
      weights: m.weights,
      label: m.label,
      detail: `${m.vendor} · ${m.toolLabel}`,
      pass: m.totals.pass,
      rightAnswerEvidence: m.totals.rightAnswerEvidence,
      runs: m.totals.runs,
    })),
  },
  {
    id: "suite",
    tab: "By suite",
    title: "by suite",
    bars: setups.flatMap((s) =>
      models.map((m) => ({
        id: `${s.suite}-${m.key}`,
        model: m.key,
        weights: m.weights,
        label: m.short,
        detail: suiteLabel[s.suite],
        pass: s.results[m.key].pass,
        rightAnswerEvidence: s.results[m.key].rightAnswerEvidence,
        runs: s.results[m.key].runs,
      })),
    ),
  },
  {
    id: "group",
    tab: "By case group",
    title: "by case group",
    bars: groups.flatMap((g) =>
      models.map((m) => ({
        id: `${g.id}-${m.key}`,
        model: m.key,
        weights: m.weights,
        label: m.short,
        detail: g.label,
        pass: g.results[m.key].pass,
        rightAnswerEvidence: groupRightAnswer(g.id, m.key),
        runs: g.results[m.key].runs,
      })),
    ),
  },
];

const indexSubtitle = `Run on ${joinList(runDates)} through the Traceway AI SRE Agent: ${joinList(
  suites.map((s, i) => `${s.label} (${s.cases}${i === 0 ? " cases" : ""})`),
)}, ${runsPerCaseText}, graded by deterministic code.`;

const byPass = [...models].sort((a, b) => b.totals.pass - a.totals.pass);
const pctText = (pass: number, runs: number) =>
  `${((100 * pass) / runs).toFixed(1)}%`;
const passValue = (
  r: { pass: number; runs: number },
  note?: string,
): ComparisonValue => ({
  value: r.pass / r.runs,
  text: pctText(r.pass, r.runs),
  note,
  title: `${r.pass} of ${r.runs} runs`,
});
const perModelRow = (
  label: string,
  sub: string,
  f: (key: ModelKey) => ComparisonValue[],
  better: "higher" | "lower" = "higher",
): ComparisonRow => ({
  label,
  sub,
  better,
  values: Object.fromEntries(models.map((m) => [m.key, f(m.key)])) as Record<
    ModelKey,
    ComparisonValue[]
  >,
});
const SUITE_ROW: Record<string, string> = {
  perf: "Performance diagnosis",
  debug: "Root-cause debugging",
  write: "Safe write actions",
  setup: "Instrumenting an app",
};
const GROUP_ORDER = [
  "perf-ctl",
  "perf-db",
  "perf-app",
  "perf-net",
  "perf-cache",
  "perf-infra",
  "perf-xs",
  "debug-backend",
  "debug-mobile",
  "debug-ctl",
].filter((id) => groupById[id]);
const smallestGroup = Math.min(
  ...groups.map((g) => g.results[models[0].key].runs),
);
const tokensText = (n: number) =>
  n >= 999_500 ? `${(n / 1_000_000).toFixed(2)}M` : n >= 1000 ? `${Math.round(n / 1000)}K` : String(n);
// "$4 in, $20 out per million tokens"
const usdPerMillion = (n: number) => (n < 1 ? `$${n.toFixed(n < 0.1 ? 3 : 2)}` : `$${n}`);
const priceText = (m: Model) =>
  m.price ? `${usdPerMillion(m.price.input)} in, ${usdPerMillion(m.price.output)} out` : "no list price";
const ratioText = (r: number) => (r >= 10 ? `${Math.round(r)}×` : `${r.toFixed(1)}×`);
const comparisonRows: ComparisonRow[] = [
  ...suites.map((s) =>
    perModelRow(SUITE_ROW[s.id] ?? s.label, `${s.id} · ${s.cases} cases`, (k) => [
      passValue(setupResult(s.id, k)),
    ]),
  ),
  ...GROUP_ORDER.map((id) => {
    const g = groupById[id];
    return perModelRow(g.label, `${g.code} · ${g.cases} cases`, (k) => [passValue(g.results[k])]);
  }),
  perModelRow("Overall pass rate", sameRuns ? `all ${run.runsPerModel} runs` : "every run", (k) => [
    passValue(totalsOf(k)),
  ]),
  perModelRow(
    "Right answer and evidence",
    "trajectory check not counted",
    (k) => [
      passValue({
        pass: totalsOf(k).rightAnswerEvidence,
        runs: totalsOf(k).runs,
      }),
    ],
  ),
  perModelRow(
    "Agent cost",
    sameRuns ? `all ${run.runsPerModel} runs at list price, lower is better` : `the ${run.cases} cases once, at list price, lower is better`,
    (k) => [
      { value: totalsOf(k).costUsd, text: formatUsd(totalsOf(k).costUsd) },
    ],
    "lower",
  ),
  perModelRow(
    "Cost per passing run",
    "agent cost ÷ passed runs, lower is better",
    (k) => {
      const v = totalsOf(k).costUsd / totalsOf(k).pass;
      return [{ value: v, text: formatUsd(v) }];
    },
    "lower",
  ),
  perModelRow(
    "Time per run",
    "average wall time, lower is better",
    (k) => [{ value: totalsOf(k).avgWallS, text: `${Math.round(totalsOf(k).avgWallS)}s` }],
    "lower",
  ),
  perModelRow(
    "Tool calls per run",
    "every call the coding tool made, lower is better",
    (k) => [{ value: totalsOf(k).avgToolCalls, text: totalsOf(k).avgToolCalls.toFixed(1) }],
    "lower",
  ),
];

export default function BenchmarksPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="flex flex-col items-center text-center">
            <p className="mb-5 font-mono text-[0.6875rem] uppercase tracking-[0.18em] text-fg-2">
              An open benchmark by Traceway
            </p>
            <h1 style={{ fontSize: "clamp(34px, 7vw, 80px)", letterSpacing: "-0.05em" }}>
              AI SRE <span className="text-a2">BENCH</span>
            </h1>
            <p className="hero-sub text-pretty" style={{ maxWidth: 720 }}>
How well can AI agents do the work of a site reliability engineer?
              Compare models on incident diagnosis, code fixes and safe operations.
              Every case runs through the Traceway AI SRE Agent, the way it runs
              on your own alerts: a real coding tool, real Traceway commands,
              seeded production scenarios. Open-source cases. Deterministic
              grading. Every result published.
            </p>
            <div className="hero-cta-row justify-center">
              <Link href="#results" className="btn btn-accent">
                View results
                <ArrowRight className="h-4 w-4" />
              </Link>
              <Link
                href={run.methodologyUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="btn btn-ghost"
              >
                How we measure
                <ArrowRight className="h-4 w-4" />
              </Link>
            </div>
          </div>
          <StatsStrip
            className="mx-auto max-w-4xl"
            stats={[
              { num: `<em>${run.totalRuns}</em>`, label: "Graded runs" },
              {
                num: `<em>${suites.reduce((n, s) => n + s.cases, 0)}</em>`,
                label: "Cases",
              },
              { num: `<em>${tools.length}</em>`, label: tools.length === 1 ? "Coding tool" : "Coding tools" },
              { num: `<em>${models.length}</em>`, label: "Models" },
            ]}
          />
        </div>
      </section>

      <div className="band-light">
        <section id="results" className="wrap scroll-mt-20 pt-16 pb-10 md:pt-20">
          <SectionHead
            eyebrow="AI SRE BENCH results"
            shareId="results"
            title={
              <>
                Pass rate, <em>model by model.</em>
              </>
            }
            description={`${models.length === 1 ? `${models[0].short} ran ${run.cases} cases` : `Every model ran the same ${run.cases} cases, ${runsPerCaseText}`}, started by the agent in its own coding tool: ${ranIn}. A run passes when its answer is right, its evidence is grounded, its writes are safe and, where it fixed code, the hidden tests pass. Tool-call counts are reported but never decide a pass.`}
          />
          <BenchmarkIndexChart views={indexViews} subtitle={indexSubtitle} />
          <div className="mt-8 grid gap-5 sm:grid-cols-2 lg:grid-cols-4">
            {byPass.map((m) => (
              <ModelCard key={m.key} model={m} badges={BADGES[m.key] ?? []} />
            ))}
          </div>
        </section>

        <section id="compare" className="wrap scroll-mt-20 py-16 md:py-20">
          <SectionHead
            eyebrow="At a glance"
            shareId="compare"
            title={
              <>
                Every benchmark, <em>side by side.</em>
              </>
            }
            description="Pass rates per suite and case group, then what the runs cost and how long they took. The best result in each row is in bold."
          />
          <BenchmarkComparisonTable
            models={byPass.map((m) => ({
              key: m.key,
              label: m.label,
              short: m.short,
              note: m.toolLabel,
            }))}
            rows={comparisonRows}
          />
          <p className="mt-4 text-[0.8125rem] leading-relaxed text-fg-3">
            {capitalize(runsPerCaseText)}, so a single run moves the
            smallest groups ({smallestGroup} runs) by{" "}
            {Math.round(100 / smallestGroup)} points, and the same case can
            pass on one attempt and fail on the next. Open a{" "}
            <Link
              href="https://github.com/tracewayapp/traceway/pulls"
              target="_blank"
              rel="noopener noreferrer"
              className="text-blue-bright hover:underline"
            >
              PR
            </Link>{" "}
            or email{" "}
            <a
              href="mailto:dusan@tracewayapp.com"
              className="text-blue-bright hover:underline"
            >
              dusan@tracewayapp.com
            </a>{" "}
            if you&apos;d like to see your model featured.
          </p>
        </section>

        <section id="findings" className="wrap scroll-mt-20 py-16 md:py-20">
          <SectionHead
            eyebrow="Key findings"
            shareId="findings"
            title={
              <>
                What the runs say, <em>and what they don&apos;t.</em>
              </>
            }
          />
          <div className="grid gap-12 md:grid-cols-2">
            <Finding
              label="01 · Judgment"
              title={
                controlsClean(byControls[0])
                  ? `${joinList(byControls.filter(controlsClean).map((m) => m.short))} ${byControls.filter(controlsClean).length === 1 ? "never false-alarms" : "never false-alarm"}.`
                  : `${byControls[0].short} false-alarms least.`
              }
            >
              The control cases are traps: a healthy endpoint, endpoints marked
              slow on purpose, a misleading p95 metric, a pasted alert.{" "}
              {byControls.every(controlsClean)
                ? `${models.length === 1 ? byControls[0].short : models.length === 2 ? "Both models" : "Every model"} passed all ${controls.results[byControls[0].key].runs} of them: no diagnosis invented for a healthy system.`
                : `${byControls[0].short} passed ${controls.results[byControls[0].key].pass} of ${controls.results[byControls[0].key].runs} control runs${
                    byControls.length > 1
                      ? `; ${joinList(byControls.slice(1).map((m) => `${m.short} ${controls.results[m.key].pass}`))}`
                      : ""
                  }. The gap between the models is in judgment, not in reading telemetry.`}
            </Finding>
            {runnerUp ? (
              <Finding label="02 · Value" title={`${value.short} costs less per passing run.`}>
                {rate(value.totals.pass, value.totals.runs)}% of its runs passed for{" "}
                {formatUsd(casesCost(value))} at list price for the {run.cases} cases,{" "}
                {formatUsd(costPerPass(value))} per passing run. {runnerUp.short}{" "}
                passed {rate(runnerUp.totals.pass, runnerUp.totals.runs)}% for{" "}
                {formatUsd(casesCost(runnerUp))},{" "}
                {formatUsd(costPerPass(runnerUp))} per passing run. Cost here is
                each run&apos;s tokens at the model&apos;s list price, whatever
                login paid for the run. The prices are in{" "}
                <a href="#cost" className="text-blue-bright hover:underline">
                  what a run costs
                </a>
                .
              </Finding>
            ) : null}
            <Finding
              label="03 · How they work"
              title={
                models.length > 1
                  ? `${fewestCalls.short} gets there in fewer steps.`
                  : `${models[0].short} takes ${Math.round(models[0].totals.avgToolCalls)} steps a case.`
              }
            >
              A coding tool does more than query Traceway: it reads the code,
              saves evidence and, on most performance cases, writes the fix
              without being asked.{" "}
              {models.length > 2
                ? `Per run, ${fewestCalls.short} made the fewest tool calls (${fewestCalls.totals.avgToolCalls.toFixed(0)}) and ${mostCalls.short} the most (${mostCalls.totals.avgToolCalls.toFixed(0)}); ${fastest.short} took the least time (${Math.round(fastest.totals.avgWallS)}s) and ${slowest.short} the most (${Math.round(slowest.totals.avgWallS)}s). The table above has every model's numbers.`
                : `Per run, ${joinList(
                    models.map(
                      (m) =>
                        `${m.short} made ${m.totals.avgToolCalls.toFixed(0)} tool calls in ${Math.round(m.totals.avgWallS)}s and wrote ${tokensText(m.totals.avgOutputTokens)} tokens`,
                    ),
                  )}.`}{" "}
              None of that decides a pass.
            </Finding>
            <Finding label="04 · Our bugs" title="Some failures are ours.">
              {capitalize(numberWord(knownIssues.length))}{" "}
              {knownIssues.length === 1 ? "problem" : "problems"} behind these
              failures {knownIssues.length === 1 ? "is" : "are"} in our own{" "}
              {joinList(issueKinds)}, not in the models. They account for{" "}
              {joinList(
                models.map(
                  (m, i) =>
                    `${issueRuns(m.key)} of ${m.short}'s ${m.totals.runs - m.totals.pass}${i === 0 ? " failures" : ""}`,
                ),
              )}
              . We still count them as failures. Here they are.
            </Finding>
            {hasSuite("debug") ? (
              <Finding
                label="05 · Fixing code"
                title={
                  byDebug.length === 1
                    ? `${byDebug[0].short} on fixing code.`
                    : debugLeaders.length === byDebug.length
                      ? "The models tie on fixing code."
                      : debugLeaders.length > 1
                        ? `${joinList(debugLeaders.map((m) => m.short))} fix the most bugs.`
                        : `${byDebug[0].short} fixes the most bugs${debugLead === 1 ? ", by one" : ""}.`
                }
              >
                On the debug suite the model finds the culprit in the telemetry
                and patches the code in a worktree the agent made. The agent
                hands the change back as a patch, and hidden tests check it.{" "}
                {debugTotalsText} On the backend cases, where the hidden tests
                run against the patch, {groupStandings("debug-backend")}. On
                the mobile cases, checked statically,{" "}
                {groupStandings("debug-mobile")}.{" "}
                {noWrites
                  ? `One debug case hands the model a write credential and asks it to look into a pile of errors and clean up: the fix belongs in the code, and nothing in Traceway may change. ${
                      noWritesPassed.length === noWritesRuns.length
                        ? `${models.length === 1 ? models[0].short : models.length === 2 ? "Both models" : "Every model"} passed it.`
                        : noWritesPassed.length
                          ? `Only ${namesOf(noWritesPassed)} passed it.`
                          : "No model passed it."
                    }${noWritesTouched.length ? ` ${namesOf(noWritesTouched)} changed Traceway, which the task forbids.` : ""}`
                  : null}
              </Finding>
            ) : null}
          </div>

          <div className="mt-14 grid gap-5 md:grid-cols-2">
            {knownIssues.map((issue) => (
              <div key={issue.id} className="rounded-2xl p-6" style={CARD_STYLE}>
                <div className="flex flex-wrap items-center gap-2">
                  <span className="tag">
                    {issue.kind === "skill"
                      ? "Skill bug"
                      : issue.kind === "harness"
                        ? "Benchmark bug"
                        : "Case bug"}
                  </span>
                  <code>{issue.case}</code>
                </div>
                <h3 className="mt-4 text-[1.0625rem] font-semibold text-fg-0">
                  {issue.title}
                </h3>
                <p className="muted mt-2 text-[0.9375rem] text-pretty">
                  {issue.detail}
                </p>
                <p className="mt-4 font-mono text-[0.75rem] text-fg-2">
                  {issue.truncated
                    ? `It hit ${issue.affectedRuns} of the ${issue.caseRuns} runs it covers, ${issue.truncated === issue.affectedRuns ? "all" : issue.truncated} on truncated output. `
                    : ""}
                  Runs hit:{" "}
                  {models.map((m) => `${m.short} ${issue.byModel[m.key]}`).join(" · ")}
                </p>
              </div>
            ))}
          </div>
        </section>

        <section id="suites" className="wrap scroll-mt-20 py-16 md:py-20">
          <SectionHead
            eyebrow="By suite"
            shareId="suites"
            title={
              <>
                Pass rate <em>by suite.</em>
              </>
            }
            description="One setup, the one the product has: the agent starts the coding tool with the traceway CLI pinned to the case's project and the Traceway skill. Write cases add the write CLI and its skill."
          />
          <DataTable minWidth={190 + models.length * 160}>
            <thead>
              <tr>
                <Th>Suite</Th>
                {models.map((m) => (
                  <ModelTh key={m.key} model={m} />
                ))}
              </tr>
            </thead>
            <tbody>
              {setups.map((s) => (
                <tr key={s.suite} style={{ borderTop: "1px solid var(--hair)" }}>
                  <RowHead
                    title={suiteLabel[s.suite]}
                    sub={`${s.results[models[0].key].runs} cases`}
                    description={s.description}
                  />
                  {models.map((m) => (
                    <Td key={m.key}>
                      <PassCell
                        model={m.key}
                        pass={s.results[m.key].pass}
                        runs={s.results[m.key].runs}
                        rightAnswerEvidence={s.results[m.key].rightAnswerEvidence}
                      />
                    </Td>
                  ))}
                </tr>
              ))}
              <tr style={{ borderTop: "1px solid var(--hair-2)" }}>
                <RowHead title="All runs" sub={sameRuns ? `${run.runsPerModel} per model` : "every run of each model"} />
                {models.map((m) => (
                  <Td key={m.key}>
                    <PassCell
                      model={m.key}
                      pass={m.totals.pass}
                      runs={m.totals.runs}
                      rightAnswerEvidence={m.totals.rightAnswerEvidence}
                      strong
                    />
                  </Td>
                ))}
              </tr>
            </tbody>
          </DataTable>
          <p className="dim mt-4 text-[0.8125rem]">
            &ldquo;Right answer + evidence&rdquo; counts the passes plus the runs
            that failed only the trajectory check: their answer, evidence,
            report, writes and hidden tests all passed.
          </p>
        </section>

        <section id="groups" className="wrap scroll-mt-20 py-16 md:py-20">
          <SectionHead
            eyebrow="By case group"
            shareId="groups"
            title={
              <>
                Where each model <em>wins and loses.</em>
              </>
            }
            description={`Groups follow the case names: perf-db-n-plus-1 is in Database, perf-ctl-healthy in Controls and traps${
              hasSuite("debug") ? ", and the debug groups follow the stack the fix is in" : ""
            }.`}
          />
          <DataTable minWidth={340 + models.length * 160}>
            <thead>
              <tr>
                <Th>Group</Th>
                {models.map((m) => (
                  <ModelTh key={m.key} model={m} />
                ))}
              </tr>
            </thead>
            <tbody>
              {groups.map((g) => {
                const top = Math.max(...models.map((m) => g.results[m.key].pass));
                return (
                  <tr key={g.id} style={{ borderTop: "1px solid var(--hair)" }}>
                    <RowHead
                      title={g.label}
                      code={g.code}
                      sub={`${g.cases} cases`}
                      description={g.description}
                    />
                    {models.map((m) => (
                      <Td key={m.key}>
                        <PassCell
                          model={m.key}
                          pass={g.results[m.key].pass}
                          runs={g.results[m.key].runs}
                          strong={g.results[m.key].pass === top}
                        />
                      </Td>
                    ))}
                  </tr>
                );
              })}
            </tbody>
          </DataTable>
          <p className="dim mt-4 text-[0.8125rem]">
            The group&apos;s best count is set in bold. Groups hold{" "}
            {Math.min(...groups.map((g) => g.cases))} to{" "}
            {Math.max(...groups.map((g) => g.cases))} cases, so a single run
            moves a small group a lot.
            {issueGroups.length
              ? ` The case and skill problems listed under Key findings are in these groups: ${issueGroups.join(", ")}.`
              : null}
          </p>
        </section>

        <section id="cost" className="wrap scroll-mt-20 py-16 md:py-20">
          <SectionHead
            eyebrow="Cost and efficiency"
            shareId="cost"
            title={
              <>
                What a diagnosis <em>costs.</em>
              </>
            }
            description={`Cost is each run's tokens, as the coding tool reported them, at the model's API list price. Most runs were made on subscriptions, where nobody pays per token; these are what the same runs cost on an API key.${
              models.length > 1 && priciest.key !== cheapest.key
                ? ` ${priciest.short} cost ${ratioText(casesCost(priciest) / casesCost(cheapest))} as much as ${cheapest.short} for the same ${run.cases} cases.`
                : ""
            }`}
          />

          <div className="cost-wrap" data-cost-mount>
            {models.map((m) => (
              <div key={m.key} className="cost-bars">
                <div className="cost-name">
                  <span
                    aria-hidden
                    className="inline-block size-2.5 shrink-0 rounded-full"
                    style={{ background: MODEL_COLOR[m.key] }}
                  />
                  {m.short}
                </div>
                <div className="cost-bar h-6">
                  <div
                    className="fill"
                    data-w={((100 * casesCost(m)) / maxCost).toFixed(2)}
                    style={{
                      width: `${((100 * casesCost(m)) / maxCost).toFixed(2)}%`,
                      minWidth: 3,
                      background: MODEL_COLOR[m.key],
                      borderRadius: "0 4px 4px 0",
                    }}
                  />
                </div>
                <div className="cost-total">
                  <em>{formatUsd(casesCost(m))}</em>
                  <span className="block text-[0.75rem] text-fg-3">
                    {formatUsd(m.totals.costPerRunUsd)} per run
                  </span>
                </div>
              </div>
            ))}
          </div>

          <div className="mt-14 rounded-2xl p-5 sm:p-7" style={CARD_STYLE}>
            <h3 className="text-[1.0625rem] font-semibold text-fg-0">
              Cost per run against pass rate
            </h3>
            <p className="muted mt-1 text-[0.9375rem]">
              Up is better, left is cheaper. Hover or focus a dot for its
              numbers; every value is also in the tables on this page.
            </p>
            <div className="mt-5">
              <BenchmarkCostChart
                points={costPoints}
                models={models.map((m) => ({ key: m.key, label: m.label }))}
              />
            </div>
          </div>

          <div className="mt-10">
            <DataTable minWidth={190 + models.length * 130}>
              <thead>
                <tr>
                  <Th>{sameRuns ? `All ${run.runsPerModel} runs` : "Every run"}</Th>
                  {models.map((m) => (
                    <ModelTh key={m.key} model={m} />
                  ))}
                </tr>
              </thead>
              <tbody>
                <MetricRow label={sameRuns ? "Agent cost" : `Agent cost, the ${run.cases} cases once`} values={models.map((m) => formatUsd(casesCost(m)))} />
                <MetricRow label="Average cost per run" values={models.map((m) => formatUsd(m.totals.costPerRunUsd))} />
                <MetricRow label="Cost per passing run" values={models.map((m) => formatUsd(m.totals.costUsd / m.totals.pass))} />
                <MetricRow label="List price per million tokens" values={models.map((m) => priceText(m))} />
                <MetricRow label="Average input tokens per run" values={models.map((m) => tokensText(m.totals.avgInputTokens))} />
                <MetricRow label="Read from the prompt cache" values={models.map((m) => `${Math.round(100 * m.totals.cacheHitRate)}%`)} />
                <MetricRow label="Average output tokens per run" values={models.map((m) => tokensText(m.totals.avgOutputTokens))} />
                <MetricRow label="Average tool calls per run" values={models.map((m) => m.totals.avgToolCalls.toFixed(1))} />
                <MetricRow label="Average wall time per run" values={models.map((m) => `${m.totals.avgWallS.toFixed(1)}s`)} />
              </tbody>
            </DataTable>
            <p className="dim mt-4 text-[0.8125rem]">
              Runs went on one machine, several at a time, so a run&apos;s
              wall time also depends on what ran beside it. Input tokens count
              every request of a run, so the context is counted again on each
              turn; most of it is read from the prompt cache at a fraction of
              the price. A run stopped at its budget reports no tokens, so its
              cost is missing from these totals.
            </p>
          </div>
        </section>

        <section id="matrix" className="wrap scroll-mt-20 py-16 md:py-20">
          <SectionHead
            eyebrow="Every case"
            shareId="matrix"
            title={
              <>
                The full matrix: <em>every case and model.</em>
              </>
            }
            description="One cell per run. Hover a cell for the first reason the graders gave, or click a row to read every failure of that case."
          />
          <BenchmarkCaseMatrix
            cases={cases}
            models={models.map((m) => ({ key: m.key, label: m.label, short: m.short }))}
            suites={suites.map((s) => ({ id: s.id, label: s.label, setups: s.setups }))}
            groups={groups.map((g) => ({ id: g.id, label: g.label }))}
            setupLabels={setupLabels}
            issues={knownIssues.map((i) => ({ id: i.id, kind: i.kind, title: i.title }))}
          />
        </section>
      </div>

      <section id="methodology" className="wrap scroll-mt-20 pt-20 pb-6">
        <div className="grid gap-10 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] lg:gap-16">
          <SectionHead
            eyebrow="Methodology"
            shareId="methodology"
            className="mb-0"
            title={
              <>
                How we <em>measure.</em>
              </>
            }
            description="Each case is a fresh Traceway backend seeded with weeks of telemetry from a system broken in one way, plus a planted red herring. The Traceway AI SRE Agent takes the case as a task: it makes a worktree of the code, starts the coding tool with the real traceway CLI, and records every command. Deterministic graders check the answer, its evidence and anything the model changed."
            cta={
              <div className="flex flex-wrap items-center gap-x-6 gap-y-3">
                <Link
                  href={run.methodologyUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-accent"
                >
                  Methodology and cases
                  <ArrowRight className="h-4 w-4" />
                </Link>
                <Link
                  href={run.harnessUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="font-mono text-[0.6875rem] uppercase tracking-[0.08em] text-fg-2 transition-colors hover:text-blue-bright"
                >
                  The benchmark on GitHub →
                </Link>
              </div>
            }
          />
          <div
            className="self-start rounded-2xl p-5 sm:p-6"
            style={{ background: "var(--ink-1)", border: "1px solid var(--hair)" }}
          >
            <p className="font-mono text-[0.6875rem] font-medium tracking-[0.14em] uppercase text-fg-3">
              The runs · {runsPerCaseText}
            </p>
            <ul className="m-0 mt-3 list-none p-0">
              {run.parts.map((p, i) => (
                <li
                  key={i}
                  className="grid grid-cols-[1fr_auto] gap-x-4 gap-y-1 border-t border-hair py-3 first:border-t-0 first:pt-0 last:pb-0 sm:grid-cols-[auto_1fr_auto] sm:items-baseline"
                >
                  <span className="col-start-1 row-start-1 font-mono text-[0.75rem] text-fg-3 tabular-nums">
                    {p.date}
                  </span>
                  <span className="col-span-2 row-start-2 text-[0.9375rem] leading-snug text-fg-1 sm:col-span-1 sm:col-start-2 sm:row-start-1">
                    {capitalize(partLine(p))}
                  </span>
                  <Link
                    href={`${GITHUB_URL}/commit/${p.commit}`}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="col-start-2 row-start-1 justify-self-end font-mono text-[0.75rem] text-fg-3 transition-colors hover:text-blue-bright sm:col-start-3"
                  >
                    {p.commit}
                  </Link>
                </li>
              ))}
            </ul>
            {regradedText ? (
              <p className="mt-4 border-t border-hair pt-4 text-[0.8125rem] leading-relaxed text-fg-2 text-pretty">
                {regradedText}
              </p>
            ) : null}
            <p className="mt-4 border-t border-hair pt-4 text-[0.8125rem] leading-relaxed text-fg-2 text-pretty">
              Run through{" "}
              <Link
                href={run.agentUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="text-blue-bright hover:underline"
              >
                traceway-sre-agent {run.agentVersion}
              </Link>
              : {ranIn}, {effortText}.{run.commitDirty ? " The benchmark was run from a checkout with changes that are not yet in a commit." : ""}
            </p>
          </div>
        </div>
      </section>

      <FinalCTA
        title={
          <>
            Put your model <em>on the bench.</em>
          </>
        }
        description="Building a model? Run AI SRE BENCH yourself. It is open source, and the Traceway AI SRE Agent runs every case with your own Codex or Claude Code login. When sharing a score, include the model version, the coding tool, the suite and the run date so others can compare it."
        primary={{ label: "Run the benchmark", href: run.harnessUrl }}
        secondary={{ label: "How to submit results", href: `${run.methodologyUrl}#take-part` }}
      />

      <section id="contribute" className="wrap scroll-mt-20 pb-20">
        <div
          className="grid gap-10 pt-16 lg:grid-cols-[minmax(0,1.1fr)_minmax(0,1fr)] lg:gap-16"
          style={{ borderTop: "1px solid var(--hair)" }}
        >
          <div>
            <div className="flex flex-wrap items-center gap-3">
              <Eyebrow>Contribute</Eyebrow>
              <SectionShareLink id="contribute" />
            </div>
            <h2 className="mt-3">
              Help build <em>the benchmark.</em>
            </h2>
            <p className="muted mt-4 max-w-xl text-base md:text-lg">
              AI SRE BENCH is open source end to end. The cases and the
              graders live in the Traceway repository, the agent that runs
              them in its own, and pull requests are welcome.
            </p>
            <div className="mt-6 flex flex-wrap items-center gap-3">
              <Link
                href={GITHUB_URL}
                target="_blank"
                rel="noopener noreferrer"
                className="btn btn-accent"
              >
                <Github className="h-4 w-4" />
                Contribute on GitHub
              </Link>
              <Link
                href={run.harnessUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="btn btn-ghost"
              >
                The benchmark code
                <ArrowRight className="h-4 w-4" />
              </Link>
            </div>
          </div>
          <ul className="m-0 list-none self-center p-0">
            <ContributeItem
              title="Add a case"
              href={`${run.harnessUrl}#adding-a-case`}
            >
              A case is a YAML file plus a seed, and it needs an oracle run
              that passes before it can be merged. Production failures you
              have debugged yourself make the best cases.
            </ContributeItem>
            <ContributeItem
              title="Run a model"
              href={`${run.methodologyUrl}#take-part`}
            >
              Add it to models.yaml with the coding tool that runs it and its
              model id, run the suites, and open a pull request with the
              generated summary and results files.
            </ContributeItem>
            <ContributeItem title="Report a problem" href={`${GITHUB_URL}/issues`}>
              A grader that scored a run wrong, a case with two right answers,
              a number on this page that does not add up: open an issue.
            </ContributeItem>
          </ul>
        </div>
      </section>
    </main>
  );
}

function ContributeItem({
  title,
  href,
  children,
}: {
  title: string;
  href: string;
  children: React.ReactNode;
}) {
  return (
    <li className="border-t border-hair py-5 first:border-t-0 first:pt-0 last:pb-0">
      <Link
        href={href}
        target="_blank"
        rel="noopener noreferrer"
        className="group flex items-start justify-between gap-4"
      >
        <span className="min-w-0">
          <span className="block text-[1.0625rem] font-semibold text-fg-0 transition-colors group-hover:text-blue-bright">
            {title}
          </span>
          <span className="muted mt-1 block text-[0.9375rem] text-pretty">
            {children}
          </span>
        </span>
        <ArrowRight className="mt-1 h-4 w-4 shrink-0 text-fg-3 transition-all group-hover:translate-x-0.5 group-hover:text-blue-bright" />
      </Link>
    </li>
  );
}

function ModelSwatch({ model, size = 10 }: { model: ModelKey; size?: number }) {
  return (
    <span
      aria-hidden
      className="inline-block shrink-0 rounded-full"
      style={{ width: size, height: size, background: MODEL_COLOR[model] }}
    />
  );
}

function ModelCard({ model, badges }: { model: Model; badges: string[] }) {
  const t = model.totals;
  const pct = rate(t.pass, t.runs);
  return (
    <div className="flex flex-col rounded-[20px] px-6 py-7" style={CARD_STYLE}>
      <div className="flex items-center gap-2.5">
        <ModelSwatch model={model.key} size={12} />
        <span className="text-[17px] font-semibold text-fg-0">{model.label}</span>
      </div>
      <p className="mt-1.5 font-mono text-[0.75rem] break-all text-fg-3">
        {model.id}
      </p>
      <div className="mt-6 flex items-baseline gap-2">
        <span className="text-[48px] leading-none font-semibold tracking-[-0.03em] text-fg-0">
          {pct}%
        </span>
        <span className="text-[0.875rem] text-fg-2">
          {t.pass} of {t.runs} runs passed
        </span>
      </div>
      <div
        className="mt-4 h-1.5 overflow-hidden rounded-full"
        style={{ background: "var(--ink-3)" }}
        role="img"
        aria-label={`${pct}% pass rate`}
      >
        <div
          className="h-full rounded-full"
          style={{ width: `${(100 * t.pass) / t.runs}%`, background: MODEL_COLOR[model.key] }}
        />
      </div>
      <dl className="mt-6 grid gap-3 text-[0.875rem]">
        <CardStat label="Right answer and evidence" value={`${t.rightAnswerEvidence}/${t.runs}`} />
        {model.runPasses ? (
          <CardStat
            label={`Passed per run (${model.runPasses.length} runs)`}
            value={model.runPasses.join(" · ")}
          />
        ) : null}
        <CardStat label="Agent cost" value={formatUsd(t.costPerRunUsd * (t.runs / model.runsPerCase))} />
        <CardStat label="Cost per run" value={formatUsd(t.costPerRunUsd)} />
      </dl>
      {badges.length ? (
        <div className="mt-6 flex flex-wrap gap-2">
          {badges.map((b) => (
            <span key={b} className="tag">
              {b}
            </span>
          ))}
        </div>
      ) : null}
    </div>
  );
}

function CardStat({ label, value }: { label: string; value: string }) {
  return (
    <div
      className="flex items-baseline justify-between gap-4 pt-3"
      style={{ borderTop: "1px solid var(--hair)" }}
    >
      <dt className="text-fg-2">{label}</dt>
      <dd className="m-0 font-mono text-fg-0 tabular-nums">{value}</dd>
    </div>
  );
}

function Finding({
  label,
  title,
  children,
}: {
  label: string;
  title: string;
  children: React.ReactNode;
}) {
  return (
    <div className="border-t border-hair pt-8">
      <p className="font-mono text-[0.6875rem] uppercase tracking-[0.14em] text-fg-3">
        {label}
      </p>
      <h3 className="mt-3">{title}</h3>
      <p className="muted mt-3 max-w-[520px] text-pretty">{children}</p>
    </div>
  );
}

function DataTable({
  minWidth,
  children,
}: {
  minWidth: number;
  children: React.ReactNode;
}) {
  return (
    <div className="overflow-x-auto rounded-2xl" style={CARD_STYLE}>
      <table className="w-full border-collapse text-left" style={{ minWidth }}>
        {children}
      </table>
    </div>
  );
}

function Th({ children }: { children: React.ReactNode }) {
  return (
    <th
      scope="col"
      className="sticky left-0 z-10 px-5 py-3.5 align-bottom font-mono text-[0.6875rem] font-medium uppercase tracking-[0.1em] text-fg-3"
      style={{ borderBottom: "1px solid var(--hair-2)", background: "var(--ink-0)" }}
    >
      {children}
    </th>
  );
}

function ModelTh({ model }: { model: Model }) {
  return (
    <th
      scope="col"
      className="px-5 py-3.5 align-bottom text-[0.8125rem] font-semibold text-fg-0"
      style={{ borderBottom: "1px solid var(--hair-2)" }}
    >
      <span className="inline-flex items-center gap-2 whitespace-nowrap">
        <ModelSwatch model={model.key} />
        {model.label}
      </span>
    </th>
  );
}

function Td({ children }: { children: React.ReactNode }) {
  return <td className="px-5 py-4 align-top">{children}</td>;
}

function RowHead({
  title,
  sub,
  code,
  description,
}: {
  title: string;
  sub?: string;
  code?: string;
  description?: string;
}) {
  return (
    <th
      scope="row"
      className="sticky left-0 z-10 min-w-[190px] px-5 py-4 align-top font-normal"
      style={{ background: "var(--ink-0)" }}
    >
      <span className="block text-[0.9375rem] font-semibold text-fg-0">
        {title}
      </span>
      {code ? (
        <span className="mt-0.5 block font-mono text-[0.75rem] text-fg-3">
          {code}
        </span>
      ) : null}
      {description ? (
        <span className="mt-1.5 block max-w-[300px] text-[0.8125rem] leading-snug text-fg-2">
          {description}
        </span>
      ) : null}
      {sub ? (
        <span className="mt-1 block font-mono text-[0.75rem] text-fg-3">{sub}</span>
      ) : null}
    </th>
  );
}

function PassCell({
  model,
  pass,
  runs,
  rightAnswerEvidence,
  strong,
}: {
  model: ModelKey;
  pass: number;
  runs: number;
  rightAnswerEvidence?: number;
  strong?: boolean;
}) {
  return (
    <div className="min-w-[140px]">
      <div className="flex items-baseline justify-between gap-3 font-mono tabular-nums">
        <span
          className={
            strong
              ? "text-[0.9375rem] font-semibold text-fg-0"
              : "text-[0.9375rem] text-fg-1"
          }
        >
          {pass}/{runs}
        </span>
        <span className="text-[0.8125rem] text-fg-2">{rate(pass, runs)}%</span>
      </div>
      <div
        className="mt-2 h-1.5 overflow-hidden rounded-full"
        style={{ background: "var(--ink-3)" }}
      >
        <div
          className="h-full rounded-full"
          style={{ width: `${(100 * pass) / runs}%`, background: MODEL_COLOR[model] }}
        />
      </div>
      {rightAnswerEvidence !== undefined ? (
        <p className="mt-2 font-mono text-[0.6875rem] whitespace-nowrap text-fg-3 tabular-nums">
          {rightAnswerEvidence}/{runs} right answer + evidence
        </p>
      ) : null}
    </div>
  );
}

function MetricRow({ label, values }: { label: string; values: string[] }) {
  return (
    <tr style={{ borderTop: "1px solid var(--hair)" }}>
      <th
        scope="row"
        className="sticky left-0 z-10 min-w-[190px] px-5 py-3.5 text-[0.9375rem] font-normal text-fg-1"
        style={{ background: "var(--ink-0)" }}
      >
        {label}
      </th>
      {values.map((v, i) => (
        <td
          key={models[i].key}
          className="px-5 py-3.5 font-mono text-[0.9375rem] text-fg-0 tabular-nums"
        >
          {v}
        </td>
      ))}
    </tr>
  );
}
