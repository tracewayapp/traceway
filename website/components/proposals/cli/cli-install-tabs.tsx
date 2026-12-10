"use client";

import { useState } from "react";
import { Check, Copy } from "lucide-react";

type Line = { kind: "cmd" | "mute"; text: string; prompt?: boolean };

// Every install path the CLI docs list (docs/pages/learn/cli.mdx, cli/install.sh). There is no npm,
// Homebrew or go install package, so there is no tab for one.
const TABS: { id: string; label: string; lines: Line[] }[] = [
  {
    id: "unix",
    label: "macOS, Linux",
    lines: [
      { kind: "mute", text: "# latest release, sha256 verified, no sudo" },
      {
        kind: "cmd",
        text: "curl -fsSL https://cli.tracewayapp.com/install.sh | sh",
        prompt: true,
      },
      {
        kind: "cmd",
        text: "traceway login --url https://cloud.tracewayapp.com",
        prompt: true,
      },
      {
        kind: "cmd",
        text: "traceway exceptions list --since 24h",
        prompt: true,
      },
    ],
  },
  {
    id: "write",
    label: "Write CLI",
    lines: [
      { kind: "mute", text: "# the separate build that can change data" },
      {
        kind: "cmd",
        text: "curl -fsSL https://cli.tracewayapp.com/install.sh | sh -s -- --write",
        prompt: true,
      },
      {
        kind: "cmd",
        text: "traceway-write login --url https://cloud.tracewayapp.com",
        prompt: true,
      },
      {
        kind: "mute",
        text: "# its own login, and writes stay off until an admin allows them",
      },
    ],
  },
  {
    id: "windows",
    label: "Windows",
    lines: [
      {
        kind: "mute",
        text: "# every release ships a zip next to the tarballs",
      },
      {
        kind: "mute",
        text: "# github.com/tracewayapp/traceway/releases, under CLI vX.Y.Z",
      },
      { kind: "cmd", text: "traceway_<version>_windows_x86_64.zip" },
      { kind: "mute", text: "# extract it and put traceway.exe on your PATH" },
    ],
  },
  {
    id: "source",
    label: "Source",
    lines: [
      { kind: "mute", text: "# Go and a checkout of tracewayapp/traceway" },
      { kind: "cmd", text: "cd cli", prompt: true },
      {
        kind: "cmd",
        text: "go build -o bin/traceway ./cmd/traceway",
        prompt: true,
      },
      {
        kind: "mute",
        text: "# or: nix develop && just build, for both editions",
      },
    ],
  },
];

export function CliInstallTabs({ className = "" }: { className?: string }) {
  const [active, setActive] = useState(0);
  const [copied, setCopied] = useState(false);
  const tab = TABS[active];

  async function copy() {
    const text = tab.lines
      .filter((l) => l.kind === "cmd")
      .map((l) => l.text)
      .join("\n");
    try {
      await navigator.clipboard.writeText(text);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopied(false);
    }
  }

  return (
    <div
      className={`term ${className}`}
      style={{ boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)" }}
    >
      <div className="term-head">
        <span className="tdot" style={{ background: "#ff5a5f" }} />
        <span className="tdot" style={{ background: "#ffd166" }} />
        <span className="tdot" style={{ background: "#22e0a8" }} />
        <button
          type="button"
          onClick={copy}
          className="ml-auto inline-flex items-center gap-1.5 font-mono text-[11px] text-fg-2 transition-colors hover:text-fg-0"
        >
          {copied ? (
            <Check className="size-3.5 text-ok" />
          ) : (
            <Copy className="size-3.5" />
          )}
          {copied ? "Copied" : "Copy"}
        </button>
      </div>
      <div
        className="term-tabs"
        role="tablist"
        aria-label="Ways to install the CLI"
      >
        {TABS.map((t, i) => (
          <button
            key={t.id}
            type="button"
            role="tab"
            id={`cli-tab-${t.id}`}
            aria-selected={active === i}
            aria-controls={`cli-panel-${t.id}`}
            onClick={() => {
              setActive(i);
              setCopied(false);
            }}
            className="term-tab"
          >
            {t.label}
          </button>
        ))}
      </div>
      <div
        className="term-body min-h-[214px]"
        role="tabpanel"
        id={`cli-panel-${tab.id}`}
        aria-labelledby={`cli-tab-${tab.id}`}
      >
        {tab.lines.map((l, i) => (
          <div className="term-line" key={`${tab.id}-${i}`}>
            <span className="ln">{(i + 1).toString().padStart(2, "0")}</span>
            <span className={l.kind === "cmd" ? "cmd break-all" : "mute"}>
              {l.prompt ? "$ " : ""}
              {l.text}
            </span>
          </div>
        ))}
      </div>
    </div>
  );
}
