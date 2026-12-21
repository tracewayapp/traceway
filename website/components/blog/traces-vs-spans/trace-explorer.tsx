"use client";
import "./traces-vs-spans.css";

import { useState, type CSSProperties } from "react";
import {
  ArrowDownToLine,
  Braces,
  CornerLeftUp,
  Database,
  Globe,
  Inbox,
  X,
  type LucideIcon,
} from "lucide-react";
import {
  SPANS,
  TRACE_ID,
  attributesOf,
  displayName,
  otlpRequest,
  type DemoSpan,
  type Service,
} from "./trace-data";
import { compactJson, highlightJson } from "./otlp-json";

// A copy of the dashboard's span viewer (frontend/src/lib/components/spans): the same
// span types, colors, rows and details panel, drawn from the demo trace instead of the API.

type SpanType = "server" | "http" | "db" | "queue" | "internal";

const TYPE_LABEL: Record<SpanType, string> = {
  server: "Request",
  http: "HTTP call",
  db: "Database",
  queue: "Queue",
  internal: "App code",
};
const TYPE_ORDER: SpanType[] = ["server", "http", "db", "queue", "internal"];
const TYPE_COLOR: Record<SpanType, string> = {
  server: "var(--tw-chart-1)",
  http: "var(--tw-chart-5)",
  db: "var(--tw-chart-3)",
  queue: "var(--tw-chart-4)",
  internal: "var(--tw-neutral)",
};
const TYPE_ICON: Record<SpanType, LucideIcon> = {
  server: ArrowDownToLine,
  http: Globe,
  db: Database,
  queue: Inbox,
  internal: Braces,
};
const SERVICES: Service[] = ["shop-backend", "shop-worker"];
const SERVICE_COLOR: Record<Service, string> = {
  "shop-backend": "var(--tw-chart-1)",
  "shop-worker": "var(--tw-chart-2)",
};
const KIND_LABEL = {
  SERVER: "Server",
  CLIENT: "Client",
  INTERNAL: "Internal",
  CONSUMER: "Consumer",
};

function spanType(s: DemoSpan): SpanType {
  if (s.attributes?.["db.system"]) return "db";
  if (s.kind === "SERVER") return "server";
  if (s.kind === "CONSUMER") return "queue";
  if (s.kind === "CLIENT") return "http";
  return "internal";
}

function formatMs(ms: number): string {
  if (ms < 1) return `${Math.round(ms * 1000)}µs`;
  if (ms < 1000) return `${Math.round(ms)}ms`;
  return `${(ms / 1000).toFixed(2)}s`;
}

type Row = {
  span: DemoSpan;
  type: SpanType;
  depth: number;
  // For each level above the row: whether a guide line continues through it.
  guides: boolean[];
  last: boolean;
  status: string;
  selfMs: number;
};

const TOTAL_MS = 1940;

function buildRows(): Row[] {
  const children = new Map<string, DemoSpan[]>();
  for (const s of SPANS) {
    const list = children.get(s.parentSpanId) ?? [];
    list.push(s);
    children.set(s.parentSpanId, list);
  }
  for (const list of children.values())
    list.sort((a, b) => a.startMs - b.startMs);
  const rows: Row[] = [];
  const walk = (parent: string, depth: number, guides: boolean[]) => {
    const list = children.get(parent) ?? [];
    list.forEach((span, i) => {
      const last = i === list.length - 1;
      const kids = children.get(span.spanId) ?? [];
      let covered = 0;
      let end = -Infinity;
      for (const k of kids) {
        const from = Math.max(k.startMs, end);
        const to = k.startMs + k.durationMs;
        if (to > from) covered += to - from;
        end = Math.max(end, to);
      }
      const code = span.attributes?.["http.response.status_code"];
      rows.push({
        span,
        type: spanType(span),
        depth,
        guides,
        last,
        status: code ? String(code) : "",
        selfMs: Math.max(0, span.durationMs - covered),
      });
      walk(span.spanId, depth + 1, depth > 0 ? [...guides, !last] : guides);
    });
  };
  walk("", 0, []);
  return rows;
}

const ROWS = buildRows();
const BY_ID = new Map(ROWS.map((r) => [r.span.spanId, r]));
const TICKS = [0, 500, 1000, 1500];
const pct = (ms: number) => (ms / TOTAL_MS) * 100;

