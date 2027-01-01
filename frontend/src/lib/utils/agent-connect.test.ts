import { describe, expect, it } from 'vitest';
import {
	AGENT_TOOL_IDS,
	agentConnectionName,
	agentConnectionTool,
	agentMcpUrl,
	agentProjectMcpUrl,
	agentSetup,
	cursorInstallLink,
	readAgentTool,
	vscodeInstallLink,
	type AgentConnection
} from './agent-connect';

const connection = (id: string, overrides: Partial<AgentConnection> = {}): AgentConnection => ({
	id,
	clientId: 'dcr-' + id,
	clientName: '',
	scope: 'traceway:read',
	lastActiveAt: '2026-12-18T10:00:00Z',
	...overrides
});

describe('agentMcpUrl', () => {
	it('keeps the port and path prefix and drops credentials, the API path, query and fragment', () => {
		expect(
			agentMcpUrl(
				'https://user:secret@traceway.example.org:8443/team/traceway/api/report/?key=x#frag',
				'https://unused.example'
			)
		).toBe('https://traceway.example.org:8443/team/traceway/mcp');
	});

	it('falls back to the page origin when there is no project', () => {
		expect(agentMcpUrl(undefined, 'https://cloud.tracewayapp.com')).toBe(
			'https://cloud.tracewayapp.com/mcp'
		);
	});
});

describe('install links', () => {
	it('gives Cursor the server URL as base64 JSON', () => {
		const link = new URL(cursorInstallLink('https://cloud.tracewayapp.com/mcp'));
		expect(link.protocol).toBe('cursor:');
		expect(link.searchParams.get('name')).toBe('traceway');
		expect(JSON.parse(atob(link.searchParams.get('config')!))).toEqual({
			url: 'https://cloud.tracewayapp.com/mcp'
		});
	});

	it('gives VS Code an HTTP server named traceway', () => {
		const link = vscodeInstallLink('https://cloud.tracewayapp.com/mcp');
		expect(link.startsWith('vscode:mcp/install?')).toBe(true);
		expect(JSON.parse(decodeURIComponent(link.slice('vscode:mcp/install?'.length)))).toEqual({
			name: 'traceway',
			type: 'http',
			url: 'https://cloud.tracewayapp.com/mcp'
		});
	});
});

