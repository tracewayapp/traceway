import { useRef, useState, useSyncExternalStore } from "react";
import { AGENT_TOOLS, agentSetup } from "./agent-tools";

const CLOUD_URL = "https://cloud.tracewayapp.com";
const TOOL_KEY = "traceway-docs-agent-tool";
const listeners = new Set();
let chosen = null;

function savedTool() {
  try {
    const saved = window.localStorage.getItem(TOOL_KEY);
    if (AGENT_TOOLS.some((t) => t.id === saved)) return saved;
  } catch {}
  return AGENT_TOOLS[0].id;
}

function chooseTool(id) {
  chosen = id;
  try {
    window.localStorage.setItem(TOOL_KEY, id);
  } catch {}
  listeners.forEach((listener) => listener());
}

// Every connect box on the site shows the tool the reader picked last.
function useTool() {
  const id = useSyncExternalStore(
    (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    () => (chosen ??= savedTool()),
    () => AGENT_TOOLS[0].id,
  );
  return AGENT_TOOLS.find((t) => t.id === id) ?? AGENT_TOOLS[0];
}

// The MCP address for whatever the reader typed: scheme added when missing (http only for
// localhost), query, fragment and trailing slashes dropped, the path prefix kept.
export function mcpUrlFor(address) {
  let s = (address || "").trim();
  if (!s) return null;
  if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(s)) {
    s = (/^(localhost|127\.0\.0\.1|\[::1\])(:|\/|$)/i.test(s) ? "http://" : "https://") + s;
  }
  try {
    const url = new URL(s);
    if (url.protocol !== "http:" && url.protocol !== "https:") return null;
    const path = url.pathname.replace(/\/+$/, "").replace(/\/api(\/report)?$/, "");
    return `${url.origin}${path}/mcp`;
  } catch {
    return null;
  }
}

function Svg({ children, size = 16, className }) {
  return (
    <svg className={className} width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor"
      strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
      {children}
    </svg>
  );
}

function ToolIcon({ tool, size = 16, className }) {
  if (!tool.icon) {
    return (
      <Svg size={size} className={className}>
        <path d="M12 22v-5M9 8V2M15 8V2M18 8v5a4 4 0 0 1-4 4h-4a4 4 0 0 1-4-4V8Z" />
      </Svg>
    );
  }
  return (
    <svg className={className} width={size} height={size} viewBox="0 0 24 24" fill="currentColor"
      fillRule={tool.evenOdd ? "evenodd" : undefined} aria-hidden>
      <path d={tool.icon} />
    </svg>
  );
}

function withCode(text) {
  return text.split("`").map((part, i) => (i % 2 ? <code key={i}>{part}</code> : part));
}

function CopyBlock({ title, value, action, command }) {
  const [copied, setCopied] = useState(false);
  const block = useRef(null);

  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      if (!block.current) return;
      const range = document.createRange();
      range.selectNodeContents(block.current);
      const selection = window.getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
    }
  }

  return (
    <div className="connect-agent-copy">
      <div className="connect-agent-copy-head">
        <span className="connect-agent-step-title">
          <span className="connect-agent-num" aria-hidden>1</span>
          {title}
        </span>
        <button type="button" className="connect-agent-btn" onClick={copy} title={action}>
          {copied ? (
            <Svg size={14}><path d="M20 6 9 17l-5-5" /></Svg>
          ) : (
            <Svg size={14}>
              <rect width="14" height="14" x="8" y="8" rx="2" ry="2" />
              <path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2" />
            </Svg>
          )}
          <span aria-live="polite">{copied ? "Copied" : "Copy"}</span>
        </button>
      </div>
      <code ref={block} className="connect-agent-value">
        {command
          ? value.split(" ").map((word, i) => (
              <span key={i}>
                {i ? " " : ""}
                <span className="connect-agent-word">{word}</span>
              </span>
            ))
          : value}
      </code>
    </div>
  );
}

