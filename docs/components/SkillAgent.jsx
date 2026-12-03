import { useSyncExternalStore } from "react";
import { Code, Pre } from "nextra/components";

export const MCP_URL = "https://cloud.tracewayapp.com/mcp";
export const CONNECT_COMMAND = `claude mcp add --transport http traceway ${MCP_URL}`;
export const INSTALL_COMMAND = "npx skills add tracewayapp/skills --all";

// How each agent gets and runs the skills. Claude Code loads them from the MCP server and
// names them after it (`/traceway:traceway-setup`); the others install them as files: Cursor
// takes a slash command, Codex mentions a skill with $, OpenCode with @.
export const SKILL_AGENTS = [
  {
    id: "claude",
    name: "Claude Code",
    prefix: "/",
    mcpSkills: true,
    minVersion: "2.1.331",
    icon: "m4.7144 15.9555 4.7174-2.6471.079-.2307-.079-.1275h-.2307l-.7893-.0486-2.6956-.0729-2.3375-.0971-2.2646-.1214-.5707-.1215-.5343-.7042.0546-.3522.4797-.3218.686.0608 1.5179.1032 2.2767.1578 1.6514.0972 2.4468.255h.3886l.0546-.1579-.1336-.0971-.1032-.0972L6.973 9.8356l-2.55-1.6879-1.3356-.9714-.7225-.4918-.3643-.4614-.1578-1.0078.6557-.7225.8803.0607.2246.0607.8925.686 1.9064 1.4754 2.4893 1.8336.3643.3035.1457-.1032.0182-.0728-.164-.2733-1.3539-2.4467-1.445-2.4893-.6435-1.032-.17-.6194c-.0607-.255-.1032-.4674-.1032-.7285L6.287.1335 6.6997 0l.9957.1336.419.3642.6192 1.4147 1.0018 2.2282 1.5543 3.0296.4553.8985.2429.8318.091.255h.1579v-.1457l.1275-1.706.2368-2.0947.2307-2.6957.0789-.7589.3764-.9107.7468-.4918.5828.2793.4797.686-.0668.4433-.2853 1.8517-.5586 2.9021-.3643 1.9429h.2125l.2429-.2429.9835-1.3053 1.6514-2.0643.7286-.8196.85-.9046.5464-.4311h1.0321l.759 1.1293-.34 1.1657-1.0625 1.3478-.8804 1.1414-1.2628 1.7-.7893 1.36.0729.1093.1882-.0183 2.8535-.607 1.5421-.2794 1.8396-.3157.8318.3886.091.3946-.3278.8075-1.967.4857-2.3072.4614-3.4364.8136-.0425.0304.0486.0607 1.5482.1457.6618.0364h1.621l3.0175.2247.7892.522.4736.6376-.079.4857-1.2142.6193-1.6393-.3886-3.825-.9107-1.3113-.3279h-.1822v.1093l1.0929 1.0686 2.0035 1.8092 2.5075 2.3314.1275.5768-.3218.4554-.34-.0486-2.2039-1.6575-.85-.7468-1.9246-1.621h-.1275v.17l.4432.6496 2.3436 3.5214.1214 1.0807-.17.3521-.6071.2125-.6679-.1214-1.3721-1.9246L14.38 17.959l-1.1414-1.9428-.1397.079-.674 7.2552-.3156.3703-.7286.2793-.6071-.4614-.3218-.7468.3218-1.4753.3886-1.9246.3157-1.53.2853-1.9004.17-.6314-.0121-.0425-.1397.0182-1.4328 1.9672-2.1796 2.9446-1.7243 1.8456-.4128.164-.7164-.3704.0667-.6618.4008-.5889 2.386-3.0357 1.4389-1.882.929-1.0868-.0062-.1579h-.0546l-6.3385 4.1164-1.1293.1457-.4857-.4554.0608-.7467.2307-.2429 1.9064-1.3114Z",
  },
  {
    id: "codex",
    name: "Codex",
    prefix: "$",
    evenOdd: true,
    icon: "M8.086.457a6.105 6.105 0 013.046-.415c1.333.153 2.521.72 3.564 1.7a.117.117 0 00.107.029c1.408-.346 2.762-.224 4.061.366l.063.03.154.076c1.357.703 2.33 1.77 2.918 3.198.278.679.418 1.388.421 2.126a5.655 5.655 0 01-.18 1.631.167.167 0 00.04.155 5.982 5.982 0 011.578 2.891c.385 1.901-.01 3.615-1.183 5.14l-.182.22a6.063 6.063 0 01-2.934 1.851.162.162 0 00-.108.102c-.255.736-.511 1.364-.987 1.992-1.199 1.582-2.962 2.462-4.948 2.451-1.583-.008-2.986-.587-4.21-1.736a.145.145 0 00-.14-.032c-.518.167-1.04.191-1.604.185a5.924 5.924 0 01-2.595-.622 6.058 6.058 0 01-2.146-1.781c-.203-.269-.404-.522-.551-.821a7.74 7.74 0 01-.495-1.283 6.11 6.11 0 01-.017-3.064.166.166 0 00.008-.074.115.115 0 00-.037-.064 5.958 5.958 0 01-1.38-2.202 5.196 5.196 0 01-.333-1.589 6.915 6.915 0 01.188-2.132c.45-1.484 1.309-2.648 2.577-3.493.282-.188.55-.334.802-.438.286-.12.573-.22.861-.304a.129.129 0 00.087-.087A6.016 6.016 0 015.635 2.31C6.315 1.464 7.132.846 8.086.457zm-.804 7.85a.848.848 0 00-1.473.842l1.694 2.965-1.688 2.848a.849.849 0 001.46.864l1.94-3.272a.849.849 0 00.007-.854l-1.94-3.393zm5.446 6.24a.849.849 0 000 1.695h4.848a.849.849 0 000-1.696h-4.848z",
  },
  {
    id: "cursor",
    name: "Cursor",
    prefix: "/",
    icon: "M11.503.131 1.891 5.678a.84.84 0 0 0-.42.726v11.188c0 .3.162.575.42.724l9.609 5.55a1 1 0 0 0 .998 0l9.61-5.55a.84.84 0 0 0 .42-.724V6.404a.84.84 0 0 0-.42-.726L12.497.131a1.01 1.01 0 0 0-.996 0M2.657 6.338h18.55c.263 0 .43.287.297.515L12.23 22.918c-.062.107-.229.064-.229-.06V12.335a.59.59 0 0 0-.295-.51l-9.11-5.257c-.109-.063-.064-.23.061-.23",
  },
  {
    id: "opencode",
    name: "OpenCode",
    prefix: "@",
    icon: "M22 24H2V0h20zM17 4.8H7v14.4h10z",
  },
];

