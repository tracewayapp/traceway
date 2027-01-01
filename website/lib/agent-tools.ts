// The coding tools the connect dialog offers, with the same steps and prompts as the dashboard's
// (frontend/src/lib/utils/agent-connect.ts and the conn_agent_* messages). The docs keep a copy
// in docs/components/agent-tools.js; change all three together.

export type AgentToolId = "claude-code" | "cursor" | "vscode" | "codex" | "opencode" | "claude-app" | "other";

export type AgentTool = { id: AgentToolId; name: string; icon: string | null; evenOdd?: boolean };

export const CLOUD_MCP_URL = "https://cloud.tracewayapp.com/mcp";

export function claudeCodeCommands(mcpUrl = CLOUD_MCP_URL) {
  const add = `claude mcp add --transport http --scope user traceway "${mcpUrl}"`;
  const login = "claude mcp login traceway";
  return { add, login, connect: `${add} && ${login}` };
}

const CLAUDE_ICON =
  "m4.7144 15.9555 4.7174-2.6471.079-.2307-.079-.1275h-.2307l-.7893-.0486-2.6956-.0729-2.3375-.0971-2.2646-.1214-.5707-.1215-.5343-.7042.0546-.3522.4797-.3218.686.0608 1.5179.1032 2.2767.1578 1.6514.0972 2.4468.255h.3886l.0546-.1579-.1336-.0971-.1032-.0972L6.973 9.8356l-2.55-1.6879-1.3356-.9714-.7225-.4918-.3643-.4614-.1578-1.0078.6557-.7225.8803.0607.2246.0607.8925.686 1.9064 1.4754 2.4893 1.8336.3643.3035.1457-.1032.0182-.0728-.164-.2733-1.3539-2.4467-1.445-2.4893-.6435-1.032-.17-.6194c-.0607-.255-.1032-.4674-.1032-.7285L6.287.1335 6.6997 0l.9957.1336.419.3642.6192 1.4147 1.0018 2.2282 1.5543 3.0296.4553.8985.2429.8318.091.255h.1579v-.1457l.1275-1.706.2368-2.0947.2307-2.6957.0789-.7589.3764-.9107.7468-.4918.5828.2793.4797.686-.0668.4433-.2853 1.8517-.5586 2.9021-.3643 1.9429h.2125l.2429-.2429.9835-1.3053 1.6514-2.0643.7286-.8196.85-.9046.5464-.4311h1.0321l.759 1.1293-.34 1.1657-1.0625 1.3478-.8804 1.1414-1.2628 1.7-.7893 1.36.0729.1093.1882-.0183 2.8535-.607 1.5421-.2794 1.8396-.3157.8318.3886.091.3946-.3278.8075-1.967.4857-2.3072.4614-3.4364.8136-.0425.0304.0486.0607 1.5482.1457.6618.0364h1.621l3.0175.2247.7892.522.4736.6376-.079.4857-1.2142.6193-1.6393-.3886-3.825-.9107-1.3113-.3279h-.1822v.1093l1.0929 1.0686 2.0035 1.8092 2.5075 2.3314.1275.5768-.3218.4554-.34-.0486-2.2039-1.6575-.85-.7468-1.9246-1.621h-.1275v.17l.4432.6496 2.3436 3.5214.1214 1.0807-.17.3521-.6071.2125-.6679-.1214-1.3721-1.9246L14.38 17.959l-1.1414-1.9428-.1397.079-.674 7.2552-.3156.3703-.7286.2793-.6071-.4614-.3218-.7468.3218-1.4753.3886-1.9246.3157-1.53.2853-1.9004.17-.6314-.0121-.0425-.1397.0182-1.4328 1.9672-2.1796 2.9446-1.7243 1.8456-.4128.164-.7164-.3704.0667-.6618.4008-.5889 2.386-3.0357 1.4389-1.882.929-1.0868-.0062-.1579h-.0546l-6.3385 4.1164-1.1293.1457-.4857-.4554.0608-.7467.2307-.2429 1.9064-1.3114Z";

