import { normalizeBaseUrl } from '$lib/utils/connection-string';
import { skillAgentById } from '$lib/utils/skill-agents';
import * as m from '$lib/paraglide/messages';

export type AgentToolId = 'claude-code' | 'codex' | 'cursor' | 'vscode' | 'opencode' | 'other';

export const AGENT_TOOL_IDS: AgentToolId[] = [
	'claude-code',
	'codex',
	'cursor',
	'vscode',
	'opencode',
	'other'
];

const TOOL_STORAGE_KEY = 'traceway_agent_tool';

// Where the two pickers name the same tool they share one choice, so the setup prompt and the
// connect dialog always show the tool the user last picked in either.
const SKILL_AGENT_TOOLS: Record<string, AgentToolId> = {
	claude: 'claude-code',
	codex: 'codex',
	cursor: 'cursor',
	opencode: 'opencode'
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
			return { path: skillAgentById('claude').iconPath };
		case 'cursor':
			return { path: skillAgentById('cursor').iconPath };
		case 'codex': {
			const codex = skillAgentById('codex');
			return { path: codex.iconPath, evenOdd: codex.iconEvenOdd };
		}
		case 'opencode':
			return { path: skillAgentById('opencode').iconPath, evenOdd: true };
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
		case 'opencode':
			return 'OpenCode';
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

/** The same server, answering for one project unless the agent names another. */
export function agentProjectMcpUrl(mcpUrl: string, projectId: string): string {
	return `${mcpUrl}?project=${encodeURIComponent(projectId)}`;
}

export function cursorInstallLink(mcpUrl: string): string {
	const config = btoa(JSON.stringify({ url: mcpUrl }));
	return `cursor://anysphere.cursor-deeplink/mcp/install?name=traceway&config=${encodeURIComponent(config)}`;
}

export function vscodeInstallLink(mcpUrl: string): string {
	const server = { name: 'traceway', type: 'http', url: mcpUrl };
	return `vscode:mcp/install?${encodeURIComponent(JSON.stringify(server))}`;
}

export type AgentSetup = {
	// Words in backticks in any of these texts are shown as code.
	title: string;
	code?: string;
	copyLabel?: string;
	link?: { href: string; label: string };
	hint: string;
	approve: string;
	note?: string;
	/** Carries everything the agent needs to set itself up, so it has nothing to fetch. */
	prompt: string;
};

const json = (value: unknown) => JSON.stringify(value, null, 2);

/** How to add the server for every folder, or with a project named only in that project's code folder. */
export function agentSetup(tool: AgentToolId, mcpUrl: string, folderProject?: string): AgentSetup {
	const project = folderProject ?? '';
	const inFolder = folderProject !== undefined;
	const button = m.auth_oauth_finish_in_browser();
	const prompt = (steps: string) =>
		[
			inFolder ? m.conn_agent_prompt_folder() : m.conn_agent_prompt_global(),
			m.conn_agent_prompt_check(),
			steps,
			m.conn_agent_prompt_verify()
		].join('\n');
	const terminal = (code: string, login: string, steps: string, note?: string): AgentSetup => ({
		title: inFolder ? m.conn_agent_add_terminal_folder({ project }) : m.conn_agent_add_terminal(),
		code,
		copyLabel: m.conn_agent_copy_command(),
		hint: [
			tool === 'opencode' && m.conn_agent_opencode_version(),
			m.conn_agent_reconnect({ login })
		]
			.filter(Boolean)
			.join(' '),
		approve:
			tool === 'codex'
				? m.conn_agent_approve_codex({ button, login })
				: m.conn_agent_approve_browser({ button }),
		note,
		prompt: prompt(steps)
	});
	const file = (
		path: string,
		code: string,
		approve: string,
		steps: string,
		note?: string
	): AgentSetup => ({
		title: m.conn_agent_add_file_folder({ file: path, project }),
		code,
		copyLabel: m.setup_copy(),
		hint: m.conn_agent_merge(),
		approve,
		note: note ?? m.conn_agent_folder_share(),
		prompt: prompt(steps)
	});

	switch (tool) {
		case 'claude-code': {
			const add = `claude mcp add --transport http ${inFolder ? '' : '--scope user '}traceway "${mcpUrl}"`;
			const login = 'claude mcp login traceway';
			return terminal(
				`${add} && ${login}`,
				login,
				m.conn_agent_prompt_claude_code({ command: add }),
				inFolder ? m.conn_agent_folder_share_claude() : undefined
			);
		}
		case 'codex': {
			const login = 'codex mcp login traceway';
			if (!inFolder) {
				const add = `codex mcp add traceway --url "${mcpUrl}"`;
				return terminal(add, login, m.conn_agent_prompt_codex({ command: add }));
			}
			const path = '.codex/config.toml';
			const code = `[mcp_servers.traceway]\nurl = "${mcpUrl}"`;
			return file(
				path,
				code,
				m.conn_agent_approve_run({ command: login, button }),
				m.conn_agent_prompt_codex_file({ file: path, config: code }),
				m.conn_agent_folder_share_codex()
			);
		}
		case 'opencode': {
			const login = 'opencode mcp auth traceway';
			if (!inFolder) {
				const add = `opencode mcp add traceway --global --url "${mcpUrl}"`;
				return terminal(
					`${add} && ${login}`,
					login,
					m.conn_agent_prompt_opencode({ command: add })
				);
			}
			const path = 'opencode.json';
			const code = json({
				$schema: 'https://opencode.ai/config.json',
				mcp: { traceway: { type: 'remote', url: mcpUrl } }
			});
			return file(
				path,
				code,
				m.conn_agent_approve_run({ command: login, button }),
				m.conn_agent_prompt_opencode_file({ file: path, config: code }),
				m.conn_agent_folder_share_opencode()
			);
		}
		case 'cursor': {
			const code = json({ mcpServers: { traceway: { url: mcpUrl } } });
			const path = inFolder ? '.cursor/mcp.json' : '~/.cursor/mcp.json';
			const approve = m.conn_agent_approve_cursor();
			const steps = m.conn_agent_prompt_cursor({ file: path, config: code });
			if (inFolder) return file(path, code, m.conn_agent_approve_cursor_folder(), steps);
			return {
				title: m.conn_agent_add_to({ tool: 'Cursor' }),
				link: { href: cursorInstallLink(mcpUrl), label: m.conn_agent_cursor_button() },
				hint: m.conn_agent_existing(),
				approve,
				prompt: prompt(steps)
			};
		}
		case 'vscode': {
			const path = '.vscode/mcp.json';
			const steps = m.conn_agent_prompt_vscode({
				url: mcpUrl,
				file: inFolder ? path : m.conn_agent_vscode_user_file()
			});
			if (inFolder) {
				const code = json({ servers: { traceway: { type: 'http', url: mcpUrl } } });
				return file(path, code, m.conn_agent_approve_vscode_folder(), steps);
			}
			return {
				title: m.conn_agent_add_to({ tool: 'VS Code' }),
				link: { href: vscodeInstallLink(mcpUrl), label: m.conn_agent_vscode_button() },
				hint: m.conn_agent_existing(),
				approve: m.conn_agent_approve_vscode(),
				prompt: prompt(steps)
			};
		}
		case 'other':
			return {
				title: inFolder ? m.conn_agent_add_other_folder({ project }) : m.conn_agent_add_other(),
				code: mcpUrl,
				copyLabel: m.conn_agent_copy_url(),
				hint: m.conn_agent_other_desc(),
				approve: m.conn_agent_approve_other(),
				note: inFolder ? m.conn_agent_other_folder() : m.conn_agent_claude_app(),
				prompt: prompt(m.conn_agent_prompt_other({ url: mcpUrl }))
			};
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

/** The tool a connection came from, for its logo, or null when it is none of ours. */
export function agentConnectionTool(connection: AgentConnection): AgentToolId | null {
	const name = connection.clientName.toLowerCase();
	if (name.includes('visual studio')) return 'vscode';
	return (
		AGENT_TOOL_IDS.find(
			(id) => id !== 'other' && name.includes(agentToolLabel(id).toLowerCase())
		) ?? null
	);
}
