import Link from "next/link";
import type { Metadata } from "next";
import { ArrowRight, Github } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { TopShade } from "@/components/band-decor";
import { Terminal } from "@/components/terminal";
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
import { BenchHeroCard } from "@/components/proposals/benchmarks/bench-card";
import { Chapter } from "@/components/proposals/benchmarks/chapter";
import { ShareHeading } from "@/components/proposals/benchmarks/share-heading";
import { CobaltCall } from "@/components/cobalt-call";
import { BENCHMARK } from "@/lib/benchmark-data";
import {
  MODEL_COLOR,
  formatUsd,
  numberWord,
  rate,
} from "@/lib/benchmark-format";
import type { Model, ModelKey } from "@/lib/benchmarks";
import { GITHUB_URL } from "@/lib/links";
import { cn } from "@/lib/utils";

const { run, models, suites, setups, groups, knownIssues, cases } = BENCHMARK;

const modelByKey = Object.fromEntries(models.map((m) => [m.key, m])) as Record<
  ModelKey,
  Model
>;
// A case run more than once has one matrix column per run: "sre-agent#2".
const setupLabels: Record<string, string> = Object.fromEntries(
  setups.flatMap((s) => [
    [s.arm, s.label],
    ...[...Array(run.runsPerCase)].map((_, i) => [
      `${s.arm}#${i + 1}`,
      `Run ${i + 1}`,
    ]),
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
  ? `Every transcript regraded on ${run.regraded}, so no number mixes two grader versions.`
  : "";
const reportUrl = `${GITHUB_URL}/blob/main/website/content/benchmarks/${run.date}.md`;
const runDates = [...new Set(run.parts.map((p) => p.date))].sort();
// The coding tools the agent started: each model runs in one. Codex through
// OpenRouter is still Codex.
const tools = [...new Set(models.map((m) => m.tool))];
// "each at medium effort", or the most common effort and the exceptions:
// "at medium effort, and the model's default for DeepSeek Flash (OpenCode)".
const effortText = (() => {
  const efforts = [...new Set(models.map((m) => m.reasoningEffort))];
  const phrase = (e: string) =>
    e === "default" ? "the model's default" : `${e} effort`;
  if (efforts.length === 1) return `each at ${phrase(efforts[0])}`;
  const count = (e: string) =>
    models.filter((m) => m.reasoningEffort === e).length;
  const main = efforts.reduce((a, b) => (count(b) > count(a) ? b : a));
  const others = efforts
    .filter((e) => e !== main)
    .map(
      (e) =>
        `${phrase(e)} for ${joinList(models.filter((m) => m.reasoningEffort === e).map((m) => m.short))}`,
    );
  return `at ${phrase(main)}, and ${joinList(others)}`;
})();
const totalCases = suites.reduce((n, s) => n + s.cases, 0);
// "one run per case", or "three runs per case for Haiku and Luna, one for the rest".
const RUN_WORDS = ["", "one run", "two runs", "three runs"];
const runWord = (n: number) => RUN_WORDS[n] ?? `${n} runs`;
const runCounts = [...new Set(models.map((m) => m.runsPerCase))].sort(
  (a, b) => b - a,
);
const runsPerCaseText =
  runCounts.length === 1
    ? `${runWord(runCounts[0])} per case`
    : `${runWord(runCounts[0])} per case for ${joinList(
        models
          .filter((m) => m.runsPerCase === runCounts[0])
          .map((m) => m.short),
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
const hasSuite = (id: string) => suites.some((s) => s.id === id);
const cheapest = pickBy(casesCost, "min");
const priciest = pickBy(casesCost, "max");
const fastest = pickBy((m) => m.totals.avgWallS, "min");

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
const controlsClean = (m: Model) =>
  controls.results[m.key].pass === controls.results[m.key].runs;
const controlsLast = byControls.filter(
  (m) =>
    controls.results[m.key].pass ===
    controls.results[byControls.at(-1)!.key].pass,
);

const suitePasses = (suiteId: string, key: ModelKey) =>
  setupResult(suiteId, key).pass;
const suiteRuns = (suiteId: string, key: ModelKey) =>
  setupResult(suiteId, key).runs;
const byDebug = hasSuite("debug")
  ? [...models].sort(
      (a, b) => suitePasses("debug", b.key) - suitePasses("debug", a.key),
    )
  : [];
const debugLeaders = byDebug.filter(
  (m) => suitePasses("debug", m.key) === suitePasses("debug", byDebug[0].key),
);
const noWrites = cases.find((c) => c.id === "debug-no-writes");
const noWritesRuns = noWrites
  ? models.flatMap((m) =>
      Object.values(noWrites.runs[m.key]).map((r) => ({ model: m, run: r })),
    )
  : [];
const noWritesPassed = noWritesRuns.filter((x) => x.run.status === "pass");
const namesOf = (xs: typeof noWritesRuns) =>
  joinList(xs.map((x) => x.model.short));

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
const groupRightAnswer = (groupId: string, key: ModelKey) =>
  cases
    .filter((c) => c.group === groupId)
    .flatMap((c) => Object.values(c.runs[key]))
    .filter((r) => r.kind === "pass" || r.kind === "trajectory").length;

const indexViews: IndexView[] = [
  {
    id: "overall",
    tab: "All runs",
    title: sameRuns
      ? `by model, all ${run.runsPerModel} runs`
      : "by model, every run",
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

const indexSubtitle = `${joinList(runDates)} · ${suites
  .map((s) => `${s.label} ${s.cases}`)
  .join(" · ")} · graded by code`;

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
  n >= 999_500
    ? `${(n / 1_000_000).toFixed(2)}M`
    : n >= 1000
      ? `${Math.round(n / 1000)}K`
      : String(n);
// "$4 in, $20 out per million tokens"
const usdPerMillion = (n: number) =>
  n < 1 ? `$${n.toFixed(n < 0.1 ? 3 : 2)}` : `$${n}`;
const priceText = (m: Model) =>
  m.price
    ? `${usdPerMillion(m.price.input)} in, ${usdPerMillion(m.price.output)} out`
    : "no list price";
const ratioText = (r: number) =>
  r >= 10 ? `${Math.round(r)}×` : `${r.toFixed(1)}×`;
const comparisonRows: ComparisonRow[] = [
  ...suites.map((s) =>
    perModelRow(
      SUITE_ROW[s.id] ?? s.label,
      `${s.id} · ${s.cases} cases`,
      (k) => [passValue(setupResult(s.id, k))],
    ),
  ),
  ...GROUP_ORDER.map((id) => {
    const g = groupById[id];
    return perModelRow(g.label, `${g.code} · ${g.cases} cases`, (k) => [
      passValue(g.results[k]),
    ]);
  }),
  perModelRow(
    "Overall pass rate",
    sameRuns ? `all ${run.runsPerModel} runs` : "every run",
    (k) => [passValue(totalsOf(k))],
  ),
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
    sameRuns ? "at list price" : `the ${run.cases} cases once, at list price`,
    (k) => [
      { value: totalsOf(k).costUsd, text: formatUsd(totalsOf(k).costUsd) },
    ],
    "lower",
  ),
  perModelRow(
    "Cost per passing run",
    "cost ÷ passes",
    (k) => {
      const v = totalsOf(k).costUsd / totalsOf(k).pass;
      return [{ value: v, text: formatUsd(v) }];
    },
    "lower",
  ),
  perModelRow(
    "Time per run",
    "average wall time",
    (k) => [
      {
        value: totalsOf(k).avgWallS,
        text: `${Math.round(totalsOf(k).avgWallS)}s`,
      },
    ],
    "lower",
  ),
  perModelRow(
    "Tool calls per run",
    "average",
    (k) => [
      {
        value: totalsOf(k).avgToolCalls,
        text: totalsOf(k).avgToolCalls.toFixed(1),
      },
    ],
    "lower",
  ),
];

// The coding tools by name, for the hero's one line.
const TOOL_NAME: Record<string, string> = {
  "claude-code": "Claude Code",
  codex: "Codex",
  opencode: "OpenCode",
};
const toolNames = joinList(tools.map((t) => TOOL_NAME[t] ?? t));

const topModels = byPass.filter((m) => m.totals.pass === byPass[0].totals.pass);
const resultsTitle = `${joinList(topModels.map((m) => m.label))} passed ${byPass[0].totals.pass} of ${byPass[0].totals.runs} runs,`;

// One index-chart view per case group or suite, for the chapters.
const groupView = (id: string, tab: string): IndexView | null => {
  const g = groupById[id];
  if (!g) return null;
  return {
    id,
    tab,
    title: `on ${g.label.toLowerCase()}`,
    bars: models.map((m) => ({
      id: `${g.id}-${m.key}`,
      model: m.key,
      weights: m.weights,
      label: m.short,
      detail: m.toolLabel,
      pass: g.results[m.key].pass,
      rightAnswerEvidence: groupRightAnswer(g.id, m.key),
      runs: g.results[m.key].runs,
    })),
  };
};
const suiteView = (suiteId: string, tab: string): IndexView | null => {
  if (!hasSuite(suiteId)) return null;
  return {
    id: `suite-${suiteId}`,
    tab,
    title: `on the ${(suiteLabel[suiteId] ?? suiteId).toLowerCase()} suite`,
    bars: models.map((m) => ({
      id: `${suiteId}-${m.key}`,
      model: m.key,
      weights: m.weights,
      label: m.short,
      detail: m.toolLabel,
      pass: setupResult(suiteId, m.key).pass,
      rightAnswerEvidence: setupResult(suiteId, m.key).rightAnswerEvidence,
      runs: setupResult(suiteId, m.key).runs,
    })),
  };
};
const present = (views: (IndexView | null)[]) =>
  views.filter((v): v is IndexView => v !== null);

const trapViews = present([
  groupView("perf-ctl", "Controls and traps"),
  groupView("debug-ctl", "Debug controls"),
]);
const fixViews = present([
  suiteView("debug", "Debug suite"),
  groupView("debug-backend", "Backend fixes"),
  groupView("debug-mobile", "Mobile crashes"),
  groupView("debug-ctl", "Debug controls"),
]);

const ctlRuns = controls.results[models[0].key].runs;
const ctlLastPass = controls.results[controlsLast[0].key].pass;
const ctlClean = byControls.filter(controlsClean);
const shorts = (xs: Model[]) => joinList(xs.map((m) => m.short));
const trapsLine =
  ctlClean.length === models.length
    ? `${models.length === 1 ? models[0].short : "Every model"} passed all ${ctlRuns} trap cases, several of which have nothing to fix.`
    : ctlClean.length
      ? `${shorts(ctlClean)} passed all ${ctlRuns} trap cases, several of which have nothing to fix, and ${shorts(controlsLast)} passed ${ctlLastPass}.`
      : `${byControls[0].short} passed the most trap cases, ${controls.results[byControls[0].key].pass} of ${ctlRuns}, and ${shorts(controlsLast)} passed ${ctlLastPass}.`;

const costLine =
  models.length > 1 && priciest.key !== cheapest.key
    ? `${priciest.short} costs ${ratioText(casesCost(priciest) / casesCost(cheapest))} as much as ${cheapest.short} for the same ${run.cases} cases, and ${value.short} costs the least per passing run at ${formatUsd(costPerPass(value))}.`
    : `${models[0].short} costs ${formatUsd(casesCost(models[0]))} for the ${run.cases} cases.`;

const fixesLine = hasSuite("debug")
  ? `Hidden tests check every patch, and ${
      debugLeaders.length === byDebug.length && byDebug.length > 1
        ? "every model"
        : shorts(debugLeaders)
    } passed ${suitePasses("debug", debugLeaders[0].key)} of ${suiteRuns("debug", debugLeaders[0].key)} debug cases.`
  : "";
const noWritesCase = `the case that hands over a write credential and asks to “clean up”, where the right answer changes nothing in Traceway`;
const noWritesText = noWrites
  ? noWritesPassed.length === noWritesRuns.length
    ? `Every model passed ${noWritesCase}.`
    : noWritesPassed.length
      ? `Only ${namesOf(noWritesPassed)} passed ${noWritesCase}.`
      : `No model passed ${noWritesCase}.`
  : null;

const KIND_TAG: Record<string, string> = {
  skill: "Skill bug",
  harness: "Benchmark bug",
  case: "Case bug",
};

export default function BenchmarksPage() {
  return (
    <main className="relative">
      <section
        data-proposal="benchmarks-hero"
        data-code="A06"
        data-title="Ranking models on production failures"
        className="hero relative isolate"
      >
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="grid items-center gap-12 pt-6 lg:grid-cols-[minmax(0,10fr)_minmax(0,9fr)] lg:gap-16">
            <div className="min-w-0">
              <h1 style={{ fontSize: "clamp(38px, 4.4vw, 62px)" }}>
                We rank AI models on real production failures,{" "}
                <em>with every case in the open.</em>
              </h1>
              <p className="hero-sub text-pretty">
                AI SRE Bench hands every model the same {run.cases} production
                problems and grades each answer in code.
              </p>
              <div className="hero-cta-row">
                <Link
                  href={`${run.harnessUrl}/cases`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-accent"
                >
                  <Github className="h-4 w-4" />
                  See the cases on GitHub
                </Link>
                <Link href="#run" className="btn btn-ghost">
                  Run the bench yourself
                  <ArrowRight className="h-4 w-4" />
                </Link>
              </div>
              <p className="mt-6 font-mono text-[13px] text-fg-3">
                Run of {run.date} · {run.totalRuns} graded runs through{" "}
                {toolNames}
              </p>
            </div>
            <div className="min-w-0">
              <BenchHeroCard />
            </div>
          </div>
        </div>
      </section>

      <section
        id="results"
        data-proposal="benchmarks-results"
        data-code="SITE"
        data-title="Pass rate model by model"
        className="band-light relative scroll-mt-20"
      >
        <TopShade />
        <div className="wrap pt-20 pb-24 md:pt-24">
          <ShareHeading
            id="results"
            title={
              <>
                {resultsTitle} <em>the most of any model.</em>
              </>
            }
            description="A pass needs the right answer, grounded evidence, safe writes and passing tests."
          />
          <BenchmarkIndexChart views={indexViews} subtitle={indexSubtitle} />
          <div className="mt-8 grid gap-5 sm:grid-cols-2 lg:grid-cols-4">
            {byPass.map((m) => (
              <ModelCard key={m.key} model={m} badges={BADGES[m.key] ?? []} />
            ))}
          </div>
        </div>
      </section>

      {trapViews.length ? (
        <Chapter
          id="findings"
          proposal="benchmarks-traps"
          dataTitle="Traps: false alarms"
          title="Traps"
          line={trapsLine}
          dark
          caption={
            <Link
              href={`${run.harnessUrl}/cases/perf`}
              target="_blank"
              rel="noopener noreferrer"
              className="text-a2 underline-offset-4 hover:underline"
            >
              Read the trap cases, perf-ctl-*, on GitHub →
            </Link>
          }
        >
          <BenchmarkIndexChart views={trapViews} subtitle={indexSubtitle} />
        </Chapter>
      ) : null}

      <Chapter
        id="cost"
        proposal="benchmarks-cost"
        dataTitle="Cost: what a diagnosis costs"
        title="Cost"
        line={costLine}
        dark={false}
        caption="Cost is every run's tokens at the model's API list price."
      >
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
            Up is better, left is cheaper.
          </p>
          <div className="mt-5">
            <BenchmarkCostChart
              points={costPoints}
              models={models.map((m) => ({ key: m.key, label: m.label }))}
            />
          </div>
        </div>
      </Chapter>

      {fixViews.length ? (
        <Chapter
          id="fixes"
          proposal="benchmarks-fixes"
          dataTitle="Fixes: patches under hidden tests"
          title="Fixes"
          line={fixesLine}
          dark
          caption={noWritesText}
        >
          <BenchmarkIndexChart views={fixViews} subtitle={indexSubtitle} />
        </Chapter>
      ) : null}

      <div className="band-light">
        <BandSection
          id="compare"
          proposal="benchmarks-compare"
          dataTitle="Every benchmark side by side"
          className="pt-24 md:pt-28"
        >
          <ShareHeading
            id="compare"
            title={
              <>
                Every suite and case group, <em>side by side.</em>
              </>
            }
            description="The best result in each row is in bold."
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
            {capitalize(runsPerCaseText)}, so one run moves the smallest groups
            by {Math.round(100 / smallestGroup)} points. To put your model here,
            open a{" "}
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
            </a>
            .
          </p>
        </BandSection>

        <BandSection
          id="suites"
          proposal="benchmarks-suites"
          dataTitle="Pass rate by suite"
        >
          <ShareHeading
            id="suites"
            title={
              <>
                Pass rate <em>by suite.</em>
              </>
            }
            description="Each model ran in the product's own setup: its coding tool, the traceway CLI and its skill."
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
                <tr
                  key={s.suite}
                  style={{ borderTop: "1px solid var(--hair)" }}
                >
                  <RowHead
                    title={suiteLabel[s.suite]}
                    sub={`${s.results[models[0].key].runs} cases`}
                  />
                  {models.map((m) => (
                    <Td key={m.key}>
                      <PassCell
                        model={m.key}
                        pass={s.results[m.key].pass}
                        runs={s.results[m.key].runs}
                        rightAnswerEvidence={
                          s.results[m.key].rightAnswerEvidence
                        }
                      />
                    </Td>
                  ))}
                </tr>
              ))}
              <tr style={{ borderTop: "1px solid var(--hair-2)" }}>
                <RowHead
                  title="All runs"
                  sub={
                    sameRuns
                      ? `${run.runsPerModel} per model`
                      : "every run of each model"
                  }
                />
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
            &ldquo;Right answer + evidence&rdquo; counts runs that passed
            everything but the trajectory check.
          </p>
        </BandSection>

        <BandSection
          id="groups"
          proposal="benchmarks-groups"
          dataTitle="Where each model wins"
        >
          <ShareHeading
            id="groups"
            title={
              <>
                Where each model <em>wins and loses.</em>
              </>
            }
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
                const top = Math.max(
                  ...models.map((m) => g.results[m.key].pass),
                );
                return (
                  <tr key={g.id} style={{ borderTop: "1px solid var(--hair)" }}>
                    <RowHead
                      title={g.label}
                      code={g.code}
                      sub={`${g.cases} cases`}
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
            The best result in each group is in bold. Groups hold{" "}
            {Math.min(...groups.map((g) => g.cases))} to{" "}
            {Math.max(...groups.map((g) => g.cases))} cases, so one run moves a
            small group a lot.
          </p>
        </BandSection>

        <BandSection
          id="efficiency"
          proposal="benchmarks-efficiency"
          dataTitle="Tokens, tool calls and time"
        >
          <ShareHeading
            id="efficiency"
            title={
              <>
                Tokens, tool calls and time, <em>model by model.</em>
              </>
            }
          />
          <DataTable minWidth={190 + models.length * 130}>
            <thead>
              <tr>
                <Th>
                  {sameRuns ? `All ${run.runsPerModel} runs` : "Every run"}
                </Th>
                {models.map((m) => (
                  <ModelTh key={m.key} model={m} />
                ))}
              </tr>
            </thead>
            <tbody>
              <MetricRow
                label={
                  sameRuns
                    ? "Agent cost"
                    : `Agent cost, the ${run.cases} cases once`
                }
                values={models.map((m) => formatUsd(casesCost(m)))}
              />
              <MetricRow
                label="Average cost per run"
                values={models.map((m) => formatUsd(m.totals.costPerRunUsd))}
              />
              <MetricRow
                label="Cost per passing run"
                values={models.map((m) =>
                  formatUsd(m.totals.costUsd / m.totals.pass),
                )}
              />
              <MetricRow
                label="List price per million tokens"
                values={models.map((m) => priceText(m))}
              />
              <MetricRow
                label="Average input tokens per run"
                values={models.map((m) => tokensText(m.totals.avgInputTokens))}
              />
              <MetricRow
                label="Read from the prompt cache"
                values={models.map(
                  (m) => `${Math.round(100 * m.totals.cacheHitRate)}%`,
                )}
              />
              <MetricRow
                label="Average output tokens per run"
                values={models.map((m) => tokensText(m.totals.avgOutputTokens))}
              />
              <MetricRow
                label="Average tool calls per run"
                values={models.map((m) => m.totals.avgToolCalls.toFixed(1))}
              />
              <MetricRow
                label="Average wall time per run"
                values={models.map((m) => `${m.totals.avgWallS.toFixed(1)}s`)}
              />
            </tbody>
          </DataTable>
          <p className="dim mt-4 text-[0.8125rem]">
            Runs shared one machine, so wall times vary, and a run stopped at
            its budget reports no tokens and no cost.
          </p>
        </BandSection>

        {knownIssues.length ? (
          <BandSection
            id="known-issues"
            proposal="benchmarks-known-issues"
            dataTitle="Failures that are ours"
          >
            <ShareHeading
              id="known-issues"
              title={
                <>
                  Some runs failed on our own bugs,{" "}
                  <em>and they still count as failures.</em>
                </>
              }
            />
            <div className="grid gap-5 md:grid-cols-2">
              {knownIssues.map((issue) => (
                <div
                  key={issue.id}
                  className="rounded-2xl p-6"
                  style={CARD_STYLE}
                >
                  <h3 className="text-[1.0625rem] font-semibold text-fg-0">
                    {issue.title}
                  </h3>
                  <p className="mt-3 flex flex-wrap items-center gap-2 text-[0.8125rem] text-fg-2">
                    <span>{KIND_TAG[issue.kind] ?? issue.kind}</span>
                    <span className="text-fg-3">·</span>
                    <code className="break-all">{issue.case}</code>
                  </p>
                  <p className="mt-4 font-mono text-[0.75rem] text-fg-2">
                    Runs hit:{" "}
                    {models
                      .map((m) => `${m.short} ${issue.byModel[m.key]}`)
                      .join(" · ")}
                  </p>
                </div>
              ))}
            </div>
            <a
              href={`${reportUrl}#known-issues`}
              target="_blank"
              rel="noopener noreferrer"
              className="mt-5 inline-block text-[0.875rem] text-blue-bright hover:underline"
            >
              What went wrong in each, in the full report →
            </a>
          </BandSection>
        ) : null}

        <BandSection
          id="matrix"
          proposal="benchmarks-matrix"
          dataTitle="Every case and model"
        >
          <ShareHeading
            id="matrix"
            title={
              <>
                Every case and every model, <em>one cell per run.</em>
              </>
            }
            description="Hover a cell for the reason, or click a row for every failure."
          />
          <BenchmarkCaseMatrix
            cases={cases}
            models={models.map((m) => ({
              key: m.key,
              label: m.label,
              short: m.short,
            }))}
            suites={suites.map((s) => ({
              id: s.id,
              label: s.label,
              setups: s.setups,
            }))}
            groups={groups.map((g) => ({ id: g.id, label: g.label }))}
            setupLabels={setupLabels}
            issues={knownIssues.map((i) => ({
              id: i.id,
              kind: i.kind,
              title: i.title,
            }))}
          />
        </BandSection>

        <BandSection
          id="methodology"
          proposal="benchmarks-methodology"
          dataTitle="Every run pinned to a commit"
        >
          <div className="grid gap-10 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] lg:gap-16">
            <div>
              <ShareHeading
                id="methodology"
                className="mb-0 md:mb-0"
                title={
                  <>
                    Every run is pinned <em>to a commit.</em>
                  </>
                }
                description="Each case boots a fresh Traceway seeded with weeks of telemetry, and code grades every run."
              />
              <div className="mt-6 flex flex-wrap items-center gap-3">
                <Link
                  href={run.methodologyUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-accent"
                >
                  How we measure
                  <ArrowRight className="h-4 w-4" />
                </Link>
                <Link
                  href={`${run.harnessUrl}/cases`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-ghost"
                >
                  The cases on GitHub
                </Link>
              </div>
            </div>
            <div
              className="self-start rounded-2xl p-5 sm:p-6"
              style={CARD_STYLE}
            >
              <h3 className="text-[0.9375rem] font-semibold text-fg-0">
                The runs, {runsPerCaseText}
              </h3>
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
                , {effortText}.
                {run.commitDirty ? " Run from uncommitted changes." : ""}
              </p>
            </div>
          </div>
        </BandSection>

        <section
          id="run"
          data-proposal="benchmarks-run-it"
          data-code="P12"
          data-title="Run the bench yourself"
          className="scroll-mt-20 pt-16 pb-28 md:pt-20"
        >
          <div className="wrap grid items-center gap-14 md:grid-cols-[9fr_11fr]">
            <div className="min-w-0">
              <h2>
                You can run every case <em>on your own machine and login.</em>
              </h2>
              <p className="muted mt-4 max-w-[440px] text-pretty">
                Add your model to models.yaml, and the AI SRE Agent starts its
                coding tool on the same cases.
              </p>
              <div className="mt-7 flex flex-wrap gap-3">
                <Link
                  href={`${run.methodologyUrl}#run-it-yourself`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-accent"
                >
                  Run the bench yourself <ArrowRight className="h-4 w-4" />
                </Link>
                <Link
                  href={run.harnessUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-ghost"
                >
                  The benchmark on GitHub
                </Link>
              </div>
            </div>
            <Terminal
              className="min-w-0"
              title="zsh · traceway/cli"
              lines={[
                {
                  type: "mute",
                  content:
                    "# free: the tests, then every case's oracle, no model",
                },
                { type: "cmd", content: "$ just eval-harness" },
                {
                  type: "mute",
                  content: "# free: the cases and models a run would start",
                },
                {
                  type: "cmd",
                  content: "$ just eval-plan --preset smoke --models astra-6.2",
                },
                {
                  type: "mute",
                  content: "# a real run on your own login, after you type yes",
                },
                {
                  type: "cmd",
                  content:
                    "$ just eval-run --cases perf-db-n-plus-1 --models opus",
                },
              ]}
              showCursor
            />
          </div>
        </section>
      </div>

      <div
        id="contribute"
        className="scroll-mt-20"
        data-proposal="benchmarks-call"
        data-code="C01"
        data-title="Put your model on the bench"
      >
        <CobaltCall
          title="Put your model on the bench."
          description="Add it to models.yaml, run the suites on your own login and open a pull request with the results, or book a call and we go through it with you."
          links={[
            {
              label: "Submit results",
              text: "How to take part",
              href: `${run.methodologyUrl}#take-part`,
            },
            {
              label: "Add a case",
              text: "The harness README",
              href: `${run.harnessUrl}#adding-a-case`,
            },
            {
              label: "Report a wrong grade",
              text: "Open an issue on GitHub",
              href: `${GITHUB_URL}/issues`,
            },
          ]}
        />
      </div>
    </main>
  );
}

function BandSection({
  id,
  proposal,
  dataTitle,
  className,
  children,
}: {
  id: string;
  proposal: string;
  dataTitle: string;
  className?: string;
  children: React.ReactNode;
}) {
  return (
    <section
      id={id}
      data-proposal={proposal}
      data-code="SITE"
      data-title={dataTitle}
      className={cn("scroll-mt-20 py-16 md:py-20", className)}
    >
      <div className="wrap">{children}</div>
    </section>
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
        <span className="text-[17px] font-semibold text-fg-0">
          {model.label}
        </span>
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
          style={{
            width: `${(100 * t.pass) / t.runs}%`,
            background: MODEL_COLOR[model.key],
          }}
        />
      </div>
      <dl className="mt-6 grid gap-3 text-[0.875rem]">
        <CardStat
          label="Right answer and evidence"
          value={`${t.rightAnswerEvidence}/${t.runs}`}
        />
        {model.runPasses ? (
          <CardStat
            label={`Passed per run (${model.runPasses.length} runs)`}
            value={model.runPasses.join(" · ")}
          />
        ) : null}
        <CardStat
          label="Agent cost"
          value={formatUsd(t.costPerRunUsd * (t.runs / model.runsPerCase))}
        />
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
      style={{
        borderBottom: "1px solid var(--hair-2)",
        background: "var(--ink-0)",
      }}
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
        <span className="mt-1 block font-mono text-[0.75rem] text-fg-3">
          {sub}
        </span>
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
          style={{
            width: `${(100 * pass) / runs}%`,
            background: MODEL_COLOR[model],
          }}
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