const TABS = [
  "Waterfall",
  "Table",
  "shop-worker.json",
  "shop-backend.json",
] as const;
type Tab = (typeof TABS)[number];

function TypeIcon({ row, size = 14 }: { row: Row; size?: number }) {
  const Icon = TYPE_ICON[row.type];
  return <Icon size={size} strokeWidth={1.75} aria-hidden="true" />;
}

function iconColor(row: Row) {
  return row.span.error ? "var(--tw-error)" : TYPE_COLOR[row.type];
}

function Waterfall({
  selected,
  onPick,
}: {
  selected: string | null;
  onPick: (id: string) => void;
}) {
  return (
    <div className="tw-wf" role="tree" aria-label="Spans of the trace">
      <div className="tw-wf-head">
        <div className="tw-wf-name tw-wf-trace">
          trace <span>{TRACE_ID.slice(0, 16)}…</span>
        </div>
        <div className="tw-wf-track">
          {TICKS.map((ms) => (
            <span
              key={ms}
              className="tw-wf-tick"
              style={{ left: `${pct(ms)}%` }}
            >
              {ms === 0 ? "0" : formatMs(ms).replace(".00", "")}
            </span>
          ))}
        </div>
      </div>
      <div className="tw-wf-body">
        <div className="tw-wf-grid" aria-hidden="true">
          {TICKS.map((ms) => (
            <span key={ms} style={{ left: `${pct(ms)}%` }} />
          ))}
        </div>
        {ROWS.map((row) => {
          const { span } = row;
          const left = pct(span.startMs);
          const width = pct(span.durationMs);
          const inside = width > 14;
          const color = iconColor(row);
          const fill = span.error
            ? "repeating-linear-gradient(-45deg, var(--tw-error) 0 2.5px, color-mix(in oklab, var(--tw-error) 30%, transparent) 2.5px 5px)"
            : TYPE_COLOR[row.type];
          return (
            <button
              key={span.spanId}
              type="button"
              role="treeitem"
              aria-selected={selected === span.spanId}
              className="tw-wf-row"
              style={
                {
                  "--svc": SERVICE_COLOR[span.service],
                } as CSSProperties
              }
              onClick={() => onPick(span.spanId)}
            >
              <span className="tw-wf-name">
                {row.guides.map((on, i) => (
                  <span key={i} className={`tw-guide${on ? " on" : ""}`} />
                ))}
                {row.depth > 0 && (
                  <span
                    className={`tw-guide elbow${row.last ? " last" : ""}`}
                  />
                )}
                <span className="tw-wf-icon" style={{ color }}>
                  <TypeIcon row={row} />
                </span>
                <span
                  className="tw-wf-label"
                  style={span.error ? { color: "var(--tw-error)" } : undefined}
                >
                  {displayName(span)}
                </span>
                {row.status && (
                  <span className="tw-wf-status">{row.status}</span>
                )}
              </span>
              <span className="tw-wf-track">
                <span
                  className="tw-wf-bar"
                  style={{
                    left: `${left}%`,
                    width: `${width}%`,
                    background: fill,
                  }}
                >
                  {inside && (
                    <span className={`tw-wf-dur in${span.error ? " err" : ""}`}>
                      {formatMs(span.durationMs)}
                    </span>
                  )}
                </span>
                {!inside && (
                  <span
                    className="tw-wf-dur"
                    style={
                      left + width > 78
                        ? { right: `${100 - left + 0.6}%` }
                        : { left: `calc(${left + width}% + 6px)` }
                    }
                  >
                    {formatMs(span.durationMs)}
                  </span>
                )}
              </span>
            </button>
          );
        })}
      </div>
    </div>
  );
}

