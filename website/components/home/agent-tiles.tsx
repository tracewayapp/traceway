import Image from "next/image";

import { SkillInstallCommand } from "@/components/skill-install-command";

// Agent names from /product/agent-skills: "Works with Claude Code, Cursor, Codex, and any agent that reads SKILL.md."
// Cursor and Codex use the same icons as the docs' coding-agent dropdown (docs/components/SkillAgent.jsx).
// Traceway AI is the agent in Traceway Cloud's chat tab, drawn with its own mark (traceway-cloud ai-icon.svelte).
type Agent = { name: string; mark: "claude" | "cursor" | "openai" | "traceway" | "terminal"; open?: boolean };
const AGENTS: Agent[] = [
  { name: "Claude Code", mark: "claude" },
  { name: "Cursor", mark: "cursor" },
  { name: "Codex", mark: "openai" },
  { name: "Traceway AI", mark: "traceway" },
  { name: "agent that supports SKILL.md or MCP", mark: "terminal", open: true },
];

// The Traceway AI mark: a broken ring around a prompt.
function TracewayAiMark() {
  return (
    <svg viewBox="0 0 24 24" className="size-7 shrink-0 text-cobalt" fill="none" stroke="currentColor" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
      <path
        transform="scale(.048)"
        strokeWidth="38"
        d="M250 41.67c115.06 0 208.33 93.27 208.33 208.33c0 37.94-10.15 73.54-27.88 104.17M104.17 101.23A207.71 207.71 0 0 0 41.67 250c0 115.06 93.27 208.33 208.33 208.33c37.94 0 73.54-10.15 104.17-27.88"
      />
      <path strokeWidth="2" d="M7.2 8.5l3.5 3.5-3.5 3.5M13 15.5h4.2" />
    </svg>
  );
}

const DOCS_ICONS = {
  cursor: { d: "M11.503.131 1.891 5.678a.84.84 0 0 0-.42.726v11.188c0 .3.162.575.42.724l9.609 5.55a1 1 0 0 0 .998 0l9.61-5.55a.84.84 0 0 0 .42-.724V6.404a.84.84 0 0 0-.42-.726L12.497.131a1.01 1.01 0 0 0-.996 0M2.657 6.338h18.55c.263 0 .43.287.297.515L12.23 22.918c-.062.107-.229.064-.229-.06V12.335a.59.59 0 0 0-.295-.51l-9.11-5.257c-.109-.063-.064-.23.061-.23", evenOdd: false },
  openai: { d: "M8.086.457a6.105 6.105 0 013.046-.415c1.333.153 2.521.72 3.564 1.7a.117.117 0 00.107.029c1.408-.346 2.762-.224 4.061.366l.063.03.154.076c1.357.703 2.33 1.77 2.918 3.198.278.679.418 1.388.421 2.126a5.655 5.655 0 01-.18 1.631.167.167 0 00.04.155 5.982 5.982 0 011.578 2.891c.385 1.901-.01 3.615-1.183 5.14l-.182.22a6.063 6.063 0 01-2.934 1.851.162.162 0 00-.108.102c-.255.736-.511 1.364-.987 1.992-1.199 1.582-2.962 2.462-4.948 2.451-1.583-.008-2.986-.587-4.21-1.736a.145.145 0 00-.14-.032c-.518.167-1.04.191-1.604.185a5.924 5.924 0 01-2.595-.622 6.058 6.058 0 01-2.146-1.781c-.203-.269-.404-.522-.551-.821a7.74 7.74 0 01-.495-1.283 6.11 6.11 0 01-.017-3.064.166.166 0 00.008-.074.115.115 0 00-.037-.064 5.958 5.958 0 01-1.38-2.202 5.196 5.196 0 01-.333-1.589 6.915 6.915 0 01.188-2.132c.45-1.484 1.309-2.648 2.577-3.493.282-.188.55-.334.802-.438.286-.12.573-.22.861-.304a.129.129 0 00.087-.087A6.016 6.016 0 015.635 2.31C6.315 1.464 7.132.846 8.086.457zm-.804 7.85a.848.848 0 00-1.473.842l1.694 2.965-1.688 2.848a.849.849 0 001.46.864l1.94-3.272a.849.849 0 00.007-.854l-1.94-3.393zm5.446 6.24a.849.849 0 000 1.695h4.848a.849.849 0 000-1.696h-4.848z", evenOdd: true },
};

function DocsIcon({ name }: { name: keyof typeof DOCS_ICONS }) {
  const icon = DOCS_ICONS[name];
  return (
    <svg viewBox="0 0 24 24" className="size-6 shrink-0 text-fg-0" fill="currentColor" fillRule={icon.evenOdd ? "evenodd" : undefined} aria-hidden>
      <path d={icon.d} />
    </svg>
  );
}

