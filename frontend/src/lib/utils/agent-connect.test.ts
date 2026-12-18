import { describe, expect, it } from 'vitest';
import {
	agentConnectionName,
	agentMcpUrl,
	agentPrompt,
	cursorInstallLink,
	newAgentConnections,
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

describe('agentPrompt', () => {
	const url = 'https://traceway.example.org/team/mcp';

	it.each(['claude-code', 'cursor', 'vscode', 'codex', 'other'] as const)(
		'is complete for %s: read-only, the read endpoint and a check',
		(tool) => {
			const prompt = agentPrompt(tool, url)!;
			expect(prompt).toContain(url);
			expect(prompt).toContain('read-only');
			expect(prompt).toContain('list_projects');
			expect(prompt).not.toMatch(/\/mcp\/write|llm\.txt|https?:\/\/tracewayapp\.com/);
		}
	);

	it('has none for the Claude app, which takes the URL in its settings', () => {
		expect(agentPrompt('claude-app', url)).toBeNull();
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

	it('falls back to the saved tool, then Claude Code, when the skill agent has no match', () => {
		localStorage.removeItem('traceway_agent_tool');
		expect(readAgentTool('opencode')).toBe('claude-code');
		localStorage.setItem('traceway_agent_tool', 'cursor');
		expect(readAgentTool('opencode')).toBe('cursor');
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

	it('reports only families that were not there before, newest first', () => {
		const fresh = newAgentConnections(new Set(['old']), [
			connection('old', { lastActiveAt: '2026-12-18T12:00:00Z' }),
			connection('first', { lastActiveAt: '2026-12-18T10:00:00Z' }),
			connection('second', { lastActiveAt: '2026-12-18T11:00:00Z' })
		]);
		expect(fresh.map((c) => c.id)).toEqual(['second', 'first']);
	});
});
