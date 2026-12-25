"use client";
import "./why-error-is-17.css";

import { useState } from "react";

type Line = {
  time: string;
  service: string;
  number: number;
  text: string;
  body: string;
};

const LINES: Line[] = [
  { time: "14:02:07.118", service: "checkout-api", number: 9, text: "INFO", body: "POST /api/orders 201 in 84 ms" },
  { time: "14:02:07.402", service: "browser", number: 13, text: "warn", body: "Retrying GET /api/cart after a 503" },
  { time: "14:02:08.015", service: "payments", number: 17, text: "SEVERE", body: "Card authorization failed: gateway timeout after 10000 ms" },
  { time: "14:02:08.230", service: "checkout-api", number: 5, text: "DEBUG", body: "Cache miss for cart:4821" },
  { time: "14:02:08.771", service: "edge-proxy", number: 18, text: "crit", body: "connect() to unix:/run/php-fpm.sock failed (2: No such file or directory)" },
  { time: "14:02:09.006", service: "backup-cron", number: 0, text: "WARNING", body: "Disk usage at 91% on /var/lib/data" },
  { time: "14:02:09.344", service: "inventory", number: 17, text: "ERROR", body: "Stock reservation failed for SKU KB-0193: version conflict" },
  { time: "14:02:09.810", service: "browser", number: 17, text: "ERROR", body: "Uncaught TypeError: Cannot read properties of undefined (reading 'total')" },
  { time: "14:02:10.127", service: "edge-proxy", number: 9, text: "info", body: "client 10.2.0.14 closed keepalive connection" },
  { time: "14:02:10.552", service: "mailer", number: 0, text: "", body: "ERROR Could not send receipt for order 10482: SMTP 550" },
  { time: "14:02:11.019", service: "billing-worker", number: 21, text: "FATAL", body: "Database connection pool exhausted, stopping the worker" },
  { time: "14:02:11.430", service: "payments", number: 9, text: "INFO", body: "Refund 7731 settled" },
];

const FILTERS = [
  { label: "all logs", query: "", keep: () => true },
  { label: 'severity_text = "ERROR"', query: 'severity_text = "ERROR"', keep: (l: Line) => l.text === "ERROR" },
  { label: "severity_number >= 13", query: "severity_number >= 13", keep: (l: Line) => l.number >= 13 },
  { label: "severity_number >= 17", query: "severity_number >= 17", keep: (l: Line) => l.number >= 17 },
  { label: "severity_number = 0", query: "severity_number = 0", keep: (l: Line) => l.number === 0 },
];

const SHORT = ["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"];

const band = (n: number) => (n === 0 ? "none" : SHORT[Math.floor((n - 1) / 4)].toLowerCase());

function shortName(n: number) {
  if (n === 0) return "unset";
  const step = (n - 1) % 4;
  return SHORT[Math.floor((n - 1) / 4)] + (step === 0 ? "" : String(step + 1));
}

export function SeverityFilter() {
  const [active, setActive] = useState(0);
  const filter = FILTERS[active];
  const shown = LINES.filter(filter.keep);

  return (
    <div className="sev-play">
      <div className="sev-filters" role="group" aria-label="Filter">
        <span>Filter:</span>
        {FILTERS.map((f, i) => (
          <button
            key={f.label}
            type="button"
            className={i === active ? "sev-filter is-on" : "sev-filter"}
            aria-pressed={i === active}
            onClick={() => setActive(i)}
          >
            {f.label}
          </button>
        ))}
      </div>
      <div className="sev-window">
        <div className="sev-query">
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
            <circle cx="11" cy="11" r="7" />
            <path d="m20 20-3.5-3.5" />
          </svg>
          <span className={filter.query ? "sev-q" : "sev-q is-empty"}>{filter.query || "all logs"}</span>
          <span className="sev-count" aria-live="polite">
            {shown.length} of {LINES.length} lines
          </span>
        </div>
        <div className="sev-head" aria-hidden="true">
          <span className="sev-time">time</span>
          <span className="sev-service">service</span>
          <span>number</span>
          <span>text</span>
          <span>body</span>
        </div>
        <ul className="sev-rows">
          {shown.map((l) => (
            <li key={l.time} className="sev-row">
              <span className="sev-time">{l.time}</span>
              <span className="sev-service">{l.service}</span>
              <span className={`sev-number is-${band(l.number)}`} title={shortName(l.number)}>
                {l.number}
              </span>
              <span className={l.text ? "sev-text" : "sev-text is-empty"}>{l.text || "(none)"}</span>
              <span className="sev-body">{l.body}</span>
            </li>
          ))}
        </ul>
      </div>
    </div>
  );
}
