import type { Metadata } from "next";
import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { RelatedReading } from "@/components/related-reading";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { AgentDebugTerminal } from "@/components/agent-debug-terminal";
import { ConnectAgentPanel } from "@/components/agents/connect-agent";
import { TopShade } from "@/components/band-decor";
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
  "Give Claude Code, Cursor, Codex or another compatible MCP client your production exceptions, logs, traces and metrics. Connect over MCP, install the Traceway agent skills, or use the CLI. Writes are opt-in and logged.";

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
      <section className="hero relative isolate max-sm:pt-8">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="max-w-[860px] sm:pt-6">
            <h1 style={{ fontSize: "clamp(38px, 4.4vw, 62px)" }}>
              Your coding agent <em>can debug production now.</em>
            </h1>
            <p className="hero-sub text-pretty max-sm:text-[17px]">
              Give Claude Code, Codex or Cursor access to your errors, traces and logs in Traceway.
            </p>
            <div className="hero-cta-row">
              <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
                Get started <ArrowRight className="h-4 w-4" />
              </Link>
              <Link href="/benchmarks" className="btn btn-ghost">
                See the benchmark
              </Link>
            </div>
          </div>
          <div className="mt-12 grid gap-6 lg:grid-cols-2">
            <div className="min-w-0 rounded-xl border border-hair-2 bg-ink-1/80 p-4 backdrop-blur sm:p-5">
              <ConnectAgentPanel />
            </div>
            {/* The video card hangs over the terminal's bottom edge, so the terminal keeps room under its last line. */}
            <div className="relative min-w-0">
              <AgentDebugTerminal className="w-full lg:h-full [&_.term-body]:pb-12 lg:[&_.term-body]:pb-16" />
              <AiCanSeeCard className="relative z-10 mx-4 -mt-6 w-auto max-w-none sm:mx-8 lg:absolute lg:inset-x-8 lg:bottom-0 lg:mx-0 lg:mt-0 lg:translate-y-[40%]" />
            </div>
          </div>
        </div>
      </section>

      <div className="band-light">
        <div className="relative">
          <TopShade />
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
              structuredData
              items={[
                {
                  q: "Should I use MCP, the skills or the CLI?",
                  a: "Use MCP when your client speaks it and you want nothing installed. The skills add setup and debugging playbooks on top of the CLI. The CLI alone suits scripts and CI.",
                },
                {
                  q: "Which agents work with it?",
                  a: "Claude Code, Cursor, Codex, VS Code and OpenCode can connect directly. Other remote clients need Streamable HTTP and OAuth with client registration or a registered client ID. You can also use a client that reads SKILL.md files with the CLI.",
                },
                {
                  q: "Can an agent change anything by default?",
                  a: "No. Agent credentials are read-only unless an organization admin turns on Agent Access and the agent signs in with a write credential. Every accepted or refused write is in the activity log.",
                },
                {
                  q: "How do I connect over MCP from a remote machine or my phone?",
                  a: "Once the server is configured in Claude Code, run claude mcp login traceway --no-browser in the remote terminal. Open the printed link on any device, check the account and organizations, approve, and paste the redirect URL back into Claude Code.",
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

      <RelatedReading
        slugs={[
          "auto-fix-loop",
          "mcp-server",
          "traceway-2-0",
        ]}
      />
    </main>
  );
}
