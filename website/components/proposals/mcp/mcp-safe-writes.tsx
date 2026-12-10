import Link from "next/link";
import Image from "next/image";
import { ArrowRight, Check } from "lucide-react";

// A05 (components/agents/safe-writes.tsx) with the MCP write server named.
// Facts: AGENTS.md "/mcp/write" row and docs/pages/learn/mcp.mdx "The write server".
const FACTS = [
  "/mcp never lists a write tool",
  "Only an admin turns writes on",
  "Write tokens expire within 90 days",
  "Refused writes are logged too",
];

function AgentAccessCard() {
  return (
    <div
      className="w-full max-w-[340px] rounded-2xl border border-hair-2 bg-ink-0 p-5"
      style={{
        boxShadow:
          "0 1px 2px rgba(10,14,24,0.05), 0 24px 50px -24px rgba(10,14,24,0.35)",
      }}
      role="img"
      aria-label="The Agent Access setting with Allow agent writes switched on"
    >
      <p className="text-[15px] font-semibold text-fg-0">Agent Access</p>
      <div className="mt-4 flex items-center justify-between gap-4 rounded-xl bg-ink-1 px-4 py-3">
        <span className="text-[14px] font-medium text-fg-0">
          Allow agent writes
        </span>
        <span
          aria-hidden
          className="relative inline-flex h-6 w-11 shrink-0 items-center rounded-full"
          style={{ background: "#1f4fe0" }}
        >
          <span
            className="absolute right-0.5 size-5 rounded-full bg-white"
            style={{ boxShadow: "0 1px 3px rgba(0,0,0,0.3)" }}
          />
        </span>
      </div>
      <p className="mt-3 font-mono text-[11.5px] text-fg-3">
        Settings · organization admins
      </p>
    </div>
  );
}

export function McpSafeWrites() {
  return (
    <section
      data-proposal="mcp-safe-writes"
      data-code="A05"
      data-title="Writes on a second server"
      className="py-20 md:py-24"
    >
      <div className="wrap">
        <div className="grid items-end gap-8 md:grid-cols-[minmax(0,1fr)_auto] md:gap-12">
          <div className="min-w-0">
            <h2 className="max-w-[22ch]">
              Agents that should act connect to /mcp/write,{" "}
              <em>which an admin has to turn on.</em>
            </h2>
            <p className="mt-4 font-mono text-[13px] text-fg-2 [overflow-wrap:anywhere]">
              https://cloud.tracewayapp.com/mcp/write
            </p>
            <ul className="mt-6 flex flex-wrap gap-x-5 gap-y-2">
              {FACTS.map((f) => (
                <li
                  key={f}
                  className="flex items-center gap-2 text-[14px] text-fg-1"
                >
                  <Check
                    className="size-4 shrink-0 text-ok"
                    strokeWidth={2.5}
                    aria-hidden
                  />
                  {f}
                </li>
              ))}
            </ul>
          </div>
          <AgentAccessCard />
        </div>

        <div className="mt-10">
          <div
            className="overflow-hidden rounded-[12px] bg-white"
            style={{
              border: "1px solid var(--hair)",
              boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
            }}
          >
            <Image
              src="/images/agents/agents-activity-log.webp"
              alt="Agent activity log: who wrote, with which credential, in which project, the route and the result, including writes refused with 403"
              width={1600}
              height={681}
              className="block h-auto w-full"
            />
          </div>
        </div>

        <Link
          href="https://docs.tracewayapp.com/learn/agent-write-access"
          className="mt-6 inline-flex items-center gap-2 font-mono text-[13px] text-a2 hover:underline"
        >
          How write access works
          <ArrowRight className="size-4" />
        </Link>
      </div>
    </section>
  );
}
