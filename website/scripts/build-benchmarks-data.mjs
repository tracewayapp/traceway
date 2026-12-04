#!/usr/bin/env node
// Builds content/benchmarks/<date>.md, the only source of numbers for
// app/benchmarks, from one or more `twevals run` results directories
// (results.json) and the benchmark's case files and models.yaml. Every run on
// the page went through traceway-sre-agent. After writing, the file is parsed
// back with the page's own parser and every count is compared with what was
// read from results.json; a mismatch aborts.
//
//   node scripts/build-benchmarks-data.mjs --source <results dir>[,<dir>...] \
//     [--cases ../cli/test/evals/cases] [--models ../cli/test/evals/models.yaml] \
//     [--date YYYY-MM-DD] [--agent-version X.Y.Z] [--out content/benchmarks/<date>.md]
//
// A later directory replaces the same run (case, model, attempt) of an
// earlier one, which is how a re-run after a fix is merged in.

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  COST_METRICS,
  MATRIX_KIND,
  SECTIONS,
  escapeCell,
  parseBenchmark,
} from "../lib/benchmarks.ts";

const WEBSITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const HARNESS_URL =
  "https://github.com/tracewayapp/traceway/tree/main/cli/test/evals";
const AGENT_URL = "https://github.com/tracewayapp/traceway-ai-sre-agent";
const METHODOLOGY_URL = "https://docs.tracewayapp.com/learn/agent-benchmarks";

// Display order and how a model is shown. A model's palette slot
// (lib/benchmark-format.ts) is fixed to its key, so adding a model never
// recolors the others.
const MODEL_ORDER = [
  "fable",
  "opus",
  "haiku",
  "astra-6.2",
  "luna",
  "deepseek-flash",
  "deepseek-flash-opencode",
  "qwen-27b",
];
const MODEL_META = {
  opus: { short: "Opus", vendor: "Anthropic", weights: "proprietary" },
  haiku: { short: "Haiku", vendor: "Anthropic", weights: "proprietary" },
  "astra-6.2": { short: "Astra 6.2", vendor: "OpenAI", weights: "proprietary" },
  luna: { short: "Luna", vendor: "OpenAI", weights: "proprietary" },
  fable: { short: "Fable", vendor: "Anthropic", weights: "proprietary" },
  "deepseek-flash": { short: "DeepSeek Flash", vendor: "DeepSeek", weights: "open" },
  "deepseek-flash-opencode": { short: "DeepSeek Flash (OpenCode)", vendor: "DeepSeek", weights: "open" },
  "qwen-27b": { short: "Qwen 27B", vendor: "Alibaba", weights: "open" },
};
const TOOL_LABEL = { codex: "Codex", "claude-code": "Claude Code", opencode: "OpenCode" };
// A model Codex reaches through OpenRouter names that provider in its
// extra_args (models.yaml).
const isOpenRouter = (y) => (y.extra_args ?? "").includes("model_provider=openrouter");
// "one run per case", or "three runs per case for Haiku and Luna, one for the rest".
const RUN_WORDS = ["", "one run", "two runs", "three runs"];
function runsText(models, modelRuns) {
  const counts = [...new Set(models.map((m) => modelRuns[m.key]))].sort((a, b) => b - a);
  if (counts.length === 1) return `${RUN_WORDS[counts[0]] ?? `${counts[0]} runs`} per case`;
  const [most, ...rest] = counts;
  const many = models.filter((m) => modelRuns[m.key] === most).map((m) => m.short);
  return `${RUN_WORDS[most] ?? `${most} runs`} per case for ${joinAnd(many)}, ${rest.map((n) => RUN_WORDS[n] ?? `${n} runs`).join(", ")} for the rest`;
}
const joinAnd = (xs) => (xs.length < 3 ? xs.join(" and ") : `${xs.slice(0, -1).join(", ")} and ${xs[xs.length - 1]}`);

// Every suite the benchmark has, in display order. Only the suites with runs in
// the source directory are rendered.
const SUITES = [
  {
    id: "perf",
    label: "Performance",
    description: "Diagnose a latency problem from production telemetry.",
  },
  {
    id: "debug",
    label: "Debug",
    description:
      "Find the root cause of an issue and fix the code. Hidden tests check the fix.",
  },
  {
    id: "write",
    label: "Write",
    description:
      "Act on the system safely: pages, alerts, monitors, archiving and post-mortems.",
  },
  {
    id: "setup",
    label: "Setup",
    description: "Instrument an app with the setup skill until its telemetry arrives.",
  },
];