function AgentMark({ a }: { a: Agent }) {
  if (a.mark === "claude")
    return <Image src="/images/claudebot.png" alt="" width={152} height={97} className="h-7 w-auto shrink-0" style={{ imageRendering: "pixelated" }} />;
  if (a.mark === "cursor") return <DocsIcon name="cursor" />;
  if (a.mark === "openai") return <DocsIcon name="openai" />;
  if (a.mark === "traceway") return <TracewayAiMark />;
  // A terminal window (Bootstrap Icons "terminal", MIT): any other agent, in its own terminal.
  return (
    <svg viewBox="0 0 16 16" className="size-6 shrink-0 text-fg-0" fill="currentColor" aria-hidden>
      <path d="M6 9a.5.5 0 0 1 .5-.5h3a.5.5 0 0 1 0 1h-3A.5.5 0 0 1 6 9M3.854 4.146a.5.5 0 1 0-.708.708L4.793 6.5L3.146 8.146a.5.5 0 1 0 .708.708l2-2a.5.5 0 0 0 0-.708z" />
      <path d="M2 1a2 2 0 0 0-2 2v10a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V3a2 2 0 0 0-2-2zm12 1a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H2a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1z" />
    </svg>
  );
}

const SIGNALS = [
  { name: "Exceptions", tone: "#e34948" },
  { name: "Logs", tone: "#1baf7a" },
  { name: "Traces", tone: "#2a78d6" },
  { name: "Metrics", tone: "#eda100" },
];

const TILE_SHADOW = "0 1px 2px rgba(10,14,24,0.04), 0 14px 30px -20px rgba(10,14,24,0.25)";

function AgentTile({ a }: { a: Agent }) {
  return (
    <div
      className={`flex h-full min-h-[68px] items-center gap-3 rounded-[8px] bg-ink-0 px-4 py-3 ${
        a.open ? "border border-dashed border-hair-2" : "border border-hair-2"
      }`}
      style={a.open ? undefined : { boxShadow: TILE_SHADOW }}
    >
      <AgentMark a={a} />
      <span
        className={`min-w-0 font-mono ${
          a.open ? "text-[12.5px] leading-snug text-fg-2" : "text-[15px] font-semibold text-fg-0"
        }`}
      >
        {a.name}
      </span>
    </div>
  );
}

// The agents a team already uses, wired into one Traceway tile, over the skills install command.
export function AgentTiles() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap">
        <div className="mx-auto max-w-[760px] text-center">
          <h2>
            Claude Code, Cursor and Codex <em>debug against your production data after one command.</em>
          </h2>
        </div>

        <div className="mx-auto mt-12 grid max-w-[920px] items-stretch gap-4 md:grid-cols-[minmax(0,1fr)_130px_minmax(0,1fr)] md:gap-0">
          <ul className="grid grid-cols-2 gap-3 md:grid-cols-1 md:grid-rows-5 md:gap-0">
            {AGENTS.map((a) => (
              <li key={a.name} className={`md:py-1.5 ${a.open ? "col-span-2 md:col-span-1" : ""}`}>
                <AgentTile a={a} />
              </li>
            ))}
          </ul>

          {/* The RUM page's arrows (.stair-arrow): solid cobalt, round caps, one chevron where the lines meet. */}
          <div aria-hidden className="relative hidden md:block">
            <svg
              className="absolute inset-0 h-full w-full stroke-blue-deep"
              viewBox="0 0 100 100"
              preserveAspectRatio="none"
              fill="none"
              strokeWidth={2}
              strokeLinecap="round"
            >
              {AGENTS.map((a, i) => {
                const y = 10 + i * 20;
                return <path key={a.name} d={`M0 ${y} C 55 ${y}, 45 50, 99 50`} vectorEffect="non-scaling-stroke" />;
              })}
            </svg>
            <svg
              className="absolute top-1/2 right-px h-[14px] w-[9px] -translate-y-1/2 overflow-visible stroke-blue-deep"
              viewBox="0 0 9 14"
              fill="none"
              strokeWidth={2}
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M1 1 8 7 1 13" />
            </svg>
          </div>

          <div className="flex justify-center md:hidden" aria-hidden>
            <svg
              viewBox="0 0 16 30"
              className="h-[30px] w-4 overflow-visible stroke-blue-deep"
              fill="none"
              strokeWidth={2}
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M8 1v27" />
              <path d="M2.5 22.5 8 28.5l5.5-6" />
            </svg>
          </div>

          <div className="flex items-center">
            <div
              className="w-full rounded-[12px] border border-hair-2 bg-ink-0 p-6 sm:p-7"
              style={{ boxShadow: "0 1px 2px rgba(10,14,24,0.05), 0 28px 60px -30px rgba(10,14,24,0.35)" }}
            >
              <Image src="/images/logo.png" alt="Traceway" width={249} height={62} className="h-8 w-auto" />
              <ul className="mt-6 grid grid-cols-2 gap-2">
                {SIGNALS.map((s) => (
                  <li
                    key={s.name}
                    className="rounded-[4px] px-3 py-2 font-mono text-[12.5px] text-fg-0"
                    style={{ background: `color-mix(in oklab, ${s.tone} 10%, white)` }}
                  >
                    {s.name}
                  </li>
                ))}
              </ul>
            </div>
          </div>
        </div>

        <div className="mx-auto mt-12 flex max-w-[460px] justify-center">
          <SkillInstallCommand className="w-full" />
        </div>
      </div>
    </section>
  );
}