const STORAGE_KEY = "traceway-docs-agent";
const listeners = new Set();
let chosenId = null;

function subscribe(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

function currentId() {
  if (chosenId === null) {
    chosenId = SKILL_AGENTS[0].id;
    try {
      const saved = window.localStorage.getItem(STORAGE_KEY);
      if (SKILL_AGENTS.some((a) => a.id === saved)) chosenId = saved;
    } catch {}
  }
  return chosenId;
}

function chooseAgent(id) {
  if (!SKILL_AGENTS.some((a) => a.id === id)) return;
  chosenId = id;
  try {
    window.localStorage.setItem(STORAGE_KEY, id);
  } catch {}
  listeners.forEach((listener) => listener());
}

// One choice for the whole site: every select and every prompt on a page follows it.
export function useSkillAgent() {
  const id = useSyncExternalStore(subscribe, currentId, () => SKILL_AGENTS[0].id);
  return SKILL_AGENTS.find((a) => a.id === id) ?? SKILL_AGENTS[0];
}

// `files` names the skill as installed with `npx skills add`, whatever the agent: the prompt
// that follows the dashboard's own install step.
export function skillPrompt(agent, args, files = false) {
  const name = agent.mcpSkills && !files ? "traceway:traceway-setup" : "traceway-setup";
  return `${agent.prefix}${name}${args ? ` ${args}` : ""}`;
}

// The first step for the chosen agent: connect the MCP server when the agent loads skills from
// it, otherwise install the skills as files.
export function setupCommand(agent) {
  return agent.mcpSkills ? CONNECT_COMMAND : INSTALL_COMMAND;
}

export function AgentSelect({ className }) {
  const agent = useSkillAgent();
  return (
    <span className={className ? `skill-agent ${className}` : "skill-agent"}>
      <svg
        className="skill-agent-icon"
        width="14"
        height="14"
        viewBox="0 0 24 24"
        fill="currentColor"
        fillRule={agent.evenOdd ? "evenodd" : undefined}
        aria-hidden
      >
        <path d={agent.icon} />
      </svg>
      <select
        aria-label="Coding agent"
        value={agent.id}
        onChange={(e) => chooseAgent(e.target.value)}
      >
        {SKILL_AGENTS.map((a) => (
          <option key={a.id} value={a.id}>
            {a.name}
          </option>
        ))}
      </select>
      <svg
        className="skill-agent-chevron"
        width="14"
        height="14"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
        aria-hidden
      >
        <path d="m6 9 6 6 6-6" />
      </svg>
    </span>
  );
}

export function SkillCommand({ args }) {
  return <code>{skillPrompt(useSkillAgent(), args)}</code>;
}

// The same markup a fenced block compiles to, so it looks and copies like one.
function Block({ text }) {
  return (
    <Pre hasCopyCode data-language="text" data-theme="default">
      <Code data-language="text" data-theme="default">
        <span className="line">
          <span style={{ color: "var(--shiki-color-text)" }}>{text}</span>
        </span>
      </Code>
    </Pre>
  );
}

export function SkillPrompt({ args, files }) {
  return <Block text={skillPrompt(useSkillAgent(), args, files)} />;
}

export function SetupCommand() {
  return <Block text={setupCommand(useSkillAgent())} />;
}

export function AgentName() {
  return useSkillAgent().name;
}

// Content for agents that load skills over MCP (`mcp`) or for the others (no prop).
export function ForAgents({ mcp = false, children }) {
  return Boolean(useSkillAgent().mcpSkills) === mcp ? children : null;
}
