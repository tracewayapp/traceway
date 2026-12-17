"use client";

import { useEffect, useState } from "react";
import { ArrowUpRight, Bot, Check, Copy } from "lucide-react";
import { AGENT_SETUP_GUIDE } from "@/lib/links";

const PROMPT = [
  `Read https://tracewayapp.com${AGENT_SETUP_GUIDE} and connect this agent to Traceway.`,
  "If you can't open the guide, ask me to paste it here.",
  "Ask whether I use Traceway Cloud or a self-hosted instance.",
  "Use read-only MCP if available. Otherwise, set up the CLI and skills.",
  "Ask before requesting write access. Walk me through sign-in, then list my projects to verify the connection.",
].join(" ");

export function AgentSetupPrompt() {
  const [status, setStatus] = useState<"ready" | "copied" | "manual">("ready");

  useEffect(() => {
    if (status !== "copied") return;
    const timer = setTimeout(() => setStatus("ready"), 2500);
    return () => clearTimeout(timer);
  }, [status]);

  async function copyPrompt() {
    try {
      await navigator.clipboard.writeText(PROMPT);
      setStatus("copied");
    } catch {
      setStatus("manual");
    }
  }

  return (
    <section
      className="mt-7 max-w-[520px] rounded-xl border border-a2/25 bg-ink-1 p-4 sm:p-5"
      aria-labelledby="agent-setup-title"
    >
      <h2
        id="agent-setup-title"
        className="flex items-center gap-2 text-lg font-semibold tracking-tight"
      >
        <Bot className="size-5 text-a2" aria-hidden />
        Connect your AI agent
      </h2>
      <p className="mt-1 text-sm leading-relaxed text-pretty">
        Paste the prompt into your coding agent. It will help you sign in and list
        your Traceway projects.
      </p>
      <div className="mt-4 flex flex-wrap items-center gap-x-4 gap-y-3">
        {status === "manual" ? (
          <label className="w-full text-sm">
            Your browser blocked copying. Copy the selected prompt manually.
            <textarea
              autoFocus
              onFocus={(event) => event.currentTarget.select()}
              className="mt-2 block field-sizing-content w-full rounded-md border border-hair-2 bg-ink-0 p-3 text-base"
              readOnly
              rows={6}
              value={PROMPT}
            />
          </label>
        ) : (
          <button
            type="button"
            onClick={copyPrompt}
            className="btn w-full justify-center bg-cobalt px-2 text-[13px] text-white hover:bg-cobalt/85 sm:w-46"
          >
            {status === "copied" ? (
              <Check className="size-4" aria-hidden />
            ) : (
              <Copy className="size-4" aria-hidden />
            )}
            <span aria-live="polite">
              {status === "copied" ? "Prompt copied" : "Copy prompt for AI"}
            </span>
          </button>
        )}
        <a
          href={AGENT_SETUP_GUIDE}
          target="_blank"
          rel="noopener noreferrer"
          className="inline-flex items-center gap-1 text-sm text-a2 underline-offset-4 hover:underline max-sm:mx-auto"
        >
          MCP and CLI setup guide
          <ArrowUpRight className="size-4" aria-hidden />
        </a>
      </div>
    </section>
  );
}
