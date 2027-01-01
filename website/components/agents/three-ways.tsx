import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { CopyButton } from "@/components/agents/copy-button";
import { claudeCodeCommands } from "@/lib/agent-tools";

// Commands and the "when" lines come from /product/agents (WAYS and its FAQ) and /product/mcp.
const WAYS = [
  {
    name: "MCP server",
    href: "/product/mcp",
    command: claudeCodeCommands().connect,
    after: "# approve read-only access in your browser",
    when: "Connect a remote MCP client without installing the Traceway CLI.",
    cta: "See the MCP server",
  },
  {
    name: "Agent skills",
    href: "/product/agent-skills",
    command: "npx skills add tracewayapp/skills --all",
    after: "# then type /traceway in your agent",
    when: "You want the setup and debugging playbooks on top of the CLI.",
    cta: "See the agent skills",
  },
  {
    name: "CLI",
    href: "/product/cli",
    command: "curl -fsSL https://cli.tracewayapp.com/install.sh | sh",
    after: "# then traceway login",
    when: "Scripts and CI read JSON, and people get tables.",
    cta: "See the CLI",
  },
];

// The three ways an agent connects (MCP, skills, CLI), each card topped by its real one-line setup.
// The card's button stretches over the whole card, so a click anywhere but Copy opens the page.
export function ThreeWays() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap">
        <div className="mx-auto max-w-[780px] text-center">
          <h2>
            Pick MCP, the skills or the CLI, <em>and your agent reads the same telemetry.</em>
          </h2>
          <p className="muted mx-auto mt-4 max-w-[500px] text-pretty">
            All three read the exceptions, logs, traces and metrics you see in the dashboard.
          </p>
        </div>

        <div className="mt-12 grid gap-5 md:grid-cols-3">
          {WAYS.map((w) => (
            <div
              key={w.name}
              className="group relative flex min-w-0 flex-col overflow-hidden rounded-2xl border border-hair-2 bg-ink-0 transition-[border-color,transform] hover:-translate-y-0.5 hover:border-fg-3"
              style={{ boxShadow: "0 1px 2px rgba(10,14,24,0.04), 0 16px 36px -22px rgba(10,14,24,0.22)" }}
            >
              <div className="term flex min-h-[168px] flex-col" style={{ borderRadius: 0, border: 0 }}>
                <div className="term-head">
                  <span className="tdot" style={{ background: "#ff5a5f" }} />
                  <span className="tdot" style={{ background: "#ffd166" }} />
                  <span className="tdot" style={{ background: "#22e0a8" }} />
                  <CopyButton command={w.command} />
                </div>
                <div className="flex-1 px-5 pb-5 pt-3 font-mono text-[12.5px] leading-[1.7]">
                  <div className="grid grid-cols-[1.4ch_minmax(0,1fr)] gap-x-2">
                    <span className="text-a2" aria-hidden>
                      $
                    </span>
                    <span className="text-fg-0 [overflow-wrap:break-word]">{w.command}</span>
                  </div>
                  <div className="mt-1 text-fg-3">{w.after}</div>
                </div>
              </div>
              <div className="flex flex-1 flex-col px-5 pb-6 pt-5 sm:px-6">
                <h3 className="text-[19px] font-semibold tracking-[-0.01em] text-fg-0">{w.name}</h3>
                <p className="mb-5 mt-2 text-[14.5px] leading-relaxed text-fg-1">{w.when}</p>
                <Link
                  href={w.href}
                  className="btn btn-ghost btn-sm mt-auto self-start after:absolute after:inset-0 after:content-[''] group-hover:bg-ink-3"
                >
                  {w.cta}
                  <ArrowRight className="size-3.5 transition group-hover:translate-x-0.5" aria-hidden />
                </Link>
              </div>
            </div>
          ))}
        </div>

        <p className="muted mt-8 text-center text-[14px]">
          Every way in only reads until an admin turns on Agent Access.
        </p>
      </div>
    </section>
  );
}
