import Link from "next/link";
import type { Metadata } from "next";
import { ArrowRight } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { AuroraBackground } from "@/components/aurora-background";
import { CopyCommand } from "@/components/copy-command";
import { TopShade } from "@/components/band-decor";
import { ReplacesLine } from "@/components/home-variants/kit";
import { claudeCodeCommands } from "@/lib/agent-tools";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";
import { McpHeroTerminal } from "@/components/proposals/mcp/mcp-hero-terminal";
import { McpDiagram } from "@/components/proposals/mcp/mcp-diagram";
import { McpTools } from "@/components/proposals/mcp/mcp-tools";
import { RemoteLogin } from "@/components/proposals/mcp/remote-login";
import { McpSafeWrites } from "@/components/proposals/mcp/mcp-safe-writes";
import { McpClients } from "@/components/proposals/mcp/mcp-clients";
import { McpCloud } from "@/components/proposals/mcp/mcp-cloud";

export const metadata: Metadata = {
  title: "MCP Server · Traceway",
  description:
    "Traceway speaks the Model Context Protocol. Point Claude Code, Claude Desktop, Cursor, or another compatible MCP client at your instance and it investigates your production exceptions, logs, latency, and metrics, with OAuth login built in.",
};

const MCP_DOCS = "https://docs.tracewayapp.com/learn/mcp";

export default function McpPage() {
  return (
    <main className="relative">
      <section
        data-proposal="mcp-hero"
        data-code="H10"
        data-title="Agent terminal hero"
        className="hero relative isolate"
      >
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="grid items-center gap-12 pt-6 lg:grid-cols-[minmax(0,10fr)_minmax(0,11fr)] lg:gap-14">
            <div className="min-w-0">
              <h1 style={{ fontSize: "clamp(38px, 4.4vw, 62px)" }}>
                Point your MCP client at Traceway{" "}
                <em>and it reads production.</em>
              </h1>
              <p className="hero-sub text-pretty">
                Claude Code, Cursor or Codex logs in through your browser and
                queries your exceptions, logs, traces and metrics directly.
              </p>
              <div className="mt-8">
                <p className="mb-2 text-sm text-fg-1">
                  New Claude Code setup · All folders · Read only
                </p>
                <CopyCommand
                  wrap
                  className="w-full max-w-[560px] max-sm:gap-2 max-sm:pl-2"
                  command={claudeCodeCommands().connect}
                />
                <Link
                  href="https://docs.tracewayapp.com/learn/ai-agents#reconnect-an-agent"
                  className="mt-2 inline-flex text-sm text-a2 hover:underline"
                >
                  Already added Traceway? Sign in again
                </Link>
              </div>
              <div className="hero-cta-row">
                <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
                  Get started <ArrowRight className="h-4 w-4" />
                </Link>
                <Link href={MCP_DOCS} className="btn btn-ghost">
                  Read the MCP docs
                </Link>
              </div>
              <ReplacesLine
                tools={[
                  "Resolve AI",
                  "Traversal",
                  "Cleric",
                  "Datadog Bits AI SRE",
                ]}
                className="mt-6"
              />
            </div>
            <McpHeroTerminal className="min-w-0 w-full" />
          </div>
        </div>
      </section>

      <McpDiagram />

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <McpTools />
        </div>
        <RemoteLogin />
        <McpSafeWrites />
        <McpClients />
        <McpCloud />
      </div>

      <section
        data-proposal="mcp-faq"
        data-code="SITE"
        data-title="Questions about MCP"
        className="wrap pt-20 pb-10"
      >
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" title="Questions about the MCP server" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "What is the difference between MCP and the agent skills?",
                  a: (
                    <>
                      <p>
                        The MCP server gives an agent live tools and a login to
                        your instance, and hands the skills to clients that load
                        them over MCP. Installed as files, the same skills are
                        Markdown playbooks that drive the <code>traceway</code>{" "}
                        CLI. Both come from the same sources, so pick whichever
                        your client supports.
                      </p>
                      <p>
                        <Link
                          href="/product/agent-skills"
                          className="text-blue-bright hover:underline"
                        >
                          See Agent Skills →
                        </Link>
                      </p>
                    </>
                  ),
                },
                {
                  q: "Do I have to paste an API token?",
                  a: "No. The client can register itself and open the approval page in your browser. To approve on a different device with Claude Code, claude mcp login traceway --no-browser prints the link and takes the redirect URL back. CI jobs and clients without OAuth can send a personal access token in the Authorization header instead.",
                },
                {
                  q: "Can I run the server locally instead?",
                  a: "Yes. The traceway CLI serves the same tools over stdio with traceway mcp. It uses the CLI's login and its current project, so claude mcp add traceway -- traceway mcp is all Claude Code needs.",
                },
                {
                  q: "Can an agent change my production data?",
                  a: "Not through /mcp, which only reads. The separate /mcp/write server can archive issues, acknowledge and resolve pages, snooze alert rules, run monitors and write post-mortems, and it can set up alerting, SLOs, on-call and dashboards. It needs a write token, an organization admin has to turn on Agent Access, and every write is recorded. Organization settings and members stay in the dashboard.",
                },
                {
                  q: "Does it work with self-hosted Traceway?",
                  a: "Yes. Every backend serves /mcp and /mcp/write. If your reverse proxy rewrites the Host header, set APP_BASE_URL to your public address so the login links point at it.",
                },
                {
                  q: "Which clients are supported?",
                  a: "Claude Code, Claude Desktop, Cursor, Codex, VS Code and OpenCode support remote MCP. Browser sign-in needs Streamable HTTP and OAuth with dynamic client registration or a registered client ID. Clients that support stdio can run traceway mcp locally.",
                },
              ]}
            />
          </div>
        </div>
      </section>

      <RelatedReading slugs={["mcp-server", "auto-fix-loop", "traceway-2-0"]} />

      <div data-proposal="mcp-call" data-code="C01" data-title="Book a call">
        <CobaltCall
          title="Watch your agent read production."
          description="Bring your MCP client to a 30-minute call. We connect it to Traceway with you and let it take the last error your users hit."
          docsHref={MCP_DOCS}
        />
      </div>
    </main>
  );
}
