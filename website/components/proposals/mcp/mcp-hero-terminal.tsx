import Image from "next/image";
import { cn } from "@/lib/utils";

// Claude Code calling the Traceway MCP tools. Tool and parameter names are the real ones
// (cli/pkg/mcpserver); the issue is the one in /images/stack-traces/stack-traces-issue-detail.webp.
type Step = { tool: string; args?: string; result: string };

const STEPS: Step[] = [
  { tool: "list_projects", result: "Shoply API · Shoply Storefront" },
  {
    tool: "list_exceptions",
    args: 'since: "24h", search: "percent"',
    result:
      "TypeError: Cannot read properties of null (reading 'percent') · 15 events",
  },
  {
    tool: "get_exception",
    args: 'hash: "d5c93f70f2660051"',
    result: "src/CheckoutPage.jsx:10:40 · linked to a session",
  },
  {
    tool: "get_session",
    args: 'id: "7c1e94b2-…"',
    result: "coupon NOPE rejected 4s before the crash",
  },
];

function Dot({ className }: { className: string }) {
  return (
    <span
      className={className}
      aria-hidden
      style={{
        display: "inline-block",
        width: "9px",
        height: "9px",
        marginTop: "7px",
        borderRadius: "100%",
        backgroundColor: "currentColor",
      }}
    />
  );
}

export function McpHeroTerminal({ className }: { className?: string }) {
  return (
    <div className={cn("term", className)}>
      <div className="term-body [overflow-wrap:anywhere]">
        <div className="flex items-center gap-5">
          <Image
            src="/images/claudebot.png"
            alt="Claude"
            width={152}
            height={97}
            className="h-11 w-auto"
            style={{ imageRendering: "pixelated" }}
          />
          <div>
            <div>
              <span className="font-semibold text-fg-0">Claude Code</span>{" "}
              <span className="text-fg-3">v2.1.331</span>
            </div>
            <div className="text-fg-3">MCP · traceway</div>
            <div className="text-fg-3">~/storefront</div>
          </div>
        </div>

        <div className="mt-1 grid grid-cols-[14px_1fr] gap-x-2">
          <span className="text-fg-3">❯</span>
          <span className="whitespace-pre-wrap text-fg-0">
            checkout crashes for some users on the storefront
          </span>
        </div>

        {STEPS.map((s) => (
          <div key={s.tool}>
            <div className="mt-1 grid grid-cols-[14px_1fr] gap-x-2">
              <Dot className="text-ok" />
              <span className="whitespace-pre-wrap">
                <span className="text-fg-0">traceway - {s.tool}</span>
                <span className="text-fg-3"> (MCP)</span>
                {s.args ? <span className="text-fg-2">({s.args})</span> : null}
              </span>
            </div>
            <div className="grid grid-cols-[14px_1fr] gap-x-2">
              <span />
              <span className="whitespace-pre-wrap text-fg-3">{`⎿  ${s.result}`}</span>
            </div>
          </div>
        ))}

        <div className="mt-1 grid grid-cols-[14px_1fr] gap-x-2">
          <Dot className="text-fg-0" />
          <span className="whitespace-pre-wrap text-fg-1">
            A rejected coupon leaves discount null, and line 10 reads
            discount.percent. Fix ready for review in src/CheckoutPage.jsx.
          </span>
        </div>

        <div className="mt-1 grid grid-cols-[14px_1fr] gap-x-2">
          <span className="text-fg-3">❯</span>
          <span>
            <span className="cursor bg-(--fg-2)" aria-hidden />
          </span>
        </div>
      </div>
    </div>
  );
}