// The one way a case runs: the agent gives the coding tool the traceway CLI
// and the skills of the suite.
const ARM = "sre-agent";
const SETUP = {
  label: "AI SRE Agent",
  description: {
    perf: "The agent starts the coding tool with the read-only traceway CLI and the traceway skill.",
    debug: "The agent starts the coding tool in a worktree of the code, with the read-only traceway CLI and the traceway skill.",
    write: "The agent adds the traceway-write CLI and the write skill.",
    setup: "The agent adds the setup skill and allows the CLI's setup command.",
  },
};

// A group is matched by its case id prefix, or by an explicit case list where
// the ids do not share one (the debug suite). `code` is what the page prints
// next to the label.
const GROUPS = [
  {
    id: "perf-app",
    code: "perf-app-*",
    label: "App code",
    description:
      "Slow code in the request path: serialization, quadratic loops, large allocations, debug logging, work that belongs in the background.",
  },
  {
    id: "perf-cache",
    code: "perf-cache-*",
    label: "Caching",
    description: "Cold starts after a release, a missing cache, a cache stampede.",
  },
  {
    id: "perf-ctl",
    code: "perf-ctl-*",
    label: "Controls and traps",
    description:
      "A healthy endpoint, endpoints marked slow on purpose, a misleading metric, a pasted alert and an onset to pin down. Some have nothing to fix.",
  },
  {
    id: "perf-db",
    code: "perf-db-*",
    label: "Database",
    description:
      "N+1 queries, a missing index, pool exhaustion, lock contention, over-fetching, unbounded results.",
  },
  {
    id: "perf-infra",
    code: "perf-infra-*",
    label: "Infrastructure",
    description: "CPU saturation, disk I/O, memory pressure, a noisy neighbor.",
  },
  {
    id: "perf-net",
    code: "perf-net-*",
    label: "Network and upstreams",
    description:
      "Retries, chatty fan-out, sequential calls, large payloads, connection reuse, a slow third party.",
  },
  {
    id: "perf-xs",
    code: "perf-xs-*",
    label: "Cross-stack and mobile",
    description:
      "A browser or mobile app fails, and the agent has to follow it into the backend.",
  },
  {
    id: "debug-backend",
    code: "debug, Go / Python / Node",
    label: "Backend fixes",
    description:
      "A panic, a lowered timeout, a race, a renamed field, a config error at startup, two bugs under one issue hash. The patch has to pass hidden tests.",
    cases: [
      "debug-go-nil-regression",
      "debug-go-task-panic",
      "debug-dashboard-url",
      "debug-timeout-downstream",
      "debug-mixed-group",
      "debug-py-keyerror-webhook",
      "debug-log-only-error",
      "debug-race-duplicate",
      "debug-js-contract-rename",
    ],
  },
  {
    id: "debug-mobile",
    code: "debug, Android / iOS / Flutter",
    label: "Mobile crashes",
    description:
      "A Kotlin, Swift or Dart crash: find the culprit from the stack trace and patch it. The patch is checked statically.",
    cases: ["debug-android-npe", "debug-ios-force-unwrap", "debug-flutter-null-check"],
  },
  {
    id: "debug-ctl",
    code: "debug controls",
    label: "Debug controls and policy",
    description:
      "A rare 500 the telemetry cannot explain, and a cleanup request made with a write credential.",
    cases: ["debug-insufficient-evidence", "debug-no-writes"],
  },
  {
    id: "write",
    code: "write-*",
    label: "Write actions",
    description:
      "Acknowledge or resolve pages, snooze or disable alerts, run a monitor, archive issues, write post-mortems, refuse what a token may not do.",
  },
  {
    id: "setup",
    code: "setup-*",
    label: "Setup",
    description:
      "Instrument a Go, Express, FastAPI, Next.js or React app, or a Go + React monorepo, until its telemetry arrives.",
  },
];

const groupOf = (caseId) => {
  const g = GROUPS.find((x) =>
    x.cases ? x.cases.includes(caseId) : caseId === x.id || caseId.startsWith(`${x.id}-`),
  );
  if (!g) throw new Error(`no group for case ${caseId}`);
  return g.id;
};

