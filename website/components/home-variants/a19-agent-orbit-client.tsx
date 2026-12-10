"use client";

import { useState } from "react";
import { Check, Copy } from "lucide-react";

const COMMAND = "npx skills add tracewayapp/skills --all";

// A slim dark command bar: the command scrolls inside its own box, the button copies it.
export function A19CommandBar() {
  const [copied, setCopied] = useState(false);

  async function copy() {
    try {
      await navigator.clipboard.writeText(COMMAND);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopied(false);
    }
  }

  return (
    <div
      className="term flex w-full items-center gap-2 py-1.5 pl-3 pr-1.5 sm:gap-3 sm:pl-4"
      style={{ borderRadius: 12 }}
    >
      <div className="min-w-0 flex-1 overflow-x-auto [scrollbar-width:thin]">
        <p className="whitespace-pre py-2 font-mono text-[11.5px] min-[400px]:text-[12.5px] sm:text-[15px]">
          <span className="text-a2">$</span>{" "}
          <span className="text-fg-0">{COMMAND}</span>
        </p>
      </div>
      <button
        type="button"
        onClick={copy}
        className="inline-flex shrink-0 items-center gap-1.5 rounded-lg px-3 py-2 font-mono text-[12px] font-medium transition-colors"
        style={{
          background: copied ? "rgba(34, 224, 168, 0.12)" : "#f4f6fb",
          color: copied ? "#22e0a8" : "#05070c",
        }}
      >
        {copied ? (
          <Check className="size-3.5" aria-hidden />
        ) : (
          <Copy className="size-3.5" aria-hidden />
        )}
        <span className="hidden sm:inline">
          {copied ? "Copied" : "Copy command"}
        </span>
        <span className="sr-only sm:hidden">
          {copied ? "Copied" : "Copy command"}
        </span>
      </button>
    </div>
  );
}