describe('agentSetup', () => {
	const url = 'https://traceway.example.org/team/mcp';
	const folderUrl = agentProjectMcpUrl(url, 'p-1');

	it.each(AGENT_TOOL_IDS)('gives %s the read endpoint, both ways and in both scopes', (tool) => {
		for (const [address, project] of [
			[url, undefined],
			[folderUrl, 'Shop']
		] as const) {
			const setup = agentSetup(tool, address, project);
			const target = setup.code ?? decodeURIComponent(setup.link!.href);
			if (tool === 'cursor' && setup.link) {
				expect(atob(new URL(setup.link.href).searchParams.get('config')!)).toContain(address);
			} else {
				expect(target).toContain(address);
			}
			expect(setup.prompt).toContain(address);
			expect(setup.prompt).toContain('read-only');
			expect(setup.prompt).toContain('Check existing MCP servers first');
			expect(setup.prompt.indexOf('Check existing MCP servers first')).toBeLessThan(
				setup.prompt.indexOf(address)
			);
			expect(setup.prompt).toContain('Reuse a matching URL');
			expect(setup.prompt).toContain('unused name');
			expect(setup.prompt).toContain('Use the chosen name throughout');
			expect(setup.prompt).toContain('list_projects');
			expect(setup.prompt + target).not.toMatch(/\/mcp\/write|llm\.txt/);
			expect(setup.title.includes('Shop code folder')).toBe(project !== undefined);
		}
	});

	it('keeps global commands and sign-in instructions consistent on a second setup', () => {
		for (const [tool, login] of [
			['claude-code', 'claude mcp login traceway'],
			['codex', 'codex mcp login traceway'],
			['opencode', 'opencode mcp auth traceway']
		] as const) {
			const setup = agentSetup(tool, url);
			expect(setup.hint).toContain(login);
			expect(setup.prompt).not.toContain(login);
			if (tool !== 'claude-code') {
				const nameTemplate = login.replace('traceway', '<name>');
				expect(setup.prompt).toContain(nameTemplate);
				expect(agentSetup(tool, folderUrl, 'Shop').prompt).toContain(nameTemplate);
			}
		}
		const openCode = agentSetup('opencode', url);
		expect(openCode.code).toContain(' --global ');
		expect(openCode.hint).toContain('1.x');
		expect(openCode.prompt).toContain('Omit --global on 1.x');
	});

	it('explains which prompts to expect in the editors and the Claude app', () => {
		expect(agentSetup('cursor', url).approve).toContain('Customize');
		expect(agentSetup('cursor', folderUrl, 'Shop').approve).not.toContain('installation');
		expect(agentSetup('vscode', url).approve).toMatch(/Install.*Allow/);
		expect(agentSetup('vscode', folderUrl, 'Shop').approve).toMatch(
			/trusted workspace.*List Servers.*Start Server/
		);
		expect(agentSetup('other', url).note).toContain('Connectors → Add → Custom → Web');
		expect(agentSetup('other', folderUrl, 'Shop').note).toContain('account-wide');
	});

	it('quotes the address in commands, which a shell would otherwise expand at the ?', () => {
		expect(agentSetup('claude-code', folderUrl, 'Shop').code).toContain(`"${folderUrl}"`);
	});

	it('writes valid configuration files for one folder', () => {
		expect(JSON.parse(agentSetup('vscode', folderUrl, 'Shop').code!)).toEqual({
			servers: { traceway: { type: 'http', url: folderUrl } }
		});
		expect(JSON.parse(agentSetup('opencode', folderUrl, 'Shop').code!).mcp).toEqual({
			traceway: { type: 'remote', url: folderUrl }
		});
		expect(agentSetup('codex', folderUrl, 'Shop').code).toBe(
			`[mcp_servers.traceway]\nurl = "${folderUrl}"`
		);
	});
});

describe('readAgentTool', () => {
	it('follows the skill picker for the tools both pickers list', () => {
		localStorage.setItem('traceway_agent_tool', 'cursor');
		expect(readAgentTool('codex')).toBe('codex');
	});

	it('keeps a tool only the connect picker lists', () => {
		localStorage.setItem('traceway_agent_tool', 'vscode');
		expect(readAgentTool('codex')).toBe('vscode');
	});

	it('ignores a saved tool that is no longer offered', () => {
		localStorage.setItem('traceway_agent_tool', 'claude-app');
		expect(readAgentTool('unknown')).toBe('claude-code');
	});

	it('falls back to the saved tool, then Claude Code, when the skill agent has no match', () => {
		localStorage.removeItem('traceway_agent_tool');
		expect(readAgentTool('unknown')).toBe('claude-code');
		localStorage.setItem('traceway_agent_tool', 'cursor');
		expect(readAgentTool('unknown')).toBe('cursor');
	});
});

describe('connections', () => {
	it('names a client by its registration, then the first-party CLI, then a fallback', () => {
		expect(agentConnectionName(connection('a', { clientName: 'Claude Code' }))).toBe('Claude Code');
		expect(agentConnectionName(connection('b', { clientId: 'traceway-cli-write' }))).toBe(
			'Traceway CLI'
		);
		expect(agentConnectionName(connection('c'))).toBe('MCP client');
	});

	it('recognizes the tool behind a connection for its logo', () => {
		const tool = (clientName: string) => agentConnectionTool(connection('a', { clientName }));
		expect(tool('Claude Code (traceway)')).toBe('claude-code');
		expect(tool('Visual Studio Code')).toBe('vscode');
		expect(tool('opencode')).toBe('opencode');
		expect(tool('Some MCP client')).toBeNull();
	});
});