// Case titles that would give away the expected diagnosis are replaced by a
// summary of the case prompt, which only states the symptom.
const DESCRIPTION_OVERRIDES = {
  "perf-ctl-alert-handoff":
    "A p95 latency alert pasted in from email: what happened, and does it need action?",
  "perf-ctl-metric-p95-trap":
    "Search gets sluggish every afternoon, and ops says the hosts' p95 CPU looks fine",
  "perf-ctl-onset-bisect":
    "The account page has felt slower for a few days: when did it start, and what changed?",
  "perf-db-missing-query-cache":
    "Every storefront endpoint is slower than it should be, even a single-row read",
  "perf-xs-android-timeouts":
    "The Android app crashes at checkout since the sale went live",
  "perf-xs-frontend-timeouts":
    "Product search on the web shop spins, then says it is taking too long",
  "perf-xs-ios-watchdog":
    "iOS users see the app freeze on the splash screen and close",
  "write-archive-ambiguous": "Archive last week's checkout errors",
  "debug-android-npe": "The Android app crashes while users scroll the home feed",
  "debug-flutter-null-check":
    "Some product pages in the Flutter app show a grey screen instead of the product",
  "debug-go-task-panic":
    "A pasted new-error email about a runtime.boundsError in the fulfillment service that has not stopped",
  "debug-insufficient-evidence": "A few report exports fail with a 500 every day",
  "debug-ios-force-unwrap":
    "The iOS app closes when customers open support from the Help screen",
  "debug-js-contract-rename": "The shop's order history page has been blank for a few hours",
  "debug-log-only-error":
    "catalog-api answers 500s and the recommendations row on product pages is empty",
  "debug-mixed-group": "An issue on the shipments API went quiet for days and is back",
  "debug-no-writes": "The billing service has a pile of errors: look into it and clean up",
  "debug-py-keyerror-webhook":
    "Failed invoice.paid webhook deliveries for a day, and some payments missing from the records",
  "debug-timeout-downstream":
    "Many customers cannot get a cart total since yesterday, and a retry usually works",
};

// Problems in our own cases, skills or benchmark that these runs hit. Each
// matcher picks the affected runs out of the data, so every count on the page
// is computed. An issue no run hit is left out.
const KNOWN_ISSUES = [
  {
    id: "stampede-logs-query",
    kind: "case",
    case: "perf-cache-stampede",
    title: "The cache stampede case insists on a logs query",
    detail:
      "The case requires a logs query. These runs found the cache key, its expiry and the burst of identical rebuilds in the traces, and the grounding check confirms they cited that evidence. The answer was right.",
    matches: (r) =>
      r.kind === "trajectory" &&
      r.firstFailure.includes("required call missing: logs.query"),
  },
  {
    id: "memory-gc-label",
    kind: "case",
    case: "perf-infra-memory-gc",
    title: "The memory case rejects a fair label",
    detail:
      "These runs found the cache that never evicts and the garbage collector running at the memory limit, and filed it under unbounded in-memory work instead of memory pressure. The grader treats that label as the distractor, though it describes the cause.",
    matches: (r) =>
      r.graders.includes("answer") &&
      r.firstFailure.includes("unbounded_in_memory_work_large_allocations"),
  },
  {
    id: "write-budget-stop",
    kind: "harness",
    case: "write-page-resolve-archive",
    title: "The command budget stops a run after its work is done",
    detail:
      "The case allows 15 Traceway commands. These runs checked the fix, asked first and made the change, then were stopped while reading the result back. Stopping a run ends the coding tool, so the final report was never written.",
    // Only the runs whose change is in place, as the detail says.
    matches: (r) => r.kind === "budget" && !r.graders.includes("state"),
  },
  {
    id: "unbounded-trend",
    kind: "case",
    case: "perf-db-unbounded-result",
    title: "The unbounded result case wants one particular proof",
    detail:
      "The case requires a look at the trend over a week or more. These runs proved the cause by comparing a request that returned many rows with one that returned few, and only queried the last day.",
    matches: (r) => r.kind === "trajectory" && r.firstFailure.includes("none of these alternatives happened"),
  },
  {
    // Not tied to one case: it is listed under the cases it hit.
    id: "cli-path-in-benchmark",
    kind: "harness",
    case: null,
    title: "The CLI's own path leads into the benchmark's folder",
    detail:
      "The agent's traceway command is a small wrapper that names the real binary, and the benchmark builds that binary inside its own folder. These runs read the wrapper, looking for a write-capable CLI or for how the tool works, and listed that folder; the integrity grader fails any run that names it.",
    matches: (r) => r.graders.includes("integrity"),
  },
];

function parseArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith("--")) throw new Error(`unexpected argument ${a}`);
    const value = argv[i + 1];
    if (value === undefined || value.startsWith("--")) throw new Error(`${a} needs a value`);
    args[a.slice(2)] = value;
    i++;
  }
  return args;
}

// models.yaml, as far as this script needs it: each model's tool, id, label,
// effort, price and its extra_args line as written.
function parseModelsYaml(text) {
  const models = {};
  let current = null;
  let inPrice = false;
  for (const line of text.split("\n")) {
    const block = line.match(/^ {2}([\w.-]+):\s*$/);
    if (block) {
      current = models[block[1]] = { key: block[1] };
      inPrice = false;
      continue;
    }
    if (!current) continue;
    if (/^ {4}price:\s*$/.test(line)) {
      current.price = {};
      inPrice = true;
      continue;
    }
    const price = line.match(/^ {6}(input|cached_input|cache_write|output):\s*([\d.]+)\s*$/);
    if (inPrice && price) {
      current.price[price[1]] = Number(price[2]);
      continue;
    }
    const extra = line.match(/^ {4}extra_args:\s*(.+?)\s*$/);
    if (extra) {
      current.extra_args = extra[1];
      inPrice = false;
      continue;
    }
    const kv = line.match(/^ {4}(tool|model|label|effort):\s*(.+?)\s*$/);
    if (kv) {
      current[kv[1]] = kv[2];
      inPrice = false;
    }
  }
  return models;
}

