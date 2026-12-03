import { useState } from "react";
import Link from "next/link";
import { AgentSelect, setupCommand, skillPrompt, useSkillAgent } from "./SkillAgent";

function Icon({ children, size = 16, className }) {
  return (
    <svg
      className={className}
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden
    >
      {children}
    </svg>
  );
}

function CopyCommand({ prompt, command, title }) {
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
      className="setup-skill-cmd"
      onClick={copy}
      title={copied ? "Copied" : title}
    >
      <span className="setup-skill-prompt" aria-hidden>
        {prompt}
      </span>
      <span className="setup-skill-cmd-text">{command}</span>
      {copied ? (
        <Icon size={15} className="setup-skill-cmd-icon setup-skill-cmd-icon--ok">
          <path d="M20 6 9 17l-5-5" />
        </Icon>
      ) : (
        <Icon size={15} className="setup-skill-cmd-icon">
          <rect width="14" height="14" x="8" y="8" rx="2" ry="2" />
          <path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2" />
        </Icon>
      )}
    </button>
  );
}

// `note` replaces the default last line for pages that set up something other than a backend
// service (a browser or mobile app, a collector); `args` scopes the run, as in `/traceway-setup track ai use`.
export default function SetupSkillBanner({ stack, note, args }) {
  const agent = useSkillAgent();

  return (
    <div className="setup-skill" role="note">
      <div className="setup-skill-bar">
        <Icon>
          <path d="M12 8V4H8" />
          <rect width="16" height="12" x="4" y="8" rx="2" />
          <path d="M2 14h2" />
          <path d="M20 14h2" />
          <path d="M15 13v2" />
          <path d="M9 13v2" />
        </Icon>
        <span className="setup-skill-title">Let a coding agent do this setup</span>
        <AgentSelect />
      </div>
      <div className="setup-skill-body">
        <div className="setup-skill-steps">
          <div className="setup-skill-step">
            <span className="setup-skill-label">
              <span className="setup-skill-n">1</span>
              {agent.mcpSkills ? `Connect Traceway to ${agent.name}` : "Install the Traceway skills"}
            </span>
            <CopyCommand
              prompt="$"
              command={setupCommand(agent)}
              title={agent.mcpSkills ? "Copy the connect command" : "Copy the install command"}
            />
          </div>
          <div className="setup-skill-step">
            <span className="setup-skill-label">
              <span className="setup-skill-n">2</span>
              <span>Run it in {agent.name}</span>
            </span>
            <CopyCommand prompt=">" command={skillPrompt(agent, args)} title="Copy the prompt" />
          </div>
        </div>
        <p className="setup-skill-note">
          {note ?? `It adds OpenTelemetry to your ${stack} service and checks that data arrives.`}{" "}
          <Link href="/learn/setup-skill">How the setup skill works</Link>
        </p>
        {agent.mcpSkills && (
          <p className="setup-skill-note">
            Between the two steps, run <code>/mcp</code> in {agent.name} ({agent.minVersion} or
            later), select <code>traceway</code> and choose <strong>Authenticate</strong>. On your
            own server, use its address in place of <code>cloud.tracewayapp.com</code>.{" "}
            <Link href="/learn/ai-agents">Connect an AI agent</Link>
          </p>
        )}
      </div>
    </div>
  );
}
