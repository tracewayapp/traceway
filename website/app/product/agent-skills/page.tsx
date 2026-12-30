import Link from "next/link";
import type { Metadata } from "next";
import { ArrowRight } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { AuroraBackground } from "@/components/aurora-background";
import { SkillInstallCommand } from "@/components/skill-install-command";
import { AgentDebugTerminal } from "@/components/agent-debug-terminal";
import { TopShade } from "@/components/band-decor";
import { A19 } from "@/components/home-variants/a19-agent-orbit";
import { ReplacesLine } from "@/components/home-variants/kit";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";
import { SKILLS_GITHUB_URL } from "@/lib/links";
import { SkillsDemoVideo } from "@/components/proposals/agent-skills/skills-demo-video";
import { SkillsList } from "@/components/proposals/agent-skills/skills-list";
import { SkillsCli } from "@/components/proposals/agent-skills/skills-cli";
import { SkillsAgents } from "@/components/proposals/agent-skills/skills-agents";
import { CobaltCall } from "@/components/cobalt-call";

export const metadata: Metadata = {
  title: "Agent Skills · Traceway",
  description:
    "Install the Traceway agent skills and your coding agent can instrument your app, query production telemetry through the agent-first traceway CLI, and debug issues end to end.",
};

export default function AgentSkillsPage() {
  return (
    <main className="relative">
      <section
        data-proposal="agent-skills-hero"
        data-code="H10"
        data-title="Split hero with terminal"
        className="hero relative isolate"
      >
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="grid items-center gap-12 pt-6 lg:grid-cols-[minmax(0,10fr)_minmax(0,11fr)] lg:gap-14">
            <div className="min-w-0">
              <h1 style={{ fontSize: "clamp(38px, 4.4vw, 62px)" }}>
                One command teaches your coding agent{" "}
                <em>to instrument your app and debug production.</em>
              </h1>
              <p className="hero-sub text-pretty">
                The Traceway skills wire OpenTelemetry into your repo, then read
                your errors, logs and traces through the traceway CLI.
              </p>
              <div className="mt-8">
                <SkillInstallCommand
                  size="lg"
                  className="w-full max-w-[520px]"
                />
              </div>
              <div className="hero-cta-row">
                <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
                  Get started <ArrowRight className="h-4 w-4" />
                </Link>
                <Link
                  href={SKILLS_GITHUB_URL}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn btn-ghost"
                >
                  View on GitHub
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
            <AgentDebugTerminal className="min-w-0 w-full" />
          </div>
        </div>
      </section>

      <div className="band-light">
        <div
          data-proposal="agent-skills-orbit"
          data-code="A19"
          data-title="Every agent, one install"
          className="relative"
        >
          <TopShade />
          <A19 />
        </div>
        <SkillsDemoVideo />
        <SkillsList />
        <SkillsCli />
        <SkillsAgents />
      </div>

      <section
        data-proposal="agent-skills-faq"
        data-code="SITE"
        data-title="Questions about agent skills"
        className="wrap pt-20 pb-10"
      >
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Questions about agent skills" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "What exactly is an agent skill?",
                  a: "A SKILL.md file: Markdown instructions your agent loads when a task matches. Traceway ships four: one sets up a project, one queries and debugs it, one explains how every part of Traceway works, and one makes changes once an admin allows it. All four live in the open-source tracewayapp/skills repo.",
                },
                {
                  q: "Which agents are supported?",
                  a: (
                    <>
                      <p>
                        Anything that reads SKILL.md: Claude Code, Cursor,
                        Codex, OpenCode, Gemini CLI, Copilot, and more.
                      </p>
                      <p>
                        <code>npx skills add tracewayapp/skills --all</code>{" "}
                        installs the skills for every agent it finds on your
                        machine. Claude Code and Cursor run one as{" "}
                        <code>/traceway</code>, Codex as <code>$traceway</code>{" "}
                        and OpenCode as <code>@traceway</code>.
                      </p>
                    </>
                  ),
                },
                {
                  q: "Can I install them as a Claude Code plugin?",
                  a: (
                    <>
                      <p>
                        Yes. Run{" "}
                        <code>/plugin marketplace add tracewayapp/skills</code>,
                        then <code>/plugin install tw@traceway</code> for the
                        three read-only skills and{" "}
                        <code>/plugin install tw-write@traceway</code> for the
                        write skill.
                      </p>
                    </>
                  ),
                },
                {
                  q: "Can an agent damage my production data?",
                  a: "No. The traceway CLI only reads. The install also adds the traceway-write skill, but it changes nothing on its own: writes need the separate traceway-write CLI or a write token, and an organization admin who turned on Agent Access.",
                },
                {
                  q: "Does this work with self-hosted Traceway?",
                  a: "Yes. traceway login --url works against any instance, and profiles let one machine use several.",
                },
                {
                  q: "Do I need the CLI installed first?",
                  a: "No. The /traceway skill installs and authenticates it before running its first query.",
                },
                {
                  q: "Is there an MCP server too?",
                  a: (
                    <>
                      <p>
                        Yes. Traceway also ships a Model Context Protocol
                        server: remote over OAuth at{" "}
                        <code>https://your-instance/mcp</code>, or local on
                        stdio via <code>traceway mcp</code>. Installed skills
                        drive the CLI; MCP gives the agent live tools, and
                        serves the same skills to clients that load them from
                        it.
                      </p>
                      <p>
                        <Link
                          href="/product/mcp"
                          className="text-blue-bright hover:underline"
                        >
                          See the MCP server →
                        </Link>
                      </p>
                    </>
                  ),
                },
              ]}
            />
          </div>
        </div>
      </section>

      <div
        data-proposal="agent-skills-call"
        data-code="C01"
        data-title="Book a call"
      >
        <CobaltCall
          title="Watch your agent find a real bug."
          description="Bring your repo to a 30-minute call. We install the skills with you and let your agent take the last error your users hit."
          docsHref="https://docs.tracewayapp.com/learn/skills"
        />
      </div>
    </main>
  );
}
