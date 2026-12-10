import Link from "next/link";
import Image from "next/image";

import {
  ClientIcon,
  MCP_CLIENTS,
} from "@/components/proposals/mcp/client-icons";

// D01 (v15-otel-diagram) turned around: what Traceway holds on the left, the /mcp server in the
// middle, the MCP clients on the right. Every tool name is registered in cli/pkg/mcpserver.
const SIGNALS = [
  { name: "Issues", tool: "list_exceptions", href: "/product/stack-traces" },
  { name: "Logs", tool: "query_logs", href: "/product/logs" },
  { name: "Traces", tool: "get_trace", href: "/product/traces" },
  { name: "Endpoints", tool: "list_endpoints", href: "/product/observability" },
  { name: "Metrics", tool: "query_metrics", href: "/product/metrics" },
  { name: "Sessions", tool: "get_session", href: "/product/session-replay" },
  { name: "Monitors", tool: "list_checks", href: "/product/monitors" },
  { name: "On-call", tool: "get_oncall_now", href: "/product/on-call" },
  { name: "SLOs", tool: "list_slos", href: "/product/slos" },
];

const H = 432;
const MID_W = 260;
const NODE = 112;
const NODE_X = (MID_W - NODE) / 2;
const CY = H / 2;
const GREY = "var(--fg-3)";

const label = "font-mono text-[11px] uppercase tracking-[0.14em] text-fg-3";

function McpNode({ size }: { size: number }) {
  return (
    <span
      className="grid place-items-center rounded-2xl"
      style={{
        width: size,
        height: size,
        background: "var(--ink-1)",
        border: "1px solid var(--hair-2)",
        boxShadow: "0 24px 64px rgba(0, 0, 0, 0.5)",
      }}
    >
      <Image
        src="/favicon.svg"
        alt="Traceway"
        width={64}
        height={64}
        className="h-auto w-[56%] rounded-xl"
      />
    </span>
  );
}

function ClientTile({
  icon,
  size = 40,
}: {
  icon?: "claude" | "codex" | "cursor";
  size?: number;
}) {
  return (
    <span
      className="grid shrink-0 place-items-center rounded-lg"
      style={{
        width: size,
        height: size,
        background: "var(--ink-2)",
        border: "1px solid var(--hair-2)",
      }}
    >
      {icon ? (
        <ClientIcon icon={icon} className="size-[20px]" />
      ) : (
        <span className="font-mono text-[11px] font-semibold text-fg-1">
          MCP
        </span>
      )}
    </span>
  );
}

