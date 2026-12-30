import Link from "next/link";
import type { Metadata } from "next";
import { ArrowRight } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { TopShade } from "@/components/band-decor";
import { Terminal } from "@/components/terminal";
import { SectionHead } from "@/components/section-head";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { ProductMarquee } from "@/components/product-marquee";
import { Shot, ReplacesLine } from "@/components/home-variants/kit";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";
import { CliInstallTabs } from "@/components/proposals/cli/cli-install-tabs";
import { CliCloudOrYours } from "@/components/proposals/cli/cli-cloud-or-yours";

export const metadata: Metadata = {
  title: "CLI · Traceway",
  description:
    "The traceway CLI brings your production exceptions, logs, endpoints, and metrics to the terminal. One binary, gh-style ergonomics for humans, JSON and stable exit codes for agents.",
};

const DOCS = "https://docs.tracewayapp.com/learn/cli";

const GROUPS: { title: string; cmd: string; line: string }[] = [
  {
    title: "Exceptions",
    cmd: "traceway exceptions list --since 24h --order-by count",
    line: "The issues of the last day, most frequent first.",
  },
  {
    title: "Logs",
    cmd: "traceway logs query --service shop-backend --min-severity 17",
    line: "Everything at ERROR or above from one service.",
  },
  {
    title: "Traces",
    cmd: "traceway traces show <traceId> --recorded-at <time>",
    line: "Every service and project one request touched.",
  },
  {
    title: "Metrics",
    cmd: "traceway metrics query --name system.memory.utilization --group-by server_name",
    line: "Any metric as a series, or one value with --whole-range.",
  },
  {
    title: "On-call",
    cmd: "traceway pages list --status open",
    line: "Open pages, then who is on call with oncall current.",
  },
];

function Cmd({ children }: { children: string }) {
  return <span className="break-all">{children}</span>;
}