export const AGENT_TOOLS: AgentTool[] = [
  { id: "claude-code", name: "Claude Code", icon: CLAUDE_ICON },
  {
    id: "cursor",
    name: "Cursor",
    icon: "M11.503.131 1.891 5.678a.84.84 0 0 0-.42.726v11.188c0 .3.162.575.42.724l9.609 5.55a1 1 0 0 0 .998 0l9.61-5.55a.84.84 0 0 0 .42-.724V6.404a.84.84 0 0 0-.42-.726L12.497.131a1.01 1.01 0 0 0-.996 0M2.657 6.338h18.55c.263 0 .43.287.297.515L12.23 22.918c-.062.107-.229.064-.229-.06V12.335a.59.59 0 0 0-.295-.51l-9.11-5.257c-.109-.063-.064-.23.061-.23",
  },
  {
    id: "vscode",
    name: "VS Code",
    // Simple Icons, CC0.
    icon: "M23.15 2.587L18.21.21a1.494 1.494 0 0 0-1.705.29l-9.46 8.63-4.12-3.128a.999.999 0 0 0-1.276.057L.327 7.261A1 1 0 0 0 .326 8.74L3.899 12 .326 15.26a1 1 0 0 0 .001 1.479L1.65 17.94a.999.999 0 0 0 1.276.057l4.12-3.128 9.46 8.63a1.492 1.492 0 0 0 1.704.29l4.942-2.377A1.5 1.5 0 0 0 24 20.06V3.939a1.5 1.5 0 0 0-.85-1.352zm-5.146 14.861L10.826 12l7.178-5.448v10.896z",
  },
  {
    id: "codex",
    name: "Codex",
    evenOdd: true,
    icon: "M8.086.457a6.105 6.105 0 013.046-.415c1.333.153 2.521.72 3.564 1.7a.117.117 0 00.107.029c1.408-.346 2.762-.224 4.061.366l.063.03.154.076c1.357.703 2.33 1.77 2.918 3.198.278.679.418 1.388.421 2.126a5.655 5.655 0 01-.18 1.631.167.167 0 00.04.155 5.982 5.982 0 011.578 2.891c.385 1.901-.01 3.615-1.183 5.14l-.182.22a6.063 6.063 0 01-2.934 1.851.162.162 0 00-.108.102c-.255.736-.511 1.364-.987 1.992-1.199 1.582-2.962 2.462-4.948 2.451-1.583-.008-2.986-.587-4.21-1.736a.145.145 0 00-.14-.032c-.518.167-1.04.191-1.604.185a5.924 5.924 0 01-2.595-.622 6.058 6.058 0 01-2.146-1.781c-.203-.269-.404-.522-.551-.821a7.74 7.74 0 01-.495-1.283 6.11 6.11 0 01-.017-3.064.166.166 0 00.008-.074.115.115 0 00-.037-.064 5.958 5.958 0 01-1.38-2.202 5.196 5.196 0 01-.333-1.589 6.915 6.915 0 01.188-2.132c.45-1.484 1.309-2.648 2.577-3.493.282-.188.55-.334.802-.438.286-.12.573-.22.861-.304a.129.129 0 00.087-.087A6.016 6.016 0 015.635 2.31C6.315 1.464 7.132.846 8.086.457zm-.804 7.85a.848.848 0 00-1.473.842l1.694 2.965-1.688 2.848a.849.849 0 001.46.864l1.94-3.272a.849.849 0 00.007-.854l-1.94-3.393zm5.446 6.24a.849.849 0 000 1.695h4.848a.849.849 0 000-1.696h-4.848z",
  },
  {
    id: "opencode",
    name: "OpenCode",
    evenOdd: true,
    icon: "M22 24H2V0h20zM17 4.8H7v14.4h10z",
  },
  { id: "claude-app", name: "Claude app", icon: CLAUDE_ICON },
  { id: "other", name: "Other", icon: null },
];

export type AgentStep1 =
  | { kind: "copy"; title: string; value: string; action: string; command: boolean; note: string }
  | { kind: "link"; label: string; href: string; note: string };

export type AgentSetup = {
  step1: AgentStep1;
  approve: string;
  prompt: string | null;
  promptApprove: string;
  promptTitle: string;
};

const PROMPT_START = "Connect yourself to Traceway with read-only access for all folders.\nCheck existing MCP servers first. Reuse a matching URL in this scope. Otherwise use traceway if free or pick an unused name such as traceway-read. Preserve all existing settings. Use the chosen name throughout. Keep secrets and sign-in links out of chat.";
const PROMPT_END = "After I approve, call list_projects on that server and tell me the project names. If a restart is needed, tell me how to resume verification. Install nothing else.";

