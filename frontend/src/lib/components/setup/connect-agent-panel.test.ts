import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { AgentConnection } from '$lib/utils/agent-connect';

const writeText = vi.fn<(text: string) => Promise<void>>();
const get = vi.fn<(path: string) => Promise<AgentConnection[]>>();
vi.mock('$lib/api', () => ({ api: { get: (path: string) => get(path) } }));

import { projectsState, type Project } from '$lib/state/projects.svelte';
import ConnectAgentPanel from './connect-agent-panel.svelte';
import { skillAgentState } from '$lib/state/skill-agent.svelte';

const claude: AgentConnection = {
	id: 'fam-1',
	clientId: 'dcr-1',
	clientName: 'Claude Code',
	scope: 'traceway:read',
	lastActiveAt: '2026-12-18T10:00:00Z'
};

beforeEach(() => {
	vi.useFakeTimers();
	localStorage.clear();
	skillAgentState.select('claude');
	Element.prototype.scrollIntoView ??= () => {};
	get.mockReset();
	writeText.mockReset().mockResolvedValue(undefined);
	Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
});

afterEach(() => {
	cleanup();
	vi.useRealTimers();
	Reflect.deleteProperty(navigator, 'clipboard');
	projectsState.setProjects([]);
});

it('shows the instance MCP URL without the project credentials', () => {
	get.mockResolvedValue([]);
	projectsState.setProjects([
		{
			id: 'project-id',
			framework: 'react',
			token: 'project-secret',
			sourceMapToken: 'upload-secret',
			backendUrl: 'https://user:secret@traceway.example.org:8443/team/api/report'
		} as Project
	]);
	const { container } = render(ConnectAgentPanel);
	const card = container;
	expect(card.textContent).toContain(
		'claude mcp add --transport http traceway https://traceway.example.org:8443/team/mcp'
	);
	expect(card.textContent).not.toMatch(/secret|project-id/);
});

it('numbers only setup and authentication, keeping /mcp second for both Claude Code methods', async () => {
	get.mockResolvedValue([]);
	render(ConnectAgentPanel);

	const steps = screen.getAllByRole('listitem');
	expect(steps).toHaveLength(2);
	const [setup, approval] = steps;
	expect(within(setup).getByText('1')).toBeTruthy();
	expect(within(setup).getByTitle('Copy command')).toBeTruthy();
	expect(within(approval).getByText('2')).toBeTruthy();
	expect(within(approval).getByText('/mcp')).toBeTruthy();
	expect(approval.textContent).toContain('Authenticate');
	expect(screen.getByRole('list').contains(screen.getByRole('status'))).toBe(false);

	await fireEvent.click(screen.getByRole('button', { name: 'Use a prompt instead' }));
	expect(within(setup).getByTitle('Copy prompt')).toBeTruthy();
	expect(within(approval).getByText('/mcp')).toBeTruthy();
	expect(approval.textContent).toContain('Authenticate');
});

it('turns green when a new sign-in appears, naming the tool and its access', async () => {
	get.mockResolvedValueOnce([]).mockResolvedValue([claude]);
	const onConnections = vi.fn();
	render(ConnectAgentPanel, { onConnections });
	const status = screen.getByRole('status');
	await vi.advanceTimersByTimeAsync(0);
	expect(status.textContent).toContain('Waiting for connection');

	await vi.advanceTimersByTimeAsync(3000);
	expect(status.textContent).toContain('Connected: Claude Code');
	expect(status.textContent).toContain('read-only');
	expect(get).toHaveBeenCalledWith('/me/agent-connections');
	expect(onConnections).toHaveBeenLastCalledWith([claude]);
});

it('lists agents that were already connected without calling them new', async () => {
	get.mockResolvedValue([claude]);
	render(ConnectAgentPanel);
	await vi.advanceTimersByTimeAsync(3000);
	const status = screen.getByRole('status');
	expect(status.textContent).toContain('Waiting for connection');
	expect(status.textContent).toContain('Already connected: Claude Code');
});

it('switches tools from the dropdown and shares the choice with the skill picker', async () => {
	get.mockResolvedValue([]);
	render(ConnectAgentPanel);
	await fireEvent.keyDown(screen.getByRole('button', { name: 'Coding tool' }), {
		key: 'ArrowDown'
	});
	await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Cursor' }), {
		pointerType: 'mouse'
	});
	const [setup, approval] = screen.getAllByRole('listitem');
	const add = await within(setup).findByRole('link', { name: 'Add to Cursor' });
	expect(approval.textContent).toContain('Cursor Settings');
	expect(approval.textContent).not.toContain('/mcp');
	expect(add.getAttribute('href')).toMatch(
		/^cursor:\/\/anysphere\.cursor-deeplink\/mcp\/install\?/
	);
	expect(localStorage.getItem('traceway_agent_tool')).toBe('cursor');
	expect(skillAgentState.id).toBe('cursor');

	cleanup();
	render(ConnectAgentPanel);
	expect(screen.getByRole('link', { name: 'Add to Cursor' })).toBeTruthy();
});

it('selects the prompt when the clipboard refuses it', async () => {
	get.mockResolvedValue([]);
	writeText.mockRejectedValue(new DOMException('Denied', 'NotAllowedError'));
	render(ConnectAgentPanel);
	await fireEvent.click(screen.getByRole('button', { name: /use a prompt instead/i }));
	await fireEvent.click(screen.getByTitle('Copy prompt'));
	await vi.advanceTimersByTimeAsync(0);

	const field = screen.getByRole<HTMLTextAreaElement>('textbox');
	expect(field.value).toContain('claude mcp add --transport http traceway');
	expect(document.activeElement).toBe(field);
	expect(field.selectionEnd).toBe(field.value.length);
});

it('shows a single method and copies the command unchanged across line breaks', async () => {
	get.mockResolvedValue([]);
	const { container } = render(ConnectAgentPanel);
	const command = 'claude mcp add --transport http traceway ' + window.location.origin + '/mcp';
	expect(container.querySelector('code')?.textContent).toBe(command);
	const scope = container.querySelector('details')!;
	expect(scope.open).toBe(false);
	expect(scope.querySelector('summary')?.textContent).toContain(
		'Read-only in all your organizations'
	);
	await fireEvent.click(screen.getByTitle('Copy command'));
	expect(writeText).toHaveBeenLastCalledWith(command);

	await fireEvent.click(screen.getByRole('button', { name: 'Use a prompt instead' }));
	expect(screen.queryByTitle('Copy command')).toBeNull();
	await fireEvent.click(screen.getByTitle('Copy prompt'));
	expect(writeText).toHaveBeenLastCalledWith(expect.stringContaining('list_projects'));
	await fireEvent.click(screen.getByRole('button', { name: 'Set up manually' }));
	expect(screen.queryByTitle('Copy prompt')).toBeNull();
	expect(container.querySelector('code')?.textContent).toBe(command);
});

it('keeps the setup action available when polling fails and recovers', async () => {
	get.mockRejectedValueOnce(new Error('offline')).mockResolvedValue([]);
	render(ConnectAgentPanel);
	const status = screen.getByRole('status');
	await vi.advanceTimersByTimeAsync(0);
	expect(status.textContent).toContain('Can’t check connection');
	expect(screen.getByTitle('Copy command')).toBeTruthy();
	await vi.advanceTimersByTimeAsync(3000);
	expect(status.textContent).toContain('Waiting for connection');
});
