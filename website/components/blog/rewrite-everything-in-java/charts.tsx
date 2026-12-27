"use client";

import { useEffect, useState, type CSSProperties, type PointerEvent, type ReactNode } from "react";
import { Check, Database, Pause, Play, RotateCcw } from "lucide-react";
import measurements from "@/public/blog/rewrite-everything-in-java/measurements.json";
import { TabbedCard } from "./tabbed-card";
import "./charts.css";

const { pilot, runs, workloads } = measurements;
const languages = ["go", "rust", "java"] as const;
type Language = (typeof languages)[number];
const names = { go: "Go", rust: "Rust", java: "Java" };
const colors = { go: "var(--tw-chart-1)", rust: "var(--rewrite-rust)", java: "var(--rewrite-java)" };
const mainRuns = runs.filter((run) => run.limitGiB === 2);
const groups = ["All eight", "Reads", "Uploads"] as const;
type Group = (typeof groups)[number];
type Run = (typeof runs)[number];

function score(run: Run, server: Language | "largerHeap", group: Group = "All eight") {
  const ratios = run[server].requestsPerSecond.map((rate, i) => rate / run.go.requestsPerSecond[i]);
  const selected = group === "All eight" ? ratios : group === "Reads" ? ratios.slice(0, 4) : ratios.slice(4);
  return Math.pow(selected.reduce((product, ratio) => product * ratio, 1), 1 / selected.length);
}

function rateLabel(value: number) {
  return value.toLocaleString("en-US", { maximumFractionDigits: value < 100 ? 1 : 0 });
}

const samples = pilot.requestsPerSecond;
const last = samples.length - 1;
const x = (index: number) => (index / last) * 100;
const y = (value: number) => 100 - (value / 12000) * 100;
const points = samples.map((value, i) => `${x(i)},${y(value)}`).join(" ");
const interval = (i: number) => `${i * pilot.intervalSeconds}–${(i + 1) * pilot.intervalSeconds} s`;

export function JavaWarmup() {
  const [index, setIndex] = useState(last);
  const [playing, setPlaying] = useState(false);
  const rate = rateLabel(samples[index]);
  const action = playing ? "Pause" : index === last ? "Replay" : "Play";

  function seek(sample: number) {
    setPlaying(false);
    setIndex(sample);
  }

  function seekAt(event: PointerEvent<HTMLDivElement>) {
    const { left, width } = event.currentTarget.getBoundingClientRect();
    const sample = Math.round(((event.clientX - left) / width) * last);
    seek(Math.max(0, Math.min(last, sample)));
  }

  useEffect(() => {
    if (!playing) return;
    const timer = setTimeout(() => {
      setIndex(index + 1);
      if (index + 1 === last) setPlaying(false);
    }, 350);
    return () => clearTimeout(timer);
  }, [index, playing]);

  return (
    <figure className="tw-explorer rewrite-chart rewrite-warmup" aria-label="Java warm-up">
      <div className="tw-card">
        <div className="tw-pad">
          <div className="rewrite-head">
            <h3 className="tw-title">Java warm-up</h3>
            <p className="tw-summary">GET /api/projects · {pilot.storage} · {pilot.intervalSeconds}-second samples</p>
            <div className="tw-services">
              <span><i />{rate} <small>req/s</small></span>
            </div>
          </div>
          <div
            className="rewrite-plot"
            aria-hidden="true"
            onPointerDown={(event) => {
              if (!event.isPrimary || event.button !== 0) return;
              event.currentTarget.setPointerCapture(event.pointerId);
              seekAt(event);
            }}
            onPointerMove={(event) => {
              if (event.currentTarget.hasPointerCapture(event.pointerId)) seekAt(event);
            }}
          >
            {[0, 3000, 6000, 9000, 12000].map((tick) => (
              <span key={tick} className="rewrite-grid" style={{ top: `${y(tick)}%` }}>
                <span>{tick ? `${tick / 1000}k` : 0}</span>
              </span>
            ))}
            {[0, 3, 7, 11, 15].map((i) => (
              <span key={i} className="rewrite-time" style={{ left: `${x(i)}%` }}>
                <span>{(i + 1) * pilot.intervalSeconds}s</span>
              </span>
            ))}
            <svg viewBox="0 0 100 100" preserveAspectRatio="none">
              <polygon points={`0,100 ${points} 100,100`} fill="currentColor" fillOpacity=".08" />
              <polyline points={points} fill="none" stroke="currentColor" strokeWidth="2" vectorEffect="non-scaling-stroke" />
            </svg>
            {[11, last].map((i) => (
              <span className="rewrite-mark" key={i} style={{ left: `${x(i)}%`, top: `${y(samples[i])}%` }}>
                <span>{rateLabel(samples[i])}</span>
              </span>
            ))}
            <div className="rewrite-future" style={{ left: `${x(index)}%` }} />
            <span className="rewrite-cursor" style={{ left: `${x(index)}%` }}>
              <span style={{ top: `${y(samples[index])}%` }} />
            </span>
          </div>
          <div className="rewrite-scrubber">
            <button
              type="button"
              onClick={() => {
                if (index === last) setIndex(0);
                setPlaying(!playing);
              }}
              aria-label={`${action} warm-up`}
            >
              {playing ? <Pause /> : index === last ? <RotateCcw /> : <Play />}
              {action}
            </button>
            <input
              type="range"
              min={0}
              max={last}
              value={index}
              aria-label="Five-second sample"
              aria-valuetext={`${interval(index)}, ${rate} requests per second`}
              onChange={(event) => seek(event.currentTarget.valueAsNumber)}
            />
            <span>{interval(index)}</span>
          </div>
        </div>
      </div>
    </figure>
  );
}

