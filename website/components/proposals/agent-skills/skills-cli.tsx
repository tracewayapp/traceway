import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { Terminal } from "@/components/terminal";

// P12 (V13 CLI section): the commands the /traceway skill runs, as a person would type them.
export function SkillsCli() {
  return (
    <section
      data-proposal="agent-skills-cli"
      data-code="P12"
      data-title="The CLI the skills drive"
      className="py-20 md:py-24"
    >
      <div className="wrap">
        <div className="grid items-center gap-14 md:grid-cols-[9fr_11fr]">
          <div className="min-w-0">
            <h2>
              Every query your agent runs <em>is a command you can run too.</em>
            </h2>
            <p className="muted mt-4 max-w-[440px] text-pretty">
              The /traceway skill runs the read-only traceway CLI, so you can
              rerun any step it took in your own terminal.
            </p>
            <div className="mt-7 flex flex-wrap gap-3">
              <Link href="/product/cli" className="btn btn-ghost">
                See the CLI <ArrowRight className="h-4 w-4" />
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
              { type: "mute", content: "# issues of the last day" },
              {
                type: "cmd",
                content: "$ traceway exceptions list --since 24h",
              },
              {
                type: "mute",
                content: "# endpoints, worst Impact Score first",
              },
              { type: "cmd", content: "$ traceway endpoints list" },
              { type: "mute", content: "# errors written inside one trace" },
              {
                type: "cmd",
                content:
                  "$ traceway logs query --trace-id 9f2c41d8 --min-severity 17",
              },
              { type: "mute", content: "# acknowledge the page that woke you" },
              { type: "cmd", content: "$ traceway-write pages ack 41" },
            ]}
            showCursor
          />
        </div>
      </div>
    </section>
  );
}
