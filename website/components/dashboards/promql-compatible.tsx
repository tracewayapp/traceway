import Link from "next/link";
import { ArrowRight, Check, Database } from "lucide-react";

const OK = "#1baf7a";
const FN = "#2a5bd7";
const STR = "#0f8a5f";

const SETTINGS = [
  { label: "Prometheus server URL", value: "https://cloud.tracewayapp.com/api/prometheus/<project-id>" },
  { label: "Authentication", value: "Basic, password: read token twp_••••" },
];

const RESULT = [
  { route: "/checkout", value: "0.412" },
  { route: "/cart", value: "0.187" },
  { route: "/api/orders", value: "0.094" },
];

function Query() {
  return (
    <>
      <span style={{ color: FN }}>histogram_quantile</span>(0.95, <span style={{ color: FN }}>sum by</span> (http_route) (
      <br />
      {"  "}
      <span style={{ color: FN }}>rate</span>(http_server_request_duration[$__rate_interval])))
    </>
  );
}

function DataSourceCard() {
  return (
    <div
      className="overflow-hidden rounded-2xl border border-hair-2 bg-ink-0"
      style={{ boxShadow: "0 1px 2px rgba(10,14,24,0.05), 0 28px 60px -30px rgba(10,14,24,0.35)" }}
    >
      <div className="flex items-center gap-2.5 border-b border-hair px-5 py-4 sm:px-6">
        <Database className="size-4 shrink-0 text-fg-2" aria-hidden />
        <span className="text-[16px] font-semibold text-fg-0">Grafana data source: Prometheus</span>
      </div>

      <dl className="divide-y divide-hair border-b border-hair">
        {SETTINGS.map((s) => (
          <div key={s.label} className="grid gap-1 px-5 py-3 sm:px-6">
            <dt className="text-[13px] text-fg-2">{s.label}</dt>
            <dd className="min-w-0 break-all font-mono text-[12.5px] text-fg-0">{s.value}</dd>
          </div>
        ))}
      </dl>

      <div className="flex items-center gap-2 border-b border-hair bg-ink-1 px-5 py-2.5 text-[13px] sm:px-6" style={{ color: OK }}>
        <Check className="size-4 shrink-0" strokeWidth={2.5} aria-hidden />
        Successfully queried the Prometheus API.
      </div>

      <div className="px-5 py-4 sm:px-6">
        <div className="font-mono text-[11px] uppercase tracking-[0.08em] text-fg-3">Query</div>
        <div className="mt-2 overflow-x-auto font-mono text-[12px] leading-[1.7] text-fg-1 sm:text-[12.5px]">
          <div className="min-w-max whitespace-pre">
            <Query />
          </div>
        </div>
        <ul className="mt-4 divide-y divide-hair rounded-xl border border-hair font-mono text-[12px] sm:text-[12.5px]">
          {RESULT.map((r) => (
            <li key={r.route} className="flex items-center justify-between gap-4 px-3.5 py-2">
              <span className="min-w-0 truncate text-fg-1">
                {"{"}http_route=<span style={{ color: STR }}>&quot;{r.route}&quot;</span>{"}"}
              </span>
              <span className="shrink-0 tabular-nums text-fg-0">{r.value} s</span>
            </li>
          ))}
        </ul>
      </div>
    </div>
  );
}

const POINTS = [
  "Add a project to Grafana as a Prometheus data source",
  "Write PromQL in any dashboard widget",
  "Imported Grafana dashboards keep their queries",
];

// PromQL compatibility: the Grafana data source settings that point at a project, and a query answered by it.
export function PromqlCompatible() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap grid items-center gap-12 lg:grid-cols-[minmax(0,4fr)_minmax(0,6fr)] lg:gap-16">
        <div>
          <h2 className="max-w-[16ch]">
            PromQL compatible. <em>Keep your Grafana, or leave it.</em>
          </h2>
          <p className="muted mt-4 max-w-[44ch] text-pretty">
            Every project answers the Prometheus query API with the Prometheus engine itself, over the OpenTelemetry
            metrics you already send. Histograms, web vitals and app metrics work with histogram_quantile().
          </p>
          <ul className="mt-8 space-y-3">
            {POINTS.map((p) => (
              <li key={p} className="flex items-center gap-2.5 text-[15px] text-fg-1">
                <Check className="size-4 shrink-0 text-ok" strokeWidth={2.5} aria-hidden />
                {p}
              </li>
            ))}
          </ul>
          <Link href="https://docs.tracewayapp.com/learn/promql" className="btn btn-ghost mt-8">
            Connect Grafana <ArrowRight className="h-4 w-4" aria-hidden />
          </Link>
        </div>
        <div className="min-w-0">
          <DataSourceCard />
        </div>
      </div>
    </section>
  );
}