export function McpDiagram() {
  return (
    <section
      data-proposal="mcp-reach"
      data-code="D01"
      data-title="Everything one call away"
      className="pb-24 pt-8"
    >
      <div className="wrap">
        <h2 className="mx-auto max-w-[22ch] text-center">
          Everything your apps send to Traceway <em>is one tool call away.</em>
        </h2>

        <div className="mx-auto mt-14 max-w-[1040px]">
          {/* Desktop */}
          <div className="hidden lg:block">
            <div className="grid grid-cols-[minmax(0,1fr)_260px_minmax(0,1fr)] pb-6">
              <span className={`${label} text-right`}>Traceway</span>
              <span className={`${label} text-center`}>/mcp · OAuth</span>
              <span className={label}>Your agent</span>
            </div>
            <div
              className="grid grid-cols-[minmax(0,1fr)_260px_minmax(0,1fr)]"
              style={{ height: H }}
            >
              <ul
                className="grid"
                style={{ gridTemplateRows: `repeat(${SIGNALS.length}, 1fr)` }}
              >
                {SIGNALS.map((s) => (
                  <li key={s.name} className="flex items-center justify-end">
                    <Link
                      href={s.href}
                      className="group flex min-w-0 items-baseline gap-3 pr-3"
                    >
                      <span className="truncate font-mono text-[12.5px] text-fg-3">
                        {s.tool}
                      </span>
                      <span className="text-[15px] font-medium text-fg-0 group-hover:underline">
                        {s.name}
                      </span>
                    </Link>
                  </li>
                ))}
              </ul>

              <div className="relative">
                <svg
                  aria-hidden
                  className="absolute inset-0"
                  width={MID_W}
                  height={H}
                  viewBox={`0 0 ${MID_W} ${H}`}
                  fill="none"
                >
                  {SIGNALS.map((s, i) => {
                    const y = ((i + 0.5) * H) / SIGNALS.length;
                    return (
                      <path
                        key={s.name}
                        d={`M0 ${y} C ${NODE_X * 0.7} ${y}, ${NODE_X * 0.45} ${CY}, ${NODE_X} ${CY}`}
                        stroke={GREY}
                        strokeOpacity={0.7}
                        strokeWidth={1}
                      />
                    );
                  })}
                  {MCP_CLIENTS.map((c, i) => {
                    const y = ((i + 0.5) * H) / MCP_CLIENTS.length;
                    const x0 = NODE_X + NODE;
                    return (
                      <path
                        key={c.name}
                        d={`M${x0} ${CY} C ${x0 + (MID_W - x0) * 0.55} ${CY}, ${x0 + (MID_W - x0) * 0.3} ${y}, ${MID_W} ${y}`}
                        stroke="var(--cobalt)"
                        strokeWidth={1.5}
                      />
                    );
                  })}
                </svg>
                <span
                  className="absolute"
                  style={{ left: NODE_X, top: CY - NODE / 2 }}
                >
                  <McpNode size={NODE} />
                </span>
                <span
                  className={`${label} absolute inset-x-0 text-center`}
                  style={{ top: CY + NODE / 2 + 14 }}
                >
                  MCP server
                </span>
              </div>

              <ul
                className="grid"
                style={{
                  gridTemplateRows: `repeat(${MCP_CLIENTS.length}, 1fr)`,
                }}
              >
                {MCP_CLIENTS.map((c) => (
                  <li key={c.name} className="flex items-center gap-3">
                    <ClientTile icon={c.icon} />
                    <span className="text-[15px] text-fg-1">{c.name}</span>
                  </li>
                ))}
              </ul>
            </div>
          </div>

          {/* Phones and tablets */}
          <div className="flex flex-col items-center lg:hidden">
            <span className={label}>Traceway</span>
            <ul className="mt-5 grid w-full max-w-[520px] grid-cols-2 gap-x-6 gap-y-4 sm:grid-cols-3">
              {SIGNALS.map((s) => (
                <li key={s.name} className="min-w-0 border-t border-hair pt-3">
                  <Link href={s.href} className="block">
                    <span className="block text-[15px] font-medium text-fg-0">
                      {s.name}
                    </span>
                    <span className="block truncate font-mono text-[12px] text-fg-3">
                      {s.tool}
                    </span>
                  </Link>
                </li>
              ))}
            </ul>
            <span
              aria-hidden
              className="mt-5 h-10 w-px"
              style={{ background: GREY, opacity: 0.7 }}
            />
            <McpNode size={88} />
            <span className={`${label} mt-3`}>MCP server · /mcp · OAuth</span>
            <span
              aria-hidden
              className="mt-3 h-12 w-[2px]"
              style={{ background: "var(--cobalt)" }}
            />
            <span className={`${label} mt-3`}>Your agent</span>
            <ul className="mt-5 flex w-full max-w-[460px] flex-wrap justify-center gap-x-5 gap-y-4">
              {MCP_CLIENTS.map((c) => (
                <li key={c.name} className="flex items-center gap-2">
                  <ClientTile icon={c.icon} size={36} />
                  <span className="text-[13px] text-fg-2">{c.name}</span>
                </li>
              ))}
            </ul>
          </div>

          <p className="mt-10 text-center font-mono text-[12px] text-fg-3">
            The traceway CLI serves the same tools on your machine with traceway
            mcp.
          </p>
        </div>
      </div>
    </section>
  );
}
