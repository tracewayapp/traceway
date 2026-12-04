import type { Metadata } from "next";
import Link from "next/link";
import Image from "next/image";
import { ArrowRight } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { FinalCTA } from "@/components/final-cta";
import { AuroraBackground } from "@/components/aurora-background";
import { AgentDebugTerminal } from "@/components/agent-debug-terminal";
import { CopyCommand } from "@/components/copy-command";
import { VideoPlayer } from "@/components/video-player";

export const metadata: Metadata = {
  title: "Traceway for AI Agents · MCP, Skills and CLI",
  description:
    "Give Claude Code, Cursor, Codex or any MCP client your production exceptions, logs, traces and metrics. Connect over MCP, install the Traceway agent skills, or use the CLI. Writes are opt-in and logged.",
};

const agentDocs = "https://docs.tracewayapp.com/learn/ai-agents";

const WAYS = [
  {
    name: "MCP server",
    line: "Any MCP client logs in over OAuth and queries your instance.",
    command: "claude mcp add --transport http traceway https://cloud.tracewayapp.com/mcp",
    href: "/product/mcp",
  },
  {
    name: "Agent skills",
    line: "Your agent sets up Traceway and debugs with it.",
    command: "npx skills add tracewayapp/skills --all",
    href: "/product/agent-skills",
  },
  {
    name: "CLI",
    line: "JSON for agents and scripts, tables for people.",
    command: "curl -fsSL https://cli.tracewayapp.com/install.sh | sh",
    href: "/product/cli",
  },
];

export default function AgentsPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1 className="max-w-4xl">
            Your coding agent queries production <em>from the terminal it already codes in.</em>
          </h1>
          <p className="hero-sub">
            Connect it over MCP, install the skills or hand it the CLI. All three read the same exceptions, logs, traces
            and metrics you see in the dashboard.
          </p>
          <div className="hero-cta-row">
            <Link href={agentDocs} className="btn btn-accent">
              Get Started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
              Try Traceway Cloud
            </Link>
          </div>
          <p className="mt-6 font-mono text-[12px] text-fg-3">
            Replaces Resolve AI · Traversal · Cleric · Datadog Bits AI SRE
          </p>
        </div>
      </section>

      <section className="wrap pb-16 sm:pb-20" aria-label="Pick how your agent connects">
        <div className="grid gap-px overflow-hidden rounded-[14px] md:grid-cols-3" style={{ background: "var(--hair-2)", border: "1px solid var(--hair-2)" }}>
          {WAYS.map((w) => (
            <div key={w.name} className="flex min-w-0 flex-col gap-4 p-6" style={{ background: "var(--ink-1)" }}>
              <div>
                <Link href={w.href} className="text-[18px] font-semibold text-fg-0 hover:underline">
                  {w.name} →
                </Link>
                <p className="mt-1 text-[14px] text-fg-2">{w.line}</p>
              </div>
              <CopyCommand command={w.command} className="mt-auto w-full" />
            </div>
          ))}
        </div>
      </section>

      <div className="band-light">
        <section className="wrap py-20">
          <SectionHead
            eyebrow="Watch it"
            title={
              <>
                An agent sets up Traceway <em>and walks a bug to its root cause.</em>
              </>
            }
          />
          <div className="mx-auto max-w-4xl">
            <VideoPlayer src="/videos/agent-skills-demo.mp4" poster="/videos/agent-skills-demo.jpg" />
          </div>
        </section>

        <section className="wrap">
          <div className="feature-row">
            <div className="feat-copy">
              <h2>
                Paste the bug report as written <em>and get back the line that broke.</em>
              </h2>
              <p>
                The agent pulls the grouped exception, the logs around it and the endpoint stats, then opens the failing
                code.
              </p>
              <ul className="feat-bullets">
                <li>Stack traces with source lines</li>
                <li>Logs matched by trace ID</li>
                <li>First seen points at the deploy</li>
              </ul>
            </div>
            <AgentDebugTerminal />
          </div>
        </section>

        <section id="writes" className="wrap pt-20 pb-20 scroll-mt-24">
          <SectionHead
            eyebrow="Write access"
            title={
              <>
                Writes stay off until an admin turns them on, <em>and every one is logged.</em>
              </>
            }
            description="With Agent Access on, an agent can archive issues, snooze alerts, edit SLOs and write post-mortems."
          />
          <div className="max-w-5xl mx-auto">
            <div
              className="rounded-[12px] overflow-hidden bg-white"
              style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)" }}
            >
              <Image
                src="/images/agents-activity-log.png"
                alt="Agent activity log: who wrote, with which credential, in which project, the route and the result, including writes refused with 403"
                width={2284}
                height={972}
                className="w-full h-auto block"
              />
            </div>
            <div className="mt-6 flex flex-wrap gap-x-8 gap-y-3 text-[15px]">
              <Link href="https://docs.tracewayapp.com/learn/agent-write-access" className="text-[color:var(--a2)] hover:underline">
                How write access works →
              </Link>
              <span className="text-fg-2">Write tokens expire within 90 days.</span>
            </div>
          </div>
        </section>

        <section className="wrap border-t border-hair py-16" aria-label="AI SRE Bench">
          <div className="grid items-start gap-8 md:grid-cols-2 md:gap-16">
            <h2>
              We test the models <em>on real production incidents.</em>
            </h2>
            <div>
              <p className="leading-relaxed text-fg-2">
                AI SRE Bench runs each model through the same outages with the same tools and grades the answer by code.
              </p>
              <Link
                href="/benchmarks"
                className="mt-6 inline-flex items-center gap-2 text-sm font-medium text-a2 underline-offset-4 hover:underline"
              >
                See the rankings <ArrowRight className="h-4 w-4" />
              </Link>
            </div>
          </div>
        </section>
      </div>

      <FinalCTA
        title="Start today."
        description="Connect your agent to Traceway and let it take the next bug."
        primary={{ label: "Read the agent docs", href: agentDocs }}
        secondary={{ label: "Try Traceway Cloud", href: "https://cloud.tracewayapp.com/register" }}
      />

      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" eyebrow="FAQ" title="Questions about Traceway for agents" />
          <div className="mt-4">
            <FaqList
              items={[
                {
                  q: "Should I use MCP, the skills or the CLI?",
                  a: "Use MCP when your client speaks it and you want nothing installed. The skills add setup and debugging playbooks on top of the CLI. The CLI alone suits scripts and CI.",
                },
                {
                  q: "Which agents work with it?",
                  a: "Claude Code, Cursor, Codex, Copilot and any client that speaks MCP or reads SKILL.md files.",
                },
                {
                  q: "Can an agent change anything by default?",
                  a: "No. Agent credentials are read-only unless an organization admin turns on Agent Access and the agent signs in with a write credential. Every accepted or refused write is in the activity log.",
                },
                {
                  q: "Does it work on a self-hosted instance?",
                  a: "Yes. Point the MCP client or the CLI at your own Traceway URL instead of cloud.tracewayapp.com.",
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
