import Link from "next/link";
import { ArrowRight } from "lucide-react";

import {
  ClientIcon,
  MCP_CLIENTS,
} from "@/components/proposals/mcp/client-icons";

// L12 (v24-s03): a logo grid with a cobalt text tile set into it. The clients are the ones the docs
// name; the last tile is the personal access token path for CI and clients without OAuth.
export function McpClients() {
  return (
    <section
      data-proposal="mcp-clients"
      data-code="L12"
      data-title="Every MCP client"
      className="pb-20 pt-12 md:pb-24"
    >
      <div className="wrap">
        <h2 className="mx-auto max-w-[22ch] text-center">
          Traceway connects to <em>the agent you already use.</em>
        </h2>
        <div className="mx-auto mt-12 grid max-w-[1000px] grid-flow-row-dense grid-cols-2 gap-2.5 md:grid-cols-5 md:gap-3">
          <div
            className="col-span-2 flex flex-col justify-between rounded-[18px] p-5 md:col-start-2 md:row-span-2 md:row-start-1 md:p-7"
            style={{ background: "var(--cobalt)", color: "#ffffff" }}
          >
            <p
              className="font-semibold"
              style={{
                color: "#ffffff",
                fontSize: "clamp(19px, 2vw, 27px)",
                lineHeight: 1.15,
                letterSpacing: "-0.025em",
              }}
            >
              Any client that speaks MCP connects, over streamable HTTP with a
              browser login or over stdio with the CLI.
            </p>
            <div className="mt-6">
              <Link
                href="https://docs.tracewayapp.com/learn/ai-agents"
                className="btn btn-sm cobalt-btn"
                style={{ fontSize: 13, padding: "8px 14px" }}
              >
                Connect your client
                <ArrowRight className="h-3.5 w-3.5" />
              </Link>
            </div>
          </div>

          {MCP_CLIENTS.map((c) => (
            <div
              key={c.name}
              className="flex aspect-[4/3] flex-col items-center justify-center gap-3 rounded-[14px] md:aspect-square"
              style={{
                background: "var(--ink-1)",
                border: "1px solid var(--hair)",
              }}
            >
              {c.icon ? (
                <ClientIcon icon={c.icon} className="size-9 md:size-10" />
              ) : (
                <span className="font-mono text-[15px] font-semibold text-fg-0">
                  {"{ mcp }"}
                </span>
              )}
              <span className="text-center text-[13px] text-fg-2">
                {c.name}
              </span>
            </div>
          ))}

          <div
            className="flex aspect-[4/3] flex-col items-center justify-center gap-3 rounded-[14px] px-3 md:aspect-square"
            style={{
              background: "var(--ink-1)",
              border: "1px solid var(--hair)",
            }}
          >
            <span className="font-mono text-[13px] font-medium text-fg-0">
              Bearer twp_…
            </span>
            <span className="text-center text-[13px] text-fg-2">
              CI and clients without OAuth
            </span>
          </div>
        </div>
      </div>
    </section>
  );
}