type Bar = { language: Language; value: number; label: string; detail?: string };

function Scale({ ticks }: { ticks: string[] }) {
  return (
    <div className="tw-wf-head" aria-hidden="true">
      <div className="tw-wf-name tw-wf-trace">Backend</div>
      <div className="tw-wf-track">
        {ticks.map((tick, i) => (
          <span key={tick} className="tw-wf-tick" style={{ left: `${i * 100 / (ticks.length - 1)}%` }}>
            {tick}
          </span>
        ))}
      </div>
    </div>
  );
}

function Bars({ rows, max, steps }: { rows: Bar[]; max: number; steps: number }) {
  return (
    <div className="tw-wf-body">
      <div className="tw-wf-grid" aria-hidden="true">
        {Array.from({ length: steps + 1 }, (_, i) => (
          <span key={i} style={{ left: `${i * 100 / steps}%` }} />
        ))}
      </div>
      {rows.map(({ language, value, label, detail }) => {
        const width = (value / max) * 100;
        return (
          <div
            className="tw-wf-row"
            key={language + (detail ?? "")}
            style={{ "--svc": colors[language] } as CSSProperties}
          >
            <div className="tw-wf-name">
              {names[language]}
              {detail && <span className="rewrite-heap-size">{detail}</span>}
            </div>
            <div className="tw-wf-track">
              <span className="tw-wf-bar" style={{ width: `${width}%`, background: colors[language] }}>
                <span className="tw-wf-dur in">{label}</span>
              </span>
            </div>
          </div>
        );
      })}
    </div>
  );
}

export function BackendThroughput() {
  const [group, setGroup] = useState<Group>("All eight");
  return (
    <figure className="tw-explorer rewrite-chart rewrite-throughput" aria-label="Throughput comparison">
      <TabbedCard label="Workloads" tabs={groups} selected={group} onSelect={setGroup}>
        <div className="tw-pad">
          <h3 className="tw-title">Throughput relative to Go</h3>
          <p className="tw-summary">A score of 1.5× means 50% more requests per second than Go.</p>
          <div className="tw-wf rewrite-bars">
            <Scale ticks={["0", "0.5×", "1×", "1.5×", "2×", "2.5×"]} />
            {mainRuns.map((run) => {
              const rust = score(run, "rust", group);
              const java = score(run, "java", group);
              const [leader, other] = rust > java ? ["Rust", "Java"] : ["Java", "Rust"];
              const lead = (Math.max(rust, java) / Math.min(rust, java) - 1) * 100;
              const rows = languages.map((language) => {
                const value = score(run, language, group);
                return { language, value, label: `${value.toFixed(2)}×` };
              });
              return (
                <div key={run.storage}>
                  <div className="rewrite-storage">
                    <span><Database size={14} strokeWidth={1.75} aria-hidden="true" />{run.storage}</span>
                    <span>{leader} +{lead.toFixed(1)}% vs {other}</span>
                  </div>
                  <Bars rows={rows} max={2.5} steps={5} />
                </div>
              );
            })}
          </div>
          <p className="tw-hint">Each backend had 1 vCPU and 2 GiB of RAM. All workloads count equally.</p>
        </div>
      </TabbedCard>
    </figure>
  );
}

const duckdb = mainRuns.find((run) => run.storage === "DuckDB")!;
const views = ["Requests/s", "Relative to Go"] as const;
const rates = workloads.map((workload, i) => {
  const rate = (language: Language) => duckdb[language].requestsPerSecond[i];
  const winner = languages.reduce((a, b) => rate(a) > rate(b) ? a : b);
  return { workload, winner, rate };
});

function ResultCell({ language, fastest, children }: {
  language: Language;
  fastest: boolean;
  children: ReactNode;
}) {
  return (
    <td className={fastest ? "rewrite-fastest" : undefined} style={{ "--svc": colors[language] } as CSSProperties}>
      {fastest && <><Check aria-hidden="true" size={13} /><span className="sr-only">Fastest, </span></>}
      {children}
    </td>
  );
}

