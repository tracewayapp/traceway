"use client";

import { useRef, useState, useSyncExternalStore, type ReactNode } from "react";
import * as Dialog from "@radix-ui/react-dialog";
import {
  ArrowLeft,
  ArrowRight,
  ArrowUpRight,
  Check,
  ChevronDown,
  Copy,
  MessageSquareText,
  Plug,
  ShieldCheck,
  X,
} from "lucide-react";
import { AGENT_TOOLS, agentSetup, type AgentTool, type AgentToolId } from "@/lib/agent-tools";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";

const CLOUD_MCP_URL = "https://cloud.tracewayapp.com/mcp";
const GUIDE_URL = "https://docs.tracewayapp.com/learn/ai-agents";
const STORAGE_KEY = "traceway_agent_tool";

function ToolIcon({ tool, className }: { tool: AgentTool; className?: string }) {
  if (!tool.icon) return <Plug className={className} aria-hidden />;
  return (
    <svg className={className} viewBox="0 0 24 24" fill="currentColor" fillRule={tool.evenOdd ? "evenodd" : undefined} aria-hidden>
      <path d={tool.icon} />
    </svg>
  );
}

const listeners = new Set<() => void>();

function savedTool(): AgentToolId {
  try {
    const saved = localStorage.getItem(STORAGE_KEY);
    if (AGENT_TOOLS.some((t) => t.id === saved)) return saved as AgentToolId;
  } catch {
    // storage can be blocked; Claude Code stays selected
  }
  return "claude-code";
}

function chooseTool(id: AgentToolId) {
  try {
    localStorage.setItem(STORAGE_KEY, id);
  } catch {
    // the choice still holds until the page reloads
  }
  chosen = id;
  listeners.forEach((listener) => listener());
}

let chosen: AgentToolId | null = null;

// One choice per browser: the hero and the footer dialog always show the same tool.
function useAgentTool(): [AgentToolId, (id: AgentToolId) => void] {
  const tool = useSyncExternalStore<AgentToolId>(
    (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    () => (chosen ??= savedTool()),
    (): AgentToolId => "claude-code",
  );
  return [tool, chooseTool];
}

function Step({ n }: { n: 1 | 2 }) {
  return (
    <span aria-hidden className="flex size-6 shrink-0 items-center justify-center rounded-full bg-cobalt text-[13px] font-medium text-white group-data-[large]/panel:sm:size-7 group-data-[large]/panel:sm:text-sm">
      {n}
    </span>
  );
}

function withCode(text: string) {
  return text.split("`").map((part, i) =>
    i % 2 ? (
      <code key={i} className="whitespace-nowrap rounded bg-white/[.07] px-1 py-0.5 font-mono text-[12.5px] text-fg-0 group-data-[large]/panel:sm:text-[13.5px]">
        {part}
      </code>
    ) : (
      part
    ),
  );
}

function CopyBlock({ title, value, action, command }: { title: string; value: string; action: string; command: boolean }) {
  const [copied, setCopied] = useState(false);
  const block = useRef<HTMLElement>(null);

  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      const range = document.createRange();
      if (!block.current) return;
      range.selectNodeContents(block.current);
      const selection = window.getSelection();
      selection?.removeAllRanges();
      selection?.addRange(range);
    }
  }

  return (
    <div className="space-y-2">
      <div className="flex items-center justify-between gap-2">
        <h3 className="flex items-center gap-3 text-sm font-medium text-fg-0 group-data-[large]/panel:sm:text-base">
          <Step n={1} />
          {title}
        </h3>
        <button
          type="button"
          onClick={copy}
          title={action}
          className="inline-flex shrink-0 cursor-pointer items-center gap-1.5 rounded-md bg-cobalt px-2.5 py-1.5 text-[13px] font-medium text-white transition-colors hover:bg-cobalt/85 group-data-[large]/panel:sm:px-3 group-data-[large]/panel:sm:text-sm"
        >
          {copied ? <Check className="size-3.5" aria-hidden /> : <Copy className="size-3.5" aria-hidden />}
          <span aria-live="polite">{copied ? "Copied" : "Copy"}</span>
        </button>
      </div>
      <code
        ref={block}
        className="block select-all whitespace-pre-wrap rounded-lg border border-hair-2 bg-ink-0/70 p-3 font-mono text-[12.5px] leading-5 text-fg-0 [overflow-wrap:anywhere] sm:ml-9 group-data-[large]/panel:sm:ml-10 group-data-[large]/panel:sm:p-4 group-data-[large]/panel:sm:text-[13.5px] group-data-[large]/panel:sm:leading-6"
      >
        {command
          ? value.split(" ").map((word, i) => (
              <span key={i}>
                {i ? " " : ""}
                <span className="inline-block max-w-full align-top">{word}</span>
              </span>
            ))
          : value}
      </code>
    </div>
  );
}

