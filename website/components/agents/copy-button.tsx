"use client";

import { useState } from "react";
import { Check, Copy } from "lucide-react";

export function CopyButton({ command }: { command: string }) {
  const [copied, setCopied] = useState(false);

  async function copy() {
    try {
      await navigator.clipboard.writeText(command);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopied(false);
    }
  }

  return (
    <button
      type="button"
      onClick={copy}
      className="relative z-10 ml-auto inline-flex shrink-0 items-center gap-1.5 rounded-md border border-hair-2 bg-white/5 px-2.5 py-1 font-mono text-[11.5px] text-fg-1 transition-colors hover:bg-white/10 hover:text-fg-0"
    >
      {copied ? <Check className="size-3.5 text-ok" /> : <Copy className="size-3.5" />}
      <span aria-live="polite">{copied ? "Copied" : "Copy"}</span>
    </button>
  );
}