function Details({
  row,
  onPick,
  onClose,
}: {
  row: Row;
  onPick: (id: string) => void;
  onClose: () => void;
}) {
  const { span } = row;
  const parent = BY_ID.get(span.parentSpanId);
  const kids = ROWS.filter((r) => r.span.parentSpanId === span.spanId);
  const attrs = attributesOf(span);
  const stats: [string, string][] = [
    ["Duration", formatMs(span.durationMs)],
    ["Self time", formatMs(row.selfMs)],
    ["Of trace", `${Math.round(pct(span.durationMs))}%`],
    ["Starts at", `+${formatMs(span.startMs)}`],
  ];
  const fields: [string, string][] = [
    ["Project", "Shoply API"],
    ["Service", span.service],
    ["Kind", KIND_LABEL[span.kind]],
    ["Status", span.error ? "Error" : "Unset"],
    ["Scope", span.service],
    ["Trace", TRACE_ID],
    ["Span", span.spanId],
  ];
  const link = (r: Row, up: boolean) => (
    <button
      key={r.span.spanId}
      type="button"
      className="tw-dt-link"
      onClick={() => onPick(r.span.spanId)}
    >
      {up && <CornerLeftUp size={14} className="tw-dt-muted" />}
      <span style={{ color: iconColor(r) }}>
        <TypeIcon row={r} />
      </span>
      <span className="tw-dt-link-name">{displayName(r.span)}</span>
      <span className="tw-dt-muted">{formatMs(r.span.durationMs)}</span>
    </button>
  );
  return (
    <aside className="tw-dt" aria-label="Span details">
      <div className="tw-dt-top">
        <span
          className="tw-dt-badge"
          style={{
            color: iconColor(row),
            background: `color-mix(in oklab, ${iconColor(row)} 16%, transparent)`,
          }}
        >
          <TypeIcon row={row} size={18} />
        </span>
        <div className="tw-dt-title">
          <div className="tw-dt-muted">
            {TYPE_LABEL[row.type]}
            {row.status && <> · {row.status}</>}
          </div>
          <div
            className="tw-dt-name"
            style={span.error ? { color: "var(--tw-error)" } : undefined}
          >
            {displayName(span)}
          </div>
        </div>
        <button
          type="button"
          className="tw-dt-close"
          aria-label="Close span details"
          onClick={onClose}
        >
          <X size={16} />
        </button>
      </div>
      <div className="tw-dt-range">
        <span
          style={{
            left: `${pct(span.startMs)}%`,
            width: `max(2px, ${pct(span.durationMs)}%)`,
            background: span.error ? "var(--tw-error)" : TYPE_COLOR[row.type],
          }}
        />
      </div>
      <div className="tw-dt-scale">
        <span>0</span>
        <span>{formatMs(TOTAL_MS)}</span>
      </div>
      <div className="tw-dt-stats">
        {stats.map(([label, value]) => (
          <div key={label}>
            <small>{label}</small>
            {value}
          </div>
        ))}
      </div>
      {span.error && <p className="tw-dt-error">{span.error}</p>}
      <dl className="tw-dt-fields">
        {fields.map(([label, value]) => (
          <div key={label}>
            <dt>{label}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
      {(parent || kids.length > 0) && (
        <div className="tw-dt-section">
          {parent && link(parent, true)}
          {kids.length > 0 && (
            <>
              <h4>Children · {kids.length}</h4>
              {kids.map((k) => link(k, false))}
            </>
          )}
        </div>
      )}
      <div className="tw-dt-section">
        <h4>Attributes</h4>
        {attrs.length ? (
          <dl className="tw-dt-attrs">
            {attrs.map(({ key, value }) => (
              <div key={key}>
                <dt>{key}</dt>
                <dd>
                  {"intValue" in value ? value.intValue : value.stringValue}
                </dd>
              </div>
            ))}
          </dl>
        ) : (
          <p className="tw-dt-muted">This span has no attributes.</p>
        )}
      </div>
    </aside>
  );
}

// Hovering an id lights up every row that carries it, as its own span_id or as a
// parent_span_id: a span and its children, the links that make the tree.
function SpanTable({ onPick }: { onPick: (id: string) => void }) {
  const [hot, setHot] = useState<string | null>(null);
  const idCell = (value: string, className: string) => {
    if (!value) return <td className={className}>—</td>;
    return (
      <td
        className={`${className} tw-c-id`}
        data-hit={hot === value ? "" : undefined}
        tabIndex={0}
        onMouseEnter={() => setHot(value)}
        onFocus={() => setHot(value)}
        onBlur={() => setHot(null)}
      >
        {value}
      </td>
    );
  };
  return (
    <div className="tw-table-wrap">
      <p className="tw-table-hint">
        Hover a span_id or parent_span_id to see every row that shares it.
      </p>
      <table
        className="tw-table"
        data-hot={hot ? "" : undefined}
        onMouseLeave={() => setHot(null)}
      >
        <thead>
          <tr>
            <th>span_id</th>
            <th>parent_span_id</th>
            <th>name</th>
            <th>service</th>
            <th>kind</th>
            <th>start</th>
            <th>duration</th>
            <th>status</th>
          </tr>
        </thead>
        <tbody>
          {SPANS.map((s) => (
            <tr
              key={s.spanId}
              data-match={
                hot && (s.spanId === hot || s.parentSpanId === hot)
                  ? ""
                  : undefined
              }
              onClick={() => onPick(s.spanId)}
            >
              {idCell(s.spanId, "tw-c-span")}
              {idCell(s.parentSpanId, "tw-c-parent")}
              <td className="tw-c-name">{s.name}</td>
              <td>{s.service}</td>
              <td>{s.kind}</td>
              <td className="tw-c-num">+{formatMs(s.startMs)}</td>
              <td className="tw-c-num">{formatMs(s.durationMs)}</td>
              <td className={s.error ? "tw-c-err" : undefined}>
                {s.error ? "ERROR" : "UNSET"}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function TraceExplorer() {
  const [tab, setTab] = useState<Tab>("Waterfall");
  const [selected, setSelected] = useState<string | null>(null);
  const row = selected ? BY_ID.get(selected) : undefined;
  const pick = (id: string) => {
    setSelected(id);
    setTab("Waterfall");
  };
  const counts = TYPE_ORDER.map((t) => ({
    type: t,
    count: ROWS.filter((r) => r.type === t).length,
  })).filter((c) => c.count);
  const serviceStats = SERVICES.map((service) => {
    const own = ROWS.filter((r) => r.span.service === service);
    return {
      service,
      count: own.length,
      selfMs: own.reduce((sum, r) => sum + r.selfMs, 0),
    };
  });

  return (
    <figure className="tw-explorer">
      <div className="tw-card">
        <div className="tw-tabs" role="tablist" aria-label="Views of the trace">
          {TABS.map((t) => (
            <button
              key={t}
              type="button"
              role="tab"
              aria-selected={tab === t}
              onClick={() => setTab(t)}
            >
              {t}
            </button>
          ))}
        </div>

        {tab === "Waterfall" && (
          <div role="tabpanel" className="tw-pad">
            <h3 className="tw-title">Spans</h3>
            <p className="tw-summary">
              14 spans across 2 services, 1.9s end to end,{" "}
              <span style={{ color: "var(--tw-error)" }}>2 errors</span>
            </p>
            <div className="tw-counts">
              {counts.map(({ type, count }) => {
                const Icon = TYPE_ICON[type];
                return (
                  <span key={type}>
                    <Icon
                      size={13}
                      strokeWidth={1.75}
                      style={{ color: TYPE_COLOR[type] }}
                      aria-hidden="true"
                    />
                    {TYPE_LABEL[type]} <b>{count}</b>
                  </span>
                );
              })}
            </div>
            <div className="tw-services">
              {serviceStats.map((s) => (
                <span key={s.service}>
                  <i style={{ background: SERVICE_COLOR[s.service] }} />
                  {s.service}
                  <small>
                    {s.count} spans · {formatMs(s.selfMs)}
                  </small>
                </span>
              ))}
            </div>
            <Waterfall selected={selected} onPick={setSelected} />
            {row ? (
              <Details
                row={row}
                onPick={setSelected}
                onClose={() => setSelected(null)}
              />
            ) : (
              <p className="tw-hint">Click a span to see its details.</p>
            )}
          </div>
        )}

        {tab === "Table" && (
          <div role="tabpanel">
            <SpanTable onPick={pick} />
          </div>
        )}

        {tab.endsWith(".json") && (
          <div role="tabpanel">
            <div className="tw-legend">
              <span>
                <i style={{ background: "var(--tw-id-trace)" }} />
                traceId
              </span>
              <span>
                <i style={{ background: "var(--tw-id-span)" }} />
                spanId
              </span>
              <span>
                <i style={{ background: "var(--tw-id-parent)" }} />
                parentSpanId
              </span>
              <span className="tw-legend-note">POST /api/otel/v1/traces</span>
            </div>
            <pre className="tw-json">
              {highlightJson(
                compactJson(
                  JSON.stringify(
                    otlpRequest([tab.replace(".json", "") as Service]),
                    null,
                    2,
                  ),
                ),
              )}
            </pre>
          </div>
        )}
      </div>
      <figcaption>
        The demo shop&apos;s confirmation email job: one trace, 14 spans, two
        services. Click a span to open it, or switch to the table and the two
        OTLP exports the waterfall is drawn from.
      </figcaption>
    </figure>
  );
}