export function ConnectAgentPanel({
  className = "",
  headingLevel = "h2",
  large = false,
}: {
  className?: string;
  headingLevel?: "h2" | "span";
  large?: boolean;
}) {
  const [toolId, setToolId] = useAgentTool();
  const [showPrompt, setShowPrompt] = useState(false);
  const tool = AGENT_TOOLS.find((t) => t.id === toolId) ?? AGENT_TOOLS[0];
  const setup = agentSetup(tool.id, CLOUD_MCP_URL);
  const promptMode = showPrompt && setup.prompt !== null;
  const Heading = headingLevel;

  return (
    <div data-large={large || undefined} className={`group/panel text-left ${className}`}>
      <div className={`flex flex-wrap items-center gap-2 ${headingLevel === "span" ? "pr-10" : ""}`}>
        <Heading className="text-lg font-semibold tracking-tight text-fg-0 group-data-[large]/panel:sm:text-2xl" style={{ fontFamily: "var(--font-body)" }}>
          Connect
        </Heading>
        <span className="relative inline-flex items-center text-fg-0">
          <ToolIcon tool={tool} className="pointer-events-none absolute left-2.5 size-4" />
          <select
            aria-label="Coding tool"
            value={tool.id}
            onChange={(e) => {
              setToolId(e.target.value as AgentToolId);
              setShowPrompt(false);
            }}
            className="h-9 cursor-pointer appearance-none rounded-md border border-hair-2 bg-ink-0/70 pr-8 pl-8 text-[15px] group-data-[large]/panel:sm:h-10 group-data-[large]/panel:sm:text-[17px] font-semibold text-fg-0 transition-colors hover:border-a2/50 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-a2"
          >
            {AGENT_TOOLS.map((t) => (
              <option key={t.id} value={t.id} className="bg-ink-1">
                {t.name}
              </option>
            ))}
          </select>
          <ChevronDown className="pointer-events-none absolute right-2.5 size-4 text-fg-2" aria-hidden />
        </span>
      </div>
      <p className="mt-2 flex items-center gap-1.5 text-[13px] text-fg-2 group-data-[large]/panel:sm:mt-3 group-data-[large]/panel:sm:text-[15px]">
        <ShieldCheck className="size-4 shrink-0" aria-hidden />
        Read-only. Your agent can view errors, logs, traces and metrics.
      </p>

      <ol className="mt-4 space-y-4 text-sm leading-6 text-fg-1 group-data-[large]/panel:sm:mt-6 group-data-[large]/panel:sm:space-y-5 group-data-[large]/panel:sm:text-base group-data-[large]/panel:sm:leading-7">
        <li>
          {promptMode ? (
            <CopyBlock title={setup.promptTitle} value={setup.prompt!} action="Copy prompt" command={false} />
          ) : setup.step1.kind === "link" ? (
            <div className="flex items-center gap-3">
              <Step n={1} />
              <a
                href={setup.step1.href}
                className="inline-flex items-center gap-2 rounded-md bg-cobalt px-3.5 py-2 text-[13.5px] font-medium text-white transition-colors hover:bg-cobalt/85"
              >
                <ToolIcon tool={tool} className="size-4" />
                {setup.step1.label}
                <ArrowUpRight className="size-4" aria-hidden />
              </a>
            </div>
          ) : (
            <>
              <CopyBlock {...setup.step1} />
              {setup.step1.note ? <p className="mt-2 text-pretty sm:ml-9 group-data-[large]/panel:sm:ml-10">{setup.step1.note}</p> : null}
            </>
          )}
        </li>
        <li className="flex items-start gap-3 text-pretty">
          <Step n={2} />
          <p>{withCode(promptMode ? setup.promptApprove : setup.approve)}</p>
        </li>
      </ol>

      {setup.prompt !== null ? (
        <button
          type="button"
          onClick={() => setShowPrompt((v) => !v)}
          className="mt-2 ml-9 inline-flex min-h-8 cursor-pointer items-center gap-1.5 text-sm font-medium text-a2 group-data-[large]/panel:sm:ml-10 group-data-[large]/panel:sm:text-[15px] underline-offset-4 hover:underline"
        >
          {promptMode ? <ArrowLeft className="size-4" aria-hidden /> : <MessageSquareText className="size-4" aria-hidden />}
          {promptMode ? "Set up manually" : "Use a prompt instead"}
        </button>
      ) : null}

      <div className="mt-4 flex flex-wrap items-center justify-between gap-x-3 gap-y-1 border-t border-hair-2 pt-4 text-[13px] text-fg-2 group-data-[large]/panel:sm:mt-6 group-data-[large]/panel:sm:pt-5 group-data-[large]/panel:sm:text-sm">
        <span>
          No account yet?{" "}
          <a href={CLOUD_REGISTER_URL} className="inline-flex items-center gap-1 font-medium text-a2 underline-offset-4 hover:underline">
            Get started <ArrowRight className="size-3.5" aria-hidden />
          </a>
        </span>
        <a
          href={GUIDE_URL}
          target="_blank"
          rel="noopener noreferrer"
          className="inline-flex items-center gap-0.5 underline-offset-4 hover:text-fg-0 hover:underline"
        >
          Setup guide <ArrowUpRight className="size-3.5" aria-hidden />
        </a>
      </div>
    </div>
  );
}

export function ConnectAgentDialog({ children }: { children: ReactNode }) {
  return (
    <Dialog.Root>
      <Dialog.Trigger asChild>{children}</Dialog.Trigger>
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-[150] grid place-items-center overflow-y-auto bg-black/70 p-3 backdrop-blur-sm sm:p-6">
          <Dialog.Content
            aria-describedby={undefined}
            className="relative w-full max-w-[40rem] rounded-xl border border-hair-2 bg-ink-1 p-4 shadow-2xl outline-none sm:p-8"
          >
            <Dialog.Title className="sr-only">Connect your coding agent</Dialog.Title>
            <ConnectAgentPanel headingLevel="span" large />
            <Dialog.Close
              aria-label="Close"
              className="absolute top-4 right-3 inline-flex size-9 cursor-pointer items-center justify-center rounded-md text-fg-2 hover:bg-white/5 hover:text-fg-0 sm:top-8 sm:right-7"
            >
              <X className="size-[18px]" aria-hidden />
            </Dialog.Close>
          </Dialog.Content>
        </Dialog.Overlay>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