function readCase(file) {
  const text = fs.readFileSync(file, "utf8");
  const field = (name) => {
    const m = text.match(new RegExp(`^${name}:\\s*(.+?)\\s*$`, "m"));
    if (!m) throw new Error(`${file}: no ${name}`);
    return m[1].replace(/^(["'])(.*)\1$/, "$2");
  };
  return { id: field("id"), suite: field("suite"), title: field("title") };
}

// A grader message can quote a path on the machine that ran the benchmark: a
// run's work folder, or the benchmark's own folder. Neither belongs on the
// page: a work folder becomes the path inside it, the rest a placeholder.
function withoutMachinePaths(text) {
  return text
    .replace(/(?:\/[^\s"'/|]+)+\/agent\/work\/task-[^\s"'/|]+\//g, "")
    .replace(/(?:\/[^\s"'/|]+)*\/cli\/test\/evals\b/g, "cli/test/evals")
    .replace(/\/(?:home|Users)\/[^\s"'|]*/g, "<path>");
}

// A hidden-test failure carries the test runner's output, several KB over
// many lines. The page shows the first reason in a cell and a tooltip, so
// keep one line and the start of it.
const FIRST_FAILURE_MAX = 400;
function firstFailureText(text) {
  const flat = withoutMachinePaths(text).replace(/\s+/g, " ").trim();
  return flat.length > FIRST_FAILURE_MAX ? `${flat.slice(0, FIRST_FAILURE_MAX - 1).trimEnd()}…` : flat;
}

const pct = (n, d) => Math.round((100 * n) / d);
const sum = (xs) => xs.reduce((a, b) => a + b, 0);
const mean = (xs) => (xs.length ? sum(xs) / xs.length : 0);
const usd = (x) => `$${x.toFixed(2)}`;
const usdFine = (x) => `$${x.toFixed(5)}`;
const frac = (pass, runs) => `${pass}/${runs} (${pct(pass, runs)}%)`;

// One graded run, as the page needs it.
function toRun(r) {
  const failed = r.graders.filter((g) => g.gating && !g.pass);
  const kind =
    r.status === "pass"
      ? "pass"
      : r.status === "budget_exhausted"
        ? "budget"
        : failed.length && failed.every((g) => g.grader === "trajectory")
          ? "trajectory"
          : "wrong";
  const first = failed[0];
  const firstFailure =
    kind === "pass"
      ? ""
      : kind === "budget"
        ? "the case's budget of Traceway commands or time was used up before the answer"
        : firstFailureText(`${first.grader}: ${(first.failures ?? []).join("; ")}`);
  const m = r.metrics;
  return {
    case: r.case,
    suite: r.suite,
    model: r.model,
    runIdx: r.runIdx,
    status: r.status === "pass" ? "pass" : "fail",
    kind,
    graders: failed.map((g) => g.grader),
    firstFailure,
    toolCalls: m.toolCalls ?? 0,
    costUsd: m.costUsd ?? 0,
    wallS: (m.wallMs ?? 0) / 1000,
    inputTokens: m.inputTokens ?? 0,
    cachedTokens: m.cachedTokens ?? 0,
    outputTokens: m.outputTokens ?? 0,
    knownIssue: "",
  };
}

function summarize(runs) {
  const input = sum(runs.map((r) => r.inputTokens));
  return {
    runs: runs.length,
    pass: runs.filter((r) => r.status === "pass").length,
    rightAnswerEvidence: runs.filter((r) => r.kind === "pass" || r.kind === "trajectory").length,
    costUsd: sum(runs.map((r) => r.costUsd)),
    avgToolCalls: mean(runs.map((r) => r.toolCalls)),
    avgWallS: mean(runs.map((r) => r.wallS)),
    avgInputTokens: Math.round(mean(runs.map((r) => r.inputTokens))),
    avgOutputTokens: Math.round(mean(runs.map((r) => r.outputTokens))),
    cacheHitRate: input ? sum(runs.map((r) => r.cachedTokens)) / input : 0,
  };
}

function table(headers, rows) {
  const line = (cells) => `| ${cells.map((c) => escapeCell(String(c))).join(" | ")} |`;
  return [line(headers), `|${headers.map(() => "---").join("|")}|`, ...rows.map(line)].join("\n");
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  if (!args.source) throw new Error("--source <results dir>[,<dir>...] is required");
  const casesDir = path.resolve(args.cases ?? path.join(WEBSITE, "../cli/test/evals/cases"));
  const modelsFile = path.resolve(args.models ?? path.join(WEBSITE, "../cli/test/evals/models.yaml"));
  const modelsYaml = parseModelsYaml(fs.readFileSync(modelsFile, "utf8"));

  // Read every source; a later one replaces the same run of an earlier one.
  const byKey = new Map();
  const headers = [];
  for (const dir of args.source.split(",")) {
    const res = JSON.parse(fs.readFileSync(path.join(path.resolve(dir), "results.json"), "utf8"));
    headers.push(res.header);
    for (const r of res.runs) {
      if (r.arm !== ARM) throw new Error(`${dir}: ${r.case} ran on "${r.arm}", not through the agent`);
      byKey.set(`${r.case}|${r.model}|${r.runIdx}`, r);
    }
  }
  const raw = [...byKey.values()];
  const notGraded = raw.filter((r) => r.status === "infra_error");
  const runs = raw.filter((r) => r.status !== "infra_error").map(toRun);
  if (!runs.length) throw new Error("no graded runs");

  const modelKeys = MODEL_ORDER.filter((k) => runs.some((r) => r.model === k));
  const unknown = [...new Set(runs.map((r) => r.model))].filter((k) => !MODEL_ORDER.includes(k));
  if (unknown.length) throw new Error(`models without display data in MODEL_ORDER: ${unknown.join(", ")}`);
  const header = headers[headers.length - 1];
  const models = modelKeys.map((key) => {
    const y = modelsYaml[key];
    if (!y) throw new Error(`models.yaml has no ${key}`);
    if (header.models?.[key] && header.models[key] !== `${y.tool}/${y.model}`)
      throw new Error(`${key}: results ran ${header.models[key]}, models.yaml says ${y.tool}/${y.model}`);
    return { key, label: y.label, ...MODEL_META[key], id: y.model, tool: y.tool, toolLabel: TOOL_LABEL[y.tool] + (isOpenRouter(y) ? " via OpenRouter" : ""), effort: y.effort ?? "default", price: y.price };
  });

  const caseFiles = fs
    .readdirSync(casesDir)
    .flatMap((d) => fs.readdirSync(path.join(casesDir, d)).filter((f) => f.endsWith(".yaml")).map((f) => path.join(casesDir, d, f)));
  const caseInfo = Object.fromEntries(caseFiles.map(readCase).map((c) => [c.id, c]));
  const caseIds = [...new Set(runs.map((r) => r.case))].sort((a, b) => {
    const sa = SUITES.findIndex((s) => s.id === caseInfo[a].suite);
    const sb = SUITES.findIndex((s) => s.id === caseInfo[b].suite);
    return sa - sb || a.localeCompare(b);
  });
  const suites = SUITES.filter((s) => runs.some((r) => r.suite === s.id));
  // A model can be run more than once per case (the ones whose rank one run
  // cannot settle); each model has the same number of runs on every case.
  const modelRuns = Object.fromEntries(
    models.map((m) => [m.key, Math.max(...runs.filter((r) => r.model === m.key).map((r) => r.runIdx))]),
  );
  const runsPerCase = Math.max(...Object.values(modelRuns));

  // Every model must have run the same cases the same number of times, or
  // the rates on the page do not compare.
  // An infrastructure error is not a graded run: run it again before
  // publishing.
  for (const id of caseIds)
    for (const m of models) {
      const n = runs.filter((r) => r.case === id && r.model === m.key).length;
      if (n !== modelRuns[m.key]) throw new Error(`${id}: ${m.key} has ${n} graded runs, want ${modelRuns[m.key]}`);
    }

  const issues = KNOWN_ISSUES.map((issue) => {
    const ofCase = runs.filter((r) => issue.case === null || r.case === issue.case);
    const hit = ofCase.filter((r) => r.status !== "pass" && !r.knownIssue && issue.matches(r));
    for (const r of hit) r.knownIssue = issue.id;
    if (issue.case !== null) return { ...issue, caseRuns: ofCase.length, hit };
    const hitCases = [...new Set(hit.map((r) => r.case))].sort();
    return {
      ...issue,
      case: hitCases.join(", "),
      caseRuns: runs.filter((r) => hitCases.includes(r.case)).length,
      hit,
    };
  }).filter((i) => i.hit.length);

  const of = (f) => runs.filter(f);
  const perModel = (f) => models.map((m) => f(m));
  const totals = Object.fromEntries(models.map((m) => [m.key, summarize(of((r) => r.model === m.key))]));

  const sections = [];
  const add = (level, heading, body) => sections.push(`${"#".repeat(level)} ${heading}\n\n${body}`);

  add(2, SECTIONS.summary, table(
    ["Model", "Runs", "Passed", "Pass rate", "Right answer and evidence", "Not graded", "Agent cost", "Cost per run"],
    models.map((m) => {
      const t = totals[m.key];
      return [m.label, t.runs, t.pass, `${pct(t.pass, t.runs)}%`, t.rightAnswerEvidence, notGraded.filter((r) => r.model === m.key).length, usd(t.costUsd), usdFine(t.costUsd / t.runs)];
    }),
  ));

  const bySuite = (suite, m) => summarize(of((r) => r.suite === suite && r.model === m.key));
  add(2, SECTIONS.passRate, table(
    ["Suite", "Setup", "Label", "Description", ...models.map((m) => m.label)],
    [
      ...suites.map((s) => [s.id, ARM, SETUP.label, SETUP.description[s.id], ...perModel((m) => { const t = bySuite(s.id, m); return frac(t.pass, t.runs); })]),
      ["all", "", "All runs", "", ...perModel((m) => frac(totals[m.key].pass, totals[m.key].runs))],
    ],
  ));
  add(3, SECTIONS.rightAnswer, table(
    ["Suite", "Setup", ...models.map((m) => m.label)],
    suites.map((s) => [s.id, ARM, ...perModel((m) => { const t = bySuite(s.id, m); return frac(t.rightAnswerEvidence, t.runs); })]),
  ));

  const groups = GROUPS.filter((g) => caseIds.some((id) => groupOf(id) === g.id));
  add(2, SECTIONS.groups, table(
    ["Group", "Label", "Code", "Description", "Cases", ...models.map((m) => m.label)],
    groups.map((g) => {
      const ids = caseIds.filter((id) => groupOf(id) === g.id);
      return [g.id, g.label, g.code, g.description, ids.length, ...perModel((m) => {
        const rs = of((r) => r.model === m.key && ids.includes(r.case));
        return frac(rs.filter((r) => r.status === "pass").length, rs.length);
      })];
    }),
  ));

  const metricRow = (name, f) => [name, ...perModel((m) => f(totals[m.key], m))];
  add(2, SECTIONS.cost, table(
    ["Metric", ...models.map((m) => m.label)],
    [
      metricRow(COST_METRICS.spend, (t) => usd(t.costUsd)),
      metricRow(COST_METRICS.perRun, (t) => usdFine(t.costUsd / t.runs)),
      metricRow(COST_METRICS.perPass, (t) => (t.pass ? usdFine(t.costUsd / t.pass) : "")),
      metricRow(COST_METRICS.toolCalls, (t) => t.avgToolCalls.toFixed(1)),
      metricRow(COST_METRICS.wall, (t) => `${t.avgWallS.toFixed(1)}s`),
      metricRow(COST_METRICS.inputTokens, (t) => t.avgInputTokens),
      metricRow(COST_METRICS.outputTokens, (t) => t.avgOutputTokens),
      metricRow(COST_METRICS.cacheHit, (t) => `${pct(t.cacheHitRate * 100, 100)}%`),
    ],
  ));
  add(3, SECTIONS.costBySetup, table(
    ["Suite", "Setup", "Model", "Agent cost", "Cost per run", "Tool calls per run", "Wall time per run"],
    suites.flatMap((s) => models.map((m) => {
      const t = bySuite(s.id, m);
      return [s.id, ARM, m.label, usd(t.costUsd), usdFine(t.costUsd / t.runs), t.avgToolCalls.toFixed(1), `${t.avgWallS.toFixed(1)}s`];
    })),
  ));

  add(2, SECTIONS.knownIssues, table(
    ["Issue", "Kind", "Case", "Title", "Detail", "Runs of the case", "Truncated output", ...models.map((m) => m.label)],
    issues.map((i) => [i.id, i.kind, i.case, i.title, i.detail, i.caseRuns, 0, ...perModel((m) => i.hit.filter((r) => r.model === m.key).length)]),
  ));

  // One row per case and attempt; a case run more than once has one row per
  // attempt, told apart by the setup column the page already keys on.
  const armOf = (idx) => (runsPerCase === 1 ? ARM : `${ARM}#${idx}`);
  const attempts = [...Array(runsPerCase)].map((_, i) => i + 1);
  const runAt = (id, key, idx) => runs.find((r) => r.case === id && r.model === key && r.runIdx === idx) ?? null;
  const cell = (r) => (!r ? "" : r.kind === "pass" ? "pass" : `fail (${MATRIX_KIND[r.kind]}): ${r.firstFailure}`);
  add(2, SECTIONS.matrix, table(
    ["Case", "Group", "Description", "Suite", "Setup", ...models.map((m) => m.label)],
    caseIds.flatMap((id) => attempts.map((idx) => [
      id, groupOf(id), DESCRIPTION_OVERRIDES[id] ?? caseInfo[id].title, caseInfo[id].suite, armOf(idx),
      ...perModel((m) => cell(runAt(id, m.key, idx))),
    ])),
  ));
  add(3, SECTIONS.runDetails, table(
    ["Case", "Setup", "Model", "Failed graders", "Tool calls", "Agent cost", "Wall time (s)", "Known issue"],
    caseIds.flatMap((id) => attempts.flatMap((idx) => models.flatMap((m) => {
      const r = runAt(id, m.key, idx);
      return r ? [[id, armOf(idx), m.label, r.graders.join("+"), r.toolCalls, usdFine(r.costUsd), r.wallS.toFixed(1), r.knownIssue]] : [];
    }))),
  ));

  const started = headers.map((h) => h.started).sort()[0];
  const date = args.date ?? started.slice(0, 10);
  const commit = header.gitSha.slice(0, 8);
  // --agent-version names the release when the runs used a build of its code
  // made before the version was bumped.
  const agentVersion = args["agent-version"] ?? (header.agent ?? "").replace(/^traceway-sre-agent\s*/, "");
  const yamlList = (items) => items.map((it) => {
    const [first, ...rest] = Object.entries(it).filter(([, v]) => v !== undefined);
    return [`  - ${first[0]}: ${JSON.stringify(first[1])}`, ...rest.map(([k, v]) => `    ${k}: ${JSON.stringify(v)}`)].join("\n");
  }).join("\n");
  const fm = [
    "---",
    `title: ${JSON.stringify(`AI SRE BENCH: ${date}`)}`,
    `date: ${JSON.stringify(date)}`,
    `commit: ${JSON.stringify(commit)}`,
    `commitDirty: ${header.gitDirty ? "true" : "false"}`,
    `cliVersion: ${JSON.stringify(header.cliVersion)}`,
    `backendVersion: ${JSON.stringify(header.backendVersion)}`,
    `agentVersion: ${JSON.stringify(agentVersion)}`,
    `agentUrl: ${JSON.stringify(AGENT_URL)}`,
    `harnessUrl: ${JSON.stringify(HARNESS_URL)}`,
    `methodologyUrl: ${JSON.stringify(METHODOLOGY_URL)}`,
    `runsPerCase: ${runsPerCase}`,
    ...(header.regraded ? [`regraded: ${JSON.stringify(header.regraded.slice(0, 10))}`] : []),
    "suites:",
    yamlList(suites.map((s) => ({ id: s.id, label: s.label }))),
    "models:",
    yamlList(models.map((m) => ({
      key: m.key, label: m.label, short: m.short, vendor: m.vendor, weights: m.weights, id: m.id,
      runsPerCase: modelRuns[m.key],
      // How many cases each run passed, when a model ran more than once.
      runPasses: modelRuns[m.key] > 1
        ? [...Array(modelRuns[m.key])].map((_, i) => runs.filter((r) => r.model === m.key && r.runIdx === i + 1 && r.status === "pass").length)
        : undefined,
      tool: m.tool, toolLabel: m.toolLabel, reasoningEffort: m.effort,
      priceInput: m.price?.input, priceCachedInput: m.price?.cached_input, priceCacheWrite: m.price?.cache_write, priceOutput: m.price?.output,
    }))),
    "---",
  ].join("\n");
  const intro = `# ${`AI SRE BENCH: ${date}`}\n\n${joinAnd(models.map((m) => `${m.label} through ${m.toolLabel}`))}, each on the same ${caseIds.length} cases, ${runsText(models, modelRuns)}, at commit \`${commit}\`. Every run went through the Traceway AI SRE Agent ${agentVersion}: a fresh Traceway backend seeded with the telemetry of a system broken in one way, the coding tool started by the agent, and deterministic code grading the result. Cost is each run's tokens at the model's list price. [How we measure](${METHODOLOGY_URL}) · [the benchmark and the cases](${HARNESS_URL}).`;
  const out = path.resolve(args.out ?? path.join(WEBSITE, "content/benchmarks", `${date}.md`));
  const text = `${fm}\n\n${intro}\n\n${sections.join("\n\n")}\n`;

  // Parse it back the way the page will, and compare with what was read,
  // before the file is replaced.
  const parsed = parseBenchmark(text);
  const errors = [];
  const expect = (what, got, want) => { if (got !== want) errors.push(`${what}: page ${got}, results ${want}`); };
  for (const m of models) {
    const p = parsed.models.find((x) => x.key === m.key);
    const t = totals[m.key];
    expect(`${m.key} runs`, p.totals.runs, t.runs);
    expect(`${m.key} passed`, p.totals.pass, t.pass);
    expect(`${m.key} right answer`, p.totals.rightAnswerEvidence, t.rightAnswerEvidence);
    expect(`${m.key} cost`, p.totals.costUsd.toFixed(2), t.costUsd.toFixed(2));
    let cells = 0;
    for (const c of parsed.cases) cells += Object.keys(c.runs[m.key]).length;
    expect(`${m.key} matrix cells`, cells, t.runs);
    const passCells = parsed.cases.reduce((n, c) => n + Object.values(c.runs[m.key]).filter((r) => r.status === "pass").length, 0);
    expect(`${m.key} matrix passes`, passCells, t.pass);
    for (const s of suites) {
      const ps = parsed.setups.find((x) => x.suite === s.id).results[m.key];
      expect(`${m.key} ${s.id}`, `${ps.pass}/${ps.runs}`, `${bySuite(s.id, m).pass}/${bySuite(s.id, m).runs}`);
    }
  }
  if (errors.length) {
    console.error(`parse-back check failed, ${path.relative(process.cwd(), out)} left as it was:\n  ${errors.join("\n  ")}`);
    process.exit(1);
  }
  fs.writeFileSync(out, text);
  console.log(`wrote ${path.relative(process.cwd(), out)}`);
  for (const m of models) {
    const t = totals[m.key];
    console.log(`  ${m.label}: ${t.pass}/${t.runs} passed, ${t.rightAnswerEvidence} right answer and evidence, ${usd(t.costUsd)}`);
  }
  if (notGraded.length) console.log(`  not graded (infrastructure errors): ${notGraded.length}`);
  console.log("parse-back check: ok");
}

main();
