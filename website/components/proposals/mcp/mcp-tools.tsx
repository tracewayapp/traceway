import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { Shot } from "@/components/home-variants/kit";

// P10 (v22-s03): the issue the agent reads on the left, the tool groups beside it.
// 45 = the read surface asserted in cli/pkg/mcpserver/server_test.go (TestListTools_surfaceAndAnnotations).
const GROUPS = [
  {
    title: "Issues",
    tools: ["list_exceptions", "get_exception", "get_exception_occurrence"],
  },
  {
    title: "Requests and traces",
    tools: ["list_endpoints", "get_endpoint_request", "get_trace"],
  },
  {
    title: "Logs and metrics",
    tools: ["query_logs", "query_metrics", "discover_metrics"],
  },
  {
    title: "Sessions, tasks and AI calls",
    tools: ["get_session", "get_task", "get_ai_trace"],
  },
  {
    title: "On-call, monitors and SLOs",
    tools: ["get_oncall_now", "list_checks", "list_slos"],
  },
];

export function McpTools() {
  return (
    <section
      data-proposal="mcp-tools"
      data-code="P10"
      data-title="Tools beside the issue"
      className="pb-12 pt-20 md:pt-28"
    >
      <div className="wrap">
        <h2
          className="max-w-[24ch]"
          style={{ fontSize: "clamp(26px, 2.6vw, 38px)" }}
        >
          Your agent reads the issue you are looking at{" "}
          <em>through 45 read tools.</em>
        </h2>
        <p className="muted mt-4 max-w-[560px] text-pretty">
          Each tool wraps one API call and returns structured results the agent
          can check.
        </p>
        <div className="mt-10 grid gap-10 md:grid-cols-[7fr_3fr] md:gap-12">
          <Shot
            src="/images/stack-traces/stack-traces-issue-detail.webp"
            alt="An issue in Traceway: TypeError: Cannot read properties of null (reading 'percent') at CheckoutPage.jsx line 10, with the team on call, the linked session and its context"
            width={2880}
            height={1800}
          />
          <div className="flex flex-col">
            <ul className="space-y-6">
              {GROUPS.map((g) => (
                <li key={g.title}>
                  <h3 className="text-[15px] font-semibold leading-snug tracking-normal text-fg-0">
                    {g.title}
                  </h3>
                  <p className="mt-1 font-mono text-[12.5px] leading-relaxed text-fg-2 [overflow-wrap:anywhere]">
                    {g.tools.join(" · ")}
                  </p>
                </li>
              ))}
            </ul>
            <div className="mt-8">
              <Link
                href="https://docs.tracewayapp.com/learn/mcp#tools"
                className="btn btn-ghost btn-sm"
              >
                See every tool
                <ArrowRight className="h-3.5 w-3.5" />
              </Link>
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