export default function CliPage() {
  return (
    <main className="relative">
      <section
        data-proposal="cli-hero"
        data-code="H11"
        data-title="Install tabs hero"
        className="hero relative isolate"
      >
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="grid items-center gap-12 pt-6 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] lg:gap-14">
            <div className="min-w-0">
              <h1 style={{ fontSize: "clamp(38px, 4.4vw, 62px)" }}>
                Ask production a question <em>from any terminal.</em>
              </h1>
              <p className="hero-sub text-pretty">
                The traceway CLI reads your exceptions, logs, traces and
                metrics, with tables for you and JSON for your scripts and
                agents.
              </p>
              <div className="hero-cta-row">
                <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
                  Get started <ArrowRight className="h-4 w-4" />
                </Link>
                <Link href={DOCS} className="btn btn-ghost">
                  Read the CLI docs
                </Link>
              </div>
              <ReplacesLine
                className="mt-6"
                tools={[
                  "Resolve AI",
                  "Traversal",
                  "Cleric",
                  "Datadog Bits AI SRE",
                ]}
              />
            </div>
            <CliInstallTabs className="min-w-0 w-full" />
          </div>
        </div>
      </section>

      <div className="band-light">
        <section
          data-proposal="cli-agent-commands"
          data-code="P12"
          data-title="Agent queries as commands"
          className="relative py-24 md:py-28"
        >
          <TopShade />
          <div className="wrap grid items-center gap-14 md:grid-cols-[9fr_11fr]">
            <div className="min-w-0">
              <h2>
                Every query your agent runs{" "}
                <em>is a command you can run too.</em>
              </h2>
              <p className="muted mt-4 max-w-[440px] text-pretty">
                Output is a table in your terminal and JSON in a pipe, so you
                and your agent read the same thing.
              </p>
              <div className="mt-7 flex flex-wrap gap-3">
                <Link href="/product/agent-skills" className="btn btn-ghost">
                  See the agent skills <ArrowRight className="h-4 w-4" />
                </Link>
                <Link href="/product/mcp" className="btn btn-ghost">
                  See the MCP server
                </Link>
              </div>
            </div>
            <Terminal
              className="min-w-0"
              title="zsh · ~/shop-api"
              lines={[
                {
                  type: "mute",
                  content: "# issues of the last day, most frequent first",
                },
                {
                  type: "cmd",
                  content: (
                    <Cmd>
                      $ traceway exceptions list --since 24h --order-by count
                    </Cmd>
                  ),
                },
                { type: "mute", content: "# endpoints, slowest p95 first" },
                {
                  type: "cmd",
                  content: (
                    <Cmd>
                      $ traceway endpoints list --since 1h --order-by p95
                    </Cmd>
                  ),
                },
                { type: "mute", content: "# errors written inside one trace" },
                {
                  type: "cmd",
                  content: (
                    <Cmd>
                      $ traceway logs query --trace-id
                      4bf92f3577b34da6a3ce929d0e0e4736 --min-severity 17
                    </Cmd>
                  ),
                },
                {
                  type: "mute",
                  content: "# who gets woken up for this project",
                },
                { type: "cmd", content: <Cmd>$ traceway oncall current</Cmd> },
              ]}
              showCursor
            />
          </div>
        </section>

        <section
          data-proposal="cli-command-groups"
          data-code="P10"
          data-title="Screens and their commands"
          className="py-12 md:py-16"
        >
          <div className="wrap">
            <h2
              className="max-w-[24ch]"
              style={{ fontSize: "clamp(26px, 2.6vw, 38px)" }}
            >
              The logs you search in the dashboard{" "}
              <em>come back from one command.</em>
            </h2>
            <p className="muted mt-4 max-w-[560px] text-pretty">
              The same holds for issues, traces, metrics and pages, each a
              command group of its own.
            </p>
            <div className="mt-10 grid gap-10 md:grid-cols-[7fr_3fr] md:gap-12">
              <div className="min-w-0">
                <Shot
                  src="/images/logs-overview.png"
                  alt="The Logs page: volume by level over the last 30 minutes above log lines from shop-backend and shop-worker, each with its level and trace ID"
                  width={2880}
                  height={1888}
                />
              </div>
              <div className="flex min-w-0 flex-col">
                <ul className="space-y-6">
                  {GROUPS.map((g) => (
                    <li key={g.title}>
                      <h3 className="text-[15px] font-semibold leading-snug tracking-normal text-fg-0">
                        {g.title}
                      </h3>
                      <p className="mt-1 break-words font-mono text-[12px] leading-normal text-[color:var(--a2)]">
                        {g.cmd}
                      </p>
                      <p className="mt-1 text-[14px] leading-normal text-fg-2">
                        {g.line}
                      </p>
                    </li>
                  ))}
                </ul>
                <div className="mt-8">
                  <Link
                    href={`${DOCS}#command-reference`}
                    className="btn btn-ghost btn-sm"
                  >
                    Every command
                    <ArrowRight className="h-3.5 w-3.5" />
                  </Link>
                </div>
              </div>
            </div>
          </div>
        </section>

        <section
          data-proposal="cli-read-write"
          data-code="NEW"
          data-title="Read CLI and write CLI"
          className="py-20 md:py-24"
        >
          <div className="wrap">
            <h2 className="max-w-[26ch]">
              The traceway CLI only reads,{" "}
              <em>
                and changes go through a second binary with its own login.
              </em>
            </h2>
            <div className="mt-12 grid gap-10 md:grid-cols-2 md:gap-8">
              <div className="min-w-0">
                <Terminal
                  title="traceway"
                  lines={[
                    {
                      type: "cmd",
                      content: <Cmd>$ traceway pages ack 41</Cmd>,
                    },
                    {
                      type: "mute",
                      content:
                        "'pages ack' changes data, and this traceway CLI is read-only",
                    },
                    {
                      type: "mute",
                      content: "# exit 2, error: write_required",
                    },
                  ]}
                />
                <ul className="feat-bullets mt-6">
                  <li>Every login is read only</li>
                  <li>Writes fail with write_required</li>
                  <li>Safe to hand any agent</li>
                </ul>
              </div>
              <div className="min-w-0">
                <Terminal
                  title="traceway-write"
                  lines={[
                    {
                      type: "cmd",
                      content: (
                        <Cmd>
                          $ traceway-write login --url
                          https://cloud.tracewayapp.com
                        </Cmd>
                      ),
                    },
                    {
                      type: "cmd",
                      content: <Cmd>$ traceway-write pages ack 41 --yes</Cmd>,
                    },
                    {
                      type: "mute",
                      content:
                        "# listed under Settings > Agent Access > Agent activity",
                    },
                  ]}
                />
                <ul className="feat-bullets mt-6">
                  <li>Its own login and config</li>
                  <li>Off until an admin allows writes</li>
                  <li>Every write logged for 90 days</li>
                </ul>
              </div>
            </div>
            <p className="mt-10">
              <Link
                href="https://docs.tracewayapp.com/learn/agent-write-access"
                className="font-mono text-[13px] text-[color:var(--a2)] underline-offset-4 hover:underline"
              >
                How agent write access works
              </Link>
            </p>
          </div>
        </section>

        <CliCloudOrYours />
      </div>

      <section
        data-proposal="cli-marquee"
        data-code="S05"
        data-title="Everything the CLI reads"
        className="py-20 md:py-24"
      >
        <div className="wrap mb-12">
          <h2 className="mx-auto max-w-[26ch] text-center">
            Issues, endpoints, traces, dashboards, monitors, on-call and SLOs{" "}
            <em>all have read commands.</em>
          </h2>
        </div>
        <ProductMarquee />
      </section>

      <section
        data-proposal="cli-faq"
        data-code="NEW"
        data-title="Questions about the CLI"
        className="wrap pt-10 pb-24"
      >
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Questions about the CLI" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "How do I log in on a server without a browser?",
                  a: "Run traceway login --no-browser. The CLI prints a link and a short code; open the link on your laptop or phone, type the code and approve. You stay logged in for up to 90 days of inactivity.",
                },
                {
                  q: "How do I use it in CI?",
                  a: "Create a read-only personal access token (it starts with twp_) under Account > Personal Access Tokens, pipe it to traceway login --token-stdin, and pass --project on each command.",
                },
                {
                  q: "Does it work with a self-hosted instance?",
                  a: "Yes. Put your own URL after traceway login --url. Profiles keep Cloud and your own instances side by side, and --profile picks one for a single command.",
                },
                {
                  q: "What do scripts and agents get back?",
                  a: "JSON whenever the output is not a terminal, --fields to keep only the keys you want, and errors as one JSON object on stderr with a stable identifier and exit codes 0 to 7. No command ever waits for input.",
                },
                {
                  q: "Is it also an MCP server?",
                  a: "Yes. traceway mcp serves the same reads over stdio with your CLI login and selected project, so claude mcp add traceway -- traceway mcp is all Claude Code needs.",
                },
              ]}
            />
          </div>
        </div>
      </section>

      <div data-proposal="cli-call" data-code="C01" data-title="Book a call">
        <CobaltCall
          title="Ask production your first question."
          description="Bring your terminal to a 30-minute call. We install the CLI with you, log it in and run it against your own data."
          docsHref={DOCS}
        />
      </div>
    </main>
  );
}
