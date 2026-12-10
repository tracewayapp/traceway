import Link from "next/link";
import { ArrowRight, FileJson, GitBranch } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";

const DOCS = "https://docs.tracewayapp.com/learn/dashboards#dashboards-as-code";
const KEY = "#9db4ff";
const STR = "#7ee2b8";
const NUM = "#ffd166";

// A real dashboard document: the schema the Edit as JSON dialog and the import API both take.
const DOC = [
  "{",
  '  "schemaVersion": 1,',
  '  "name": "Checkout",',
  '  "widgets": [',
  "    {",
  '      "id": "w_3fa91c07",',
  '      "title": "Checkout p95 by server",',
  '      "widgetType": "line_chart",',
  '      "config": {',
  '        "sources": [{',
  '          "type": "metric",',
  '          "name": "http.server.request.duration",',
  '          "aggregation": "p95",',
  '          "groupBy": "server_name"',
  "        }]",
  "      }",
  "    },",
  "    {",
  '      "id": "w_b2e4d610",',
  '      "title": "Orders per second",',
  '      "widgetType": "single_value",',
  '      "config": {',
  '        "sources": [{',
  '          "type": "promql",',
  '          "query": "sum(rate(orders_created[$__rate_interval]))"',
  "        }]",
  "      }",
  "    }",
  "  ]",
  "}",
];

function hl(line: string) {
  return line.split(/("(?:[^"\\]|\\.)*"(?:\s*:)?|\b\d+\b)/g).map((p, i) => {
    if (!p) return null;
    if (p.startsWith('"')) return <span key={i} style={{ color: p.endsWith(":") ? KEY : STR }}>{p}</span>;
    if (/^\d+$/.test(p)) return <span key={i} style={{ color: NUM }}>{p}</span>;
    return <span key={i} className="text-fg-3">{p}</span>;
  });
}

function FileWindow() {
  return (
    <div
      className="overflow-hidden rounded-xl border border-hair-2 bg-ink-1"
      style={{ boxShadow: "0 30px 80px -30px rgba(0,0,0,0.7)" }}
    >
      <div className="flex items-center gap-3 border-b border-hair bg-ink-2 px-4 py-2.5 font-mono text-[12px]">
        <span className="inline-flex items-center gap-1.5 text-fg-2">
          <GitBranch className="size-3.5" aria-hidden /> main
        </span>
        <span className="text-fg-3">/</span>
        <span className="inline-flex min-w-0 items-center gap-1.5 truncate text-fg-0">
          <FileJson className="size-3.5 shrink-0" style={{ color: NUM }} aria-hidden />
          dashboards/checkout.dashboard.json
        </span>
      </div>
      <div className="overflow-x-auto px-4 py-4 font-mono text-[11.5px] leading-[1.7] sm:text-[12.5px]">
        {DOC.map((l, i) => (
          <div key={i} className="grid grid-cols-[26px_1fr] whitespace-pre">
            <span className="select-none text-right pr-3 text-[10.5px] text-fg-3">{i + 1}</span>
            <span>{hl(l)}</span>
          </div>
        ))}
      </div>
    </div>
  );
}

// D1 hero: the claim on the left, the dashboard itself as a file in the repo on the right.
// The page hero: what a dashboard is (one JSON file), next to that file on main.
export function DashboardsHero() {
  return (
    <section className="hero hero-product relative overflow-hidden">
      <AuroraBackground variant="hero" />
      <div className="wrap relative z-10 grid items-center gap-12 lg:grid-cols-[minmax(0,5fr)_minmax(0,6fr)] lg:gap-14">
        <div>
          <h1>
            Every dashboard is one JSON file <em>you can edit, share and keep in git.</em>
          </h1>
          <p className="hero-sub">
            Build it in the UI or edit the JSON directly, with metrics or PromQL. Share it with every project, send a
            read-only link, and commit the file next to your code.
          </p>
          <div className="hero-cta-row">
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-accent">
              Start for free <ArrowRight className="h-4 w-4" aria-hidden />
            </Link>
            <Link href={DOCS} className="btn btn-ghost">
              How dashboards as code work
            </Link>
          </div>
          <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces Grafana Cloud · PromQL compatible</p>
        </div>
        <div className="min-w-0">
          <FileWindow />
        </div>
      </div>
    </section>
  );
}