export function agentSetup(id: AgentToolId, mcpUrl: string): AgentSetup {
  const followAgent = "Follow your agent’s instructions, then approve in your browser.";
  const approve = "Check for read-only access and approve in your browser. Select Finish in browser if shown.";
  const existing = "Already have `traceway`? Reuse it for the same URL. For a different URL, keep it and choose a free name.";
  const prompt = (steps: string) => [PROMPT_START, steps, PROMPT_END].join("\n");
  const terminal = (value: string, login: string, steps: string, tool: string): AgentSetup => ({
    step1: {
      kind: "copy", title: "Run in a terminal to add a new server", value, action: "Copy command", command: true,
      note: (id === "opencode" ? "On OpenCode 1.x, omit `--global` before running the command. " : "") +
        "Already have `traceway`? If the URL matches, run only `" + login + "`. If it differs, use a new name in every step.",
    },
    approve: id === "codex" ? "If sign-in doesn’t start, run `" + login + "`. Approve read-only access in your browser and select Finish in browser if shown." : approve,
    prompt: prompt(steps),
    promptApprove: followAgent,
    promptTitle: `Paste into ${tool}`,
  });
  switch (id) {
    case "claude-code": {
      const { add, login, connect } = claudeCodeCommands(mcpUrl);
      return terminal(connect, login, "Only for a new server, substitute the chosen name in this command and run it.\n" + add + "\nAsk me to open /mcp in Claude Code, select that server and choose Authenticate.", "Claude Code");
    }
    case "codex": {
      const add = `codex mcp add traceway --url "${mcpUrl}"`;
      return terminal(add, "codex mcp login traceway", "Only for a new server, substitute the chosen name in this command and run it.\n" + add + "\nIf sign-in does not start, run codex mcp login <name> with the chosen name.", "Codex");
    }
    case "cursor": {
      const config = btoa(JSON.stringify({ url: mcpUrl }));
      const entry = JSON.stringify({ mcpServers: { traceway: { url: mcpUrl } } }, null, 2);
      return {
        step1: {
          kind: "link",
          label: "Add to Cursor",
          href: `cursor://anysphere.cursor-deeplink/mcp/install?name=traceway&config=${encodeURIComponent(config)}`,
          note: existing,
        },
        approve: "Sign in to Cursor and confirm the installation. In Customize (or Cursor Settings → MCP), enable the server and select Connect. Approve in your browser.",
        prompt: prompt("If needed, merge this entry under the chosen name into ~/.cursor/mcp.json.\n" + entry + "\nAsk me to enable that server and choose Connect in Customize (or Cursor Settings → MCP)."),
        promptApprove: followAgent,
        promptTitle: "Paste into Cursor",
      };
    }
    case "vscode":
      return {
        step1: {
          kind: "link",
          label: "Add to VS Code",
          href: `vscode:mcp/install?${encodeURIComponent(JSON.stringify({ name: "traceway", type: "http", url: mcpUrl }))}`,
          note: existing,
        },
        approve: "Select Install in the preview, then Allow and approve in your browser. If needed, open MCP: List Servers in the Command Palette, select the local server and choose Start Server.",
        prompt: prompt("If needed, add an HTTP server at " + mcpUrl + " under the chosen name in the servers map in the mcp.json of my VS Code user profile.\nAsk me to run MCP: List Servers in the Command Palette, select that server, choose Start Server and allow sign-in."),
        promptApprove: followAgent,
        promptTitle: "Paste into VS Code",
      };
    case "opencode": {
      const add = `opencode mcp add traceway --global --url "${mcpUrl}"`;
      const login = "opencode mcp auth traceway";
      return terminal(`${add} && ${login}`, login, "Only for a new server, check opencode --version and run this command with the chosen name. Omit --global on 1.x and keep it on 2.x.\n" + add + "\nAsk me to run opencode mcp auth <name> in a terminal with the chosen name.", "OpenCode");
    }
    case "claude-app":
      return {
        step1: {
          kind: "copy", title: "Connector URL", value: mcpUrl, action: "Copy URL", command: false,
          note: "In Claude, choose Connectors → Add → Custom → Web. Enter a URL Claude can reach, then choose Sign in now and Register automatically. This applies to your whole account.",
        },
        approve: "Select Connect, then approve in your browser.",
        prompt: null,
        promptApprove: followAgent,
        promptTitle: "",
      };
    case "other":
      return {
        step1: {
          kind: "copy", title: "MCP server URL", value: mcpUrl, action: "Copy URL", command: false,
          note: "Use Streamable HTTP and OAuth with automatic client registration or a registered client ID.",
        },
        approve: "Select Connect or Sign in, then approve in your browser.",
        prompt: prompt("If needed, add a Streamable HTTP MCP server at " + mcpUrl + " with OAuth and automatic client registration. If registration is unavailable, ask for a registered client ID.\nTell me how to sign in to that server."),
        promptApprove: followAgent,
        promptTitle: "Paste into your agent",
      };
  }
}