export function ConnectAgent({ manualHref = "#step-1-add-the-server-to-your-mcp-client" }) {
  const tool = useTool();
  const [selfHosted, setSelfHosted] = useState(false);
  const [address, setAddress] = useState("");
  const [showPrompt, setShowPrompt] = useState(false);
  const typed = mcpUrlFor(address);
  const mcpUrl = selfHosted ? typed ?? "https://traceway.example.com/mcp" : `${CLOUD_URL}/mcp`;
  const setup = agentSetup(tool.id, mcpUrl);
  const promptMode = showPrompt && setup.prompt !== null;

  return (
    <section className="connect-agent" aria-label="Connect your coding agent">
      <div className="connect-agent-head">
        <span className="connect-agent-title">Connect</span>
        <span className="skill-agent connect-agent-tool">
          <ToolIcon tool={tool} size={15} className="skill-agent-icon" />
          <select
            aria-label="Coding tool"
            value={tool.id}
            onChange={(e) => {
              chooseTool(e.target.value);
              setShowPrompt(false);
            }}
          >
            {AGENT_TOOLS.map((t) => (
              <option key={t.id} value={t.id}>{t.name}</option>
            ))}
          </select>
          <Svg size={14} className="skill-agent-chevron"><path d="m6 9 6 6 6-6" /></Svg>
        </span>
        <span className="connect-agent-where" role="group" aria-label="Where Traceway runs">
          <button type="button" aria-pressed={!selfHosted} onClick={() => setSelfHosted(false)}>Cloud</button>
          <button type="button" aria-pressed={selfHosted} onClick={() => setSelfHosted(true)}>Self-hosted</button>
        </span>
      </div>

      {selfHosted ? (
        <label className="connect-agent-address">
          <span>Your Traceway address</span>
          <input
            type="url"
            inputMode="url"
            placeholder="https://traceway.example.com"
            value={address}
            onChange={(e) => setAddress(e.target.value)}
            aria-invalid={address.trim() !== "" && typed === null}
          />
        </label>
      ) : null}

      <p className="connect-agent-access">
        <Svg size={15}><path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z" /><path d="m9 12 2 2 4-4" /></Svg>
        Read-only. Your agent can view errors, logs, traces and metrics.
      </p>

      <ol className="connect-agent-steps">
        <li>
          {promptMode ? (
            <CopyBlock title={setup.promptTitle} value={setup.prompt} action="Copy prompt" command={false} />
          ) : setup.step1.kind === "link" ? (
            <span className="connect-agent-step-title">
              <span className="connect-agent-num" aria-hidden>1</span>
              <a className="connect-agent-btn connect-agent-btn--lg" href={setup.step1.href}>
                <ToolIcon tool={tool} size={15} />
                {setup.step1.label}
                <Svg size={15}><path d="M7 7h10v10M7 17 17 7" /></Svg>
              </a>
            </span>
          ) : (
            <>
              <CopyBlock {...setup.step1} />
              {setup.step1.note ? <p className="connect-agent-note">{setup.step1.note}</p> : null}
            </>
          )}
        </li>
        <li className="connect-agent-step-2">
          <span className="connect-agent-num" aria-hidden>2</span>
          <p>{withCode(promptMode ? setup.promptApprove : setup.approve)}</p>
        </li>
      </ol>

      {setup.prompt !== null ? (
        <button type="button" className="connect-agent-toggle" onClick={() => setShowPrompt((v) => !v)}>
          {promptMode ? "← Set up manually" : "Use a prompt instead"}
        </button>
      ) : null}

      <div className="connect-agent-foot">
        <span>The dashboard shows when your agent connects, under <strong>Coding Agents</strong> in the sidebar.</span>
        <a href={manualHref}>Manual steps {manualHref.startsWith("#") ? "↓" : "→"}</a>
      </div>
    </section>
  );
}
