import type { Metadata } from "next";
import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { SnowGarland } from "@/components/giving-garland";
import { AgentDebugTerminal } from "@/components/agent-debug-terminal";
import { SkillInstallCommand } from "@/components/skill-install-command";
import { BandOrnaments, TopShade } from "@/components/band-decor";
import { ThreeWays } from "@/components/agents/three-ways";
import { DemoVideo } from "@/components/agents/demo-video";
import { BenchCard } from "@/components/agents/bench-card";
import { SafeWrites } from "@/components/agents/safe-writes";
import { ProductMarquee } from "@/components/product-marquee";
import { AiCanSeeCard } from "@/components/ai-can-see-card";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "Traceway for AI Agents · MCP, Skills and CLI";
const DESCRIPTION =
  "Give Claude Code, Cursor, Codex or any MCP client your production exceptions, logs, traces and metrics. Connect over MCP, install the Traceway agent skills, or use the CLI. Writes are opt-in and logged.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/agents" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/agents", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

export default function AgentsPage() {
  return (
    <main className="relative">
      <section className="hero relative isolate">
        <AuroraBackground variant="hero" />
        <SnowGarland className="holiday absolute inset-x-0 top-0 h-[72px]" />
        <div className="wrap relative z-10">
          <div className="grid items-center gap-12 pt-6 lg:grid-cols-[minmax(0,10fr)_minmax(0,11fr)] lg:gap-14">
            <div className="min-w-0">
              <h1 style={{ fontSize: "clamp(38px, 4.4vw, 62px)" }}>
                Your coding agent <em>can debug production now.</em>
              </h1>
              <p className="hero-sub text-pretty">
                Traceway&apos;s skills, CLI and MCP server hand Claude Code, Codex or Cursor your errors, traces and
                logs.
              </p>
              <div className="mt-8">
                <SkillInstallCommand size="lg" className="w-full max-w-[520px]" />
              </div>
              <div className="hero-cta-row">
                <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
                  Start for free <ArrowRight className="h-4 w-4" />
                </Link>
                <Link href="/benchmarks" className="btn btn-ghost">
                  See the benchmark
                </Link>
              </div>
              <p className="mt-6 font-mono text-[13px] text-fg-3">
                Replaces Resolve AI · Traversal · Cleric · Datadog Bits AI SRE
              </p>
              <AiCanSeeCard className="mt-8" />
            </div>
            <AgentDebugTerminal className="min-w-0 w-full" />
          </div>
        </div>
      </section>

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <BandOrnaments />
          <ThreeWays />
        </div>
        <DemoVideo />
        <BenchCard />
        <SafeWrites />
      </div>

      <section className="py-20 md:py-24" aria-label="Product screens">
        <ProductMarquee />
      </section>

      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" title="Questions about Traceway for agents" />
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
                  q: "How do I connect over MCP from a remote machine or my phone?",
                  a: "Run claude mcp add, then claude mcp login traceway --no-browser. Open the printed link on any device, check that the page shows your account and the organizations you expect, approve, and paste the redirect URL it shows back into Claude Code. It works the same over SSH and in containers.",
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