export function BenchmarkHeadline() {
  const [view, setView] = useState<(typeof views)[number]>("Requests/s");
  const relative = view === "Relative to Go";
  const projectRatio = rates[0].rate("rust") / rates[0].rate("go");
  const bestGoRatio = Math.max(...rates.map(({ rate }) => rate("go") / rate("rust")));
  const overallWinner = languages.reduce((a, b) => score(duckdb, a) > score(duckdb, b) ? a : b);

  return (
    <figure className="tw-explorer rewrite-chart" aria-label="DuckDB results by workload">
      <TabbedCard label="Throughput units" tabs={views} selected={view} onSelect={setView}>
        <div className="tw-pad">
          <h3 className="tw-title">Eight workloads on DuckDB</h3>
          <p className="tw-summary">
            {relative
              ? "Each number is a multiple of Go’s throughput on that workload."
              : "Each check marks the backend that handled the most requests per second."}
          </p>
          <div className="tw-services">
            {languages.map((language) => {
              const wins = rates.filter((row) => row.winner === language).length;
              return (
                <span key={language}>
                  <i style={{ background: colors[language] }} />
                  {names[language]} <small>{wins} {wins === 1 ? "win" : "wins"}</small>
                </span>
              );
            })}
          </div>
          <table className="rewrite-results" aria-label={`DuckDB, 2 GiB, ${view}`}>
            <thead>
              <tr>
                <th scope="col">Workload</th>
                {languages.map((language) => <th key={language} scope="col">{names[language]}</th>)}
              </tr>
            </thead>
            <tbody>
              {rates.map(({ workload, winner, rate }) => (
                <tr key={workload}>
                  <th scope="row">{workload}</th>
                  {languages.map((language) => (
                    <ResultCell key={language} language={language} fastest={winner === language}>
                      {relative ? `${(rate(language) / rate("go")).toFixed(2)}×` : rateLabel(rate(language))}
                    </ResultCell>
                  ))}
                </tr>
              ))}
            </tbody>
            <tfoot>
              <tr>
                <th scope="row">Overall vs Go</th>
                {languages.map((language) => (
                  <ResultCell key={language} language={language} fastest={overallWinner === language}>
                    {score(duckdb, language).toFixed(2)}×
                  </ResultCell>
                ))}
              </tr>
            </tfoot>
          </table>
          <p className="tw-hint">
            The size of each win counts. Go’s biggest lead over Rust was {Math.round((bestGoRatio - 1) * 100)}%.
            Rust led Go by {Math.round((projectRatio - 1) * 100)}% on the project list.
          </p>
        </div>
      </TabbedCard>
    </figure>
  );
}

const storages = mainRuns.map((run) => run.storage);

export function JavaHeap() {
  const [storage, setStorage] = useState("PostgreSQL + ClickHouse");
  const [limit, setLimit] = useState(4);
  const run = runs.find((r) => r.storage === storage && r.limitGiB === limit)!;
  const extra = run.largerHeap.peakMiB - run.java.peakMiB;
  const gain = (score(run, "largerHeap") / score(run, "java") - 1) * 100;
  const heap = `${run.largerHeap.maxHeapMiB / 1024} GiB`;
  const baseHeap = `${run.java.maxHeapMiB} MiB`;
  const rows = (["go", "rust", "java", "largerHeap"] as const).map((server): Bar => {
    const value = run[server].peakMiB;
    return {
      language: server === "largerHeap" ? "java" : server,
      detail: server === "java" ? `${baseHeap} heap` : server === "largerHeap" ? `${heap} heap` : undefined,
      value,
      label: `${rateLabel(value)} MiB`,
    };
  });

  return (
    <figure className="tw-explorer rewrite-chart rewrite-memory" aria-label="Peak server memory">
      <TabbedCard label="Storage setup" tabs={storages} selected={storage} onSelect={setStorage}>
        <div className="tw-pad">
          <div className="rewrite-head">
            <h3 className="tw-title">Peak server memory</h3>
            <div className="rewrite-limits" role="group" aria-label="Server memory limit">
              Server limit
              {[2, 4].map((size) => (
                <button key={size} type="button" aria-pressed={limit === size} onClick={() => setLimit(size)}>
                  {size} GiB
                </button>
              ))}
            </div>
          </div>
          <p className="tw-summary">Memory used by the backend, excluding external databases.</p>
          <div className="tw-wf rewrite-bars">
            <Scale ticks={["0", "512 MiB", "1 GiB", "1.5 GiB", "2 GiB"]} />
            <Bars rows={rows} max={2048} steps={4} />
          </div>
          <div className="tw-dt-stats rewrite-delta" aria-live="polite">
            <div><small>Java heap limit</small>{baseHeap} → {heap}</div>
            <div><small>Peak memory</small>+{extra} MiB</div>
            <div><small>Throughput</small>{gain > 0 ? "+" : ""}{gain.toFixed(1)}%</div>
          </div>
        </div>
      </TabbedCard>
    </figure>
  );
}
