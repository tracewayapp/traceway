import { Check, CircleDot, FileJson, GitPullRequest } from "lucide-react";

type Row = { t: string; kind?: "add" | "del" };

const DIFF: Row[] = [
  { t: "     {" },
  { t: '       "id": "w_3fa91c07",' },
  { t: '       "title": "Checkout latency",', kind: "del" },
  { t: '       "title": "Checkout p95 by server",', kind: "add" },
  { t: '       "widgetType": "line_chart",' },
  { t: '       "config": {' },
  { t: '         "sources": [{' },
  { t: '           "type": "metric",' },
  { t: '           "name": "http.server.request.duration",' },
  { t: '           "aggregation": "avg"', kind: "del" },
  { t: '           "aggregation": "p95",', kind: "add" },
  { t: '           "groupBy": "server_name"', kind: "add" },
  { t: "         }]" },
];

// New-file line numbers; a removed line has none.
const NUMBERED = DIFF.reduce<{ rows: (Row & { n?: number })[]; next: number }>(
  (acc, r) => {
    if (r.kind === "del") acc.rows.push(r);
    else acc.rows.push({ ...r, n: acc.next++ });
    return acc;
  },
  { rows: [], next: 6 },
).rows;

const ADD = "#1baf7a";
const DEL = "#e34948";

const CHECKS = [
  { name: "dashboards / validate", state: "Passed", done: true },
  { name: "dashboards / import", state: "Runs on merge", done: false },
];

function DiffLine({ r, n }: { r: Row; n?: number }) {
  const tone = r.kind === "add" ? ADD : r.kind === "del" ? DEL : undefined;
  return (
    <div
      className="grid grid-cols-[36px_16px_1fr] whitespace-pre pr-4"
      style={tone ? { background: `color-mix(in oklab, ${tone} 12%, white)` } : undefined}
    >
      <span className="select-none pr-2 text-right text-[10.5px] text-fg-3">{n}</span>
      <span className="select-none font-semibold" style={{ color: tone ?? "transparent" }}>
        {r.kind === "add" ? "+" : r.kind === "del" ? "-" : " "}
      </span>
      <span className={tone ? "text-fg-0" : "text-fg-2"}>{r.t}</span>
    </div>
  );
}

function PullRequestCard() {
  return (
    <div
      className="overflow-hidden rounded-2xl border border-hair-2 bg-ink-0"
      style={{ boxShadow: "0 1px 2px rgba(10,14,24,0.05), 0 28px 60px -30px rgba(10,14,24,0.35)" }}
    >
      <div className="border-b border-hair px-5 py-4 sm:px-6">
        <div className="flex flex-wrap items-center gap-3">
          <span
            className="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 font-mono text-[12px] font-semibold text-white"
            style={{ background: ADD }}
          >
            <GitPullRequest className="size-3.5" aria-hidden /> Open
          </span>
          <span className="text-[16px] font-semibold text-fg-0">Checkout dashboard: p95 per server</span>
        </div>
        <div className="mt-2 font-mono text-[12px] text-fg-3">dashboards/p95-latency into main</div>
      </div>

      <div className="flex items-center justify-between gap-3 border-b border-hair bg-ink-1 px-5 py-2.5 font-mono text-[12px] sm:px-6">
        <span className="inline-flex min-w-0 items-center gap-1.5 truncate text-fg-0">
          <FileJson className="size-3.5 shrink-0" style={{ color: "#eda100" }} aria-hidden />
          dashboards/checkout.dashboard.json
        </span>
        <span className="shrink-0">
          <span style={{ color: ADD }}>+3</span> <span style={{ color: DEL }}>-2</span>
        </span>
      </div>

      <div className="overflow-x-auto py-2 font-mono text-[11.5px] leading-[1.8] sm:text-[12.5px]">
        <div className="min-w-max">
          {NUMBERED.map((r, i) => (
            <DiffLine key={i} r={r} n={r.n} />
          ))}
        </div>
      </div>

      <ul className="border-t border-hair">
        {CHECKS.map((c) => (
          <li key={c.name} className="flex items-center justify-between gap-3 border-b border-hair px-5 py-3 last:border-b-0 sm:px-6">
            <span className="inline-flex items-center gap-2 font-mono text-[12.5px] text-fg-0">
              {c.done ? (
                <Check className="size-4" style={{ color: ADD }} strokeWidth={2.5} aria-hidden />
              ) : (
                <CircleDot className="size-4" style={{ color: "#eda100" }} aria-hidden />
              )}
              {c.name}
            </span>
            <span className="font-mono text-[11.5px] text-fg-3">{c.state}</span>
          </li>
        ))}
      </ul>
    </div>
  );
}

const POINTS = ["Export JSON from the dashboard menu", "Validate it in CI before merge", "Import it back with upsert"];

// A dashboard change as a pull request: the JSON diff, the checks and what review gives you.
export function PrDiff() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap grid items-center gap-12 lg:grid-cols-[minmax(0,4fr)_minmax(0,6fr)] lg:gap-16">
        <div>
          <h2 className="max-w-[16ch]">
            Check the JSON into your repo <em>and every change gets a diff and a review.</em>
          </h2>
          <p className="muted mt-4 max-w-[44ch] text-pretty">
            CI imports the file on merge, so every environment shows what the repository says.
          </p>
          <ul className="mt-8 space-y-3">
            {POINTS.map((p) => (
              <li key={p} className="flex items-center gap-2.5 text-[15px] text-fg-1">
                <Check className="size-4 shrink-0 text-ok" strokeWidth={2.5} aria-hidden />
                {p}
              </li>
            ))}
          </ul>
        </div>
        <div className="min-w-0">
          <PullRequestCard />
        </div>
      </div>
    </section>
  );
}
