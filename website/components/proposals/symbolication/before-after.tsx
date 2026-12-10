// Restyled copy of components/symbolication-before-after.tsx: the minified trace a browser sends, a cobalt
// arrow (the stroke and head of the homepage agent tiles), and the frames Traceway stores.

const RAW_FRAMES = [
  "at n (app.min.js:1:63)",
  "at t (app.min.js:1:129)",
  "at app.min.js:1:146",
  "at app.min.js:1:164",
];

const RESOLVED_FRAMES = [
  { fn: "validateUser", file: "src/user.ts", line: "8:11" },
  { fn: "handleSignup", file: "src/index.ts", line: "4:10" },
  { fn: "<anonymous>", file: "src/index.ts", line: "7:1" },
  { fn: "<anonymous>", file: "src/index.ts", line: "7:29" },
];

const PANEL_SHADOW =
  "0 1px 2px rgba(10,14,24,0.05), 0 28px 60px -30px rgba(10,14,24,0.35)";

function PanelHead({ label, tag }: { label: string; tag: string }) {
  return (
    <div
      className="flex items-center justify-between gap-3 px-5 py-3 md:px-6"
      style={{
        borderBottom: "1px solid var(--hair)",
        background: "var(--ink-1)",
      }}
    >
      <span className="text-[13px] font-semibold text-fg-0">{label}</span>
      <span className="truncate rounded-[6px] border border-hair-2 bg-ink-0 px-2 py-0.5 font-mono text-[11.5px] text-fg-2">
        {tag}
      </span>
    </div>
  );
}

function ErrorLine() {
  return (
    <div className="px-5 pt-5 font-mono text-[13.5px] md:px-6 md:text-[14px]">
      <span style={{ color: "var(--crit)" }}>Error</span>
      <span className="text-fg-0">: user has no name</span>
    </div>
  );
}

function CobaltArrow() {
  return (
    <div className="flex items-center justify-center" aria-hidden>
      <svg
        viewBox="0 0 64 16"
        className="hidden h-4 w-16 overflow-visible stroke-blue-deep md:block"
        fill="none"
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        <path d="M1 8h61" />
        <path d="M56 2.5 62 8l-6 5.5" />
      </svg>
      <svg
        viewBox="0 0 16 30"
        className="h-[30px] w-4 overflow-visible stroke-blue-deep md:hidden"
        fill="none"
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        <path d="M8 1v27" />
        <path d="M2.5 22.5 8 28.5l5.5-6" />
      </svg>
    </div>
  );
}

export function SymbolicationBeforeAfterPanels() {
  return (
    <section className="pb-8 pt-16 md:pt-20">
      <div className="wrap">
        <div className="mx-auto grid max-w-[1080px] items-stretch gap-4 md:grid-cols-[minmax(0,1fr)_96px_minmax(0,1fr)] md:gap-0">
          <div
            className="min-w-0 overflow-hidden rounded-[12px] border border-hair-2 bg-ink-0"
            style={{ boxShadow: PANEL_SHADOW }}
          >
            <PanelHead label="What the browser sends" tag="app.min.js" />
            <ErrorLine />
            <ul className="space-y-2.5 px-5 pb-6 pt-4 font-mono text-[13.5px] text-fg-3 md:px-6 md:text-[14px]">
              {RAW_FRAMES.map((f) => (
                <li key={f} style={{ overflowWrap: "anywhere" }}>
                  {f}
                </li>
              ))}
            </ul>
          </div>

          <CobaltArrow />

          <div
            className="min-w-0 overflow-hidden rounded-[12px] border border-hair-2 bg-ink-0"
            style={{ boxShadow: PANEL_SHADOW }}
          >
            <PanelHead label="What Traceway shows" tag="your source" />
            <ErrorLine />
            <ul className="pb-3 pt-3 font-mono text-[13.5px] md:text-[14px]">
              {RESOLVED_FRAMES.map((f, i) => (
                <li
                  key={`${f.file}:${f.line}`}
                  className="flex flex-wrap items-baseline gap-x-2 px-5 py-2 md:px-6"
                  style={{
                    overflowWrap: "anywhere",
                    borderLeft: `3px solid ${i === 0 ? "var(--cobalt)" : "transparent"}`,
                    background:
                      i === 0
                        ? "color-mix(in oklab, var(--cobalt) 7%, transparent)"
                        : undefined,
                  }}
                >
                  <span className="font-semibold text-fg-0">{f.fn}</span>
                  <span className="text-fg-3">in</span>
                  <span className="text-a2">{f.file}</span>
                  <span className="text-fg-3">at line</span>
                  <span style={{ color: "#c26a00" }}>{f.line}</span>
                </li>
              ))}
            </ul>
          </div>
        </div>
      </div>
    </section>
  );
}
