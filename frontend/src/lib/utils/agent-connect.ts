import { normalizeBaseUrl } from '$lib/utils/connection-string';
import { skillAgentById } from '$lib/utils/skill-agents';
import * as m from '$lib/paraglide/messages';

export type AgentToolId = 'claude-code' | 'cursor' | 'vscode' | 'codex' | 'claude-app' | 'other';

export const AGENT_TOOL_IDS: AgentToolId[] = [
	'claude-code',
	'cursor',
	'vscode',
	'codex',
	'claude-app',
	'other'
];

const TOOL_STORAGE_KEY = 'traceway_agent_tool';

// Where the two pickers name the same tool they share one choice, so the setup prompt and the
// connect dialog always show the tool the user last picked in either.
const SKILL_AGENT_TOOLS: Record<string, AgentToolId> = {
	claude: 'claude-code',
	codex: 'codex',
	cursor: 'cursor'
};

export function skillAgentForTool(tool: AgentToolId): string | null {
	return Object.keys(SKILL_AGENT_TOOLS).find((id) => SKILL_AGENT_TOOLS[id] === tool) ?? null;
}

export function readAgentTool(skillAgentId: string): AgentToolId {
	let saved: AgentToolId | null = null;
	try {
		const stored = localStorage.getItem(TOOL_STORAGE_KEY);
		if (AGENT_TOOL_IDS.includes(stored as AgentToolId)) saved = stored as AgentToolId;
	} catch {
		// storage can be blocked; fall back to the skill agent
	}
	const shared = SKILL_AGENT_TOOLS[skillAgentId];
	if (saved && !skillAgentForTool(saved)) return saved;
	return shared ?? saved ?? 'claude-code';
}

export function saveAgentTool(tool: AgentToolId) {
	try {
		localStorage.setItem(TOOL_STORAGE_KEY, tool);
	} catch {
		// the choice still holds for this page
	}
}

// Simple Icons, CC0.
const VSCODE_ICON =
	'M23.15 2.587L18.21.21a1.494 1.494 0 0 0-1.705.29l-9.46 8.63-4.12-3.128a.999.999 0 0 0-1.276.057L.327 7.261A1 1 0 0 0 .326 8.74L3.899 12 .326 15.26a1 1 0 0 0 .001 1.479L1.65 17.94a.999.999 0 0 0 1.276.057l4.12-3.128 9.46 8.63a1.492 1.492 0 0 0 1.704.29l4.942-2.377A1.5 1.5 0 0 0 24 20.06V3.939a1.5 1.5 0 0 0-.85-1.352zm-5.146 14.861L10.826 12l7.178-5.448v10.896z';

/** The tool's logo as one 24x24 path, or null for the generic "Other" entry. */
export function agentToolIcon(tool: AgentToolId): { path: string; evenOdd?: boolean } | null {
	switch (tool) {
		case 'claude-code':
		case 'claude-app':
			return { path: skillAgentById('claude').iconPath };
		case 'cursor':
			return { path: skillAgentById('cursor').iconPath };
		case 'codex': {
			const codex = skillAgentById('codex');
			return { path: codex.iconPath, evenOdd: codex.iconEvenOdd };
		}
		case 'vscode':
			return { path: VSCODE_ICON };
		case 'other':
			return null;
	}
}

export function agentToolLabel(tool: AgentToolId): string {
	switch (tool) {
		case 'claude-code':
			return 'Claude Code';
		case 'cursor':
			return 'Cursor';
		case 'vscode':
			return 'VS Code';
		case 'codex':
			return 'Codex';
		case 'claude-app':
			return m.conn_agent_tool_claude_app();
		case 'other':
			return m.conn_agent_tool_other();
	}
}

/** The instance's MCP endpoint: its base URL without credentials, query or fragment, plus /mcp. */
export function agentMcpUrl(backendUrl: string | null | undefined, fallbackOrigin: string): string {
	const base = normalizeBaseUrl(backendUrl) ?? fallbackOrigin;
	const { origin, pathname } = new URL(base);
	return (pathname === '/' ? origin : origin + pathname.replace(/\/+$/, '')) + '/mcp';
}

export function claudeCodeCommand(mcpUrl: string): string {
	return `claude mcp add --transport http traceway ${mcpUrl}`;
}

export function codexCommand(mcpUrl: string): string {
	return `codex mcp add traceway --url ${mcpUrl}`;
}

export function cursorConfig(mcpUrl: string): string {
	return JSON.stringify({ mcpServers: { traceway: { url: mcpUrl } } });
}

export function cursorInstallLink(mcpUrl: string): string {
	const config = btoa(JSON.stringify({ url: mcpUrl }));
	return `cursor://anysphere.cursor-deeplink/mcp/install?name=traceway&config=${encodeURIComponent(config)}`;
}

export function vscodeInstallLink(mcpUrl: string): string {
	const server = { name: 'traceway', type: 'http', url: mcpUrl };
	return `vscode:mcp/install?${encodeURIComponent(JSON.stringify(server))}`;
}

/** A prompt that carries everything the agent needs, so it has nothing to fetch. */
export function agentPrompt(tool: AgentToolId, mcpUrl: string): string | null {
	switch (tool) {
		case 'claude-code':
			return m.conn_agent_prompt_claude_code({ command: claudeCodeCommand(mcpUrl) });
		case 'cursor':
			return m.conn_agent_prompt_cursor({ config: cursorConfig(mcpUrl) });
		case 'vscode':
			return m.conn_agent_prompt_vscode({ url: mcpUrl });
		case 'codex':
			return m.conn_agent_prompt_codex({ command: codexCommand(mcpUrl) });
		case 'claude-app':
			return null;
		case 'other':
			return m.conn_agent_prompt_other({ url: mcpUrl });
	}
}

export type AgentConnection = {
	id: string;
	clientId: string;
	clientName: string;
	scope: string;
	lastActiveAt: string;
};

const FIRST_PARTY_CLIENTS: Record<string, string> = {
	'traceway-cli': 'Traceway CLI',
	'traceway-cli-write': 'Traceway CLI',
	'traceway-mcp': 'Traceway MCP'
};

export function agentConnectionName(connection: AgentConnection): string {
	return (
		connection.clientName.trim() ||
		FIRST_PARTY_CLIENTS[connection.clientId] ||
		m.conn_agent_unknown_client()
	);
}

/** The connections that were not there when the card first loaded, newest first. */
export function newAgentConnections(
	known: ReadonlySet<string>,
	current: AgentConnection[]
): AgentConnection[] {
	return current
		.filter((c) => !known.has(c.id))
		.sort((a, b) => b.lastActiveAt.localeCompare(a.lastActiveAt));
}
