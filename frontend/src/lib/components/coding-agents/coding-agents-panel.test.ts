import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { AgentConnection } from '$lib/utils/agent-connect';

vi.mock('$app/state', () => import('../../../test/mocks/page-url.svelte'));
const { get, remove, toastSuccess } = vi.hoisted(() => ({
	get: vi.fn<(path: string) => Promise<AgentConnection[]>>(),
	remove: vi.fn<(path: string) => Promise<unknown>>(),
	toastSuccess: vi.fn()
}));
vi.mock('$lib/api', () => ({ api: { get, delete: remove } }));
vi.mock('svelte-sonner', () => ({ toast: { success: toastSuccess } }));

import { page } from '$app/state';
import { authState } from '$lib/state/auth.svelte';
import { codingAgents } from '$lib/state/coding-agents.svelte';
import { projectsState, type Project } from '$lib/state/projects.svelte';
import { skillAgentState } from '$lib/state/skill-agent.svelte';
import CodingAgentsPanel from './coding-agents-panel.svelte';

const writeText = vi.fn<(text: string) => Promise<void>>();

const claude: AgentConnection = {
	id: 'fam-1',
	clientId: 'dcr-1',
	clientName: 'Claude Code (traceway)',
	scope: 'traceway:read',
	lastActiveAt: new Date().toISOString()
};
const codex: AgentConnection = {
	id: 'fam-2',
	clientId: 'dcr-2',
	clientName: 'Codex',
	scope: 'traceway:write',
	lastActiveAt: new Date().toISOString()
};
const shop = {
	id: 'p-shop',
	name: 'Shop',
	framework: 'react',
	organizationId: 1,
	token: 'project-secret',
	sourceMapToken: 'upload-secret',
	backendUrl: 'https://user:secret@traceway.example.org:8443/team/api/report'
} as Project;
const api = { ...shop, id: 'p-api', name: 'Shop API', framework: 'opentelemetry' } as Project;

const SERVER = 'https://traceway.example.org:8443/team/mcp';
const command = () => document.querySelector('code.select-all')?.textContent;
const pick = (name: string) => fireEvent.click(screen.getByRole('radio', { name }));
const openAdvanced = () => fireEvent.click(screen.getByRole('button', { name: 'Advanced' }));

beforeEach(() => {
	vi.useFakeTimers();
	localStorage.clear();
	codingAgents.reset();
	skillAgentState.select('claude');
	(page as { url: URL }).url = new URL('http://localhost/?projectId=p-shop');
	projectsState.setProjects([shop, api]);
	projectsState.currentProjectId = shop.id;
	Element.prototype.scrollIntoView ??= () => {};
	get.mockReset().mockResolvedValue([]);
	remove.mockReset().mockResolvedValue({ success: true });
	toastSuccess.mockReset();
	writeText.mockReset().mockResolvedValue(undefined);
	Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
});

afterEach(() => {
	cleanup();
	vi.useRealTimers();
	Reflect.deleteProperty(navigator, 'clipboard');
	projectsState.setProjects([]);
	authState.organizations = [];
});

it('sets an agent up for every folder unless asked otherwise, without project credentials', async () => {
	const { container } = render(CodingAgentsPanel);
	expect(command()).toBe(
		`claude mcp add --transport http --scope user traceway "${SERVER}" && claude mcp login traceway`
	);
	expect(container.textContent).not.toMatch(/secret|p-shop/);
	expect(screen.getByText('All folders · Read only')).toBeTruthy();
	expect(screen.getByText('claude mcp login traceway')).toBeTruthy();
	expect(screen.getAllByRole('listitem')).toHaveLength(2);

	await fireEvent.click(screen.getByTitle('Copy command'));
	expect(writeText).toHaveBeenLastCalledWith(command());
});

it('offers every agent and shares the choice with the skill picker', async () => {
	render(CodingAgentsPanel);
	expect(screen.getAllByRole('radio').map((r) => r.textContent?.trim())).toEqual([
		'Claude Code',
		'Codex',
		'Cursor',
		'VS Code',
		'OpenCode',
		'Other'
	]);
	await pick('Codex');
	expect(command()).toBe(`codex mcp add traceway --url "${SERVER}"`);
	await pick('OpenCode');
	expect(command()).toBe(
		`opencode mcp add traceway --global --url "${SERVER}" && opencode mcp auth traceway`
	);
	expect(skillAgentState.id).toBe('opencode');
	await pick('Cursor');
	expect(screen.getByRole('link', { name: 'Add to Cursor' }).getAttribute('href')).toMatch(
		/^cursor:\/\/anysphere\.cursor-deeplink\/mcp\/install\?/
	);
	await pick('Other');
	expect(command()).toBe(SERVER);

	cleanup();
	render(CodingAgentsPanel);
	expect(screen.getByRole('radio', { name: 'Other' }).getAttribute('aria-checked')).toBe('true');
});

it('limits the setup to one code folder from Advanced', async () => {
	render(CodingAgentsPanel);
	expect(screen.queryByRole('switch')).toBeNull();
	await openAdvanced();
	await fireEvent.click(screen.getByRole('switch', { name: 'Only in one code folder' }));
	expect(command()).toBe(
		`claude mcp add --transport http traceway "${SERVER}?project=p-shop" && claude mcp login traceway`
	);
	expect(screen.queryByRole('button', { name: 'Project' })).toBeNull();
	expect(screen.getByText(/Default project is Shop/)).toBeTruthy();
	expect(screen.getByText(/can still read every project/)).toBeTruthy();

	await pick('Cursor');
	expect(screen.getAllByRole('listitem')[0].textContent).toContain('.cursor/mcp.json');
	expect(JSON.parse(command()!)).toEqual({
		mcpServers: { traceway: { url: `${SERVER}?project=p-shop` } }
	});
});

it('asks for the project on the organization pages', async () => {
	authState.organizations = [
		{ id: 1, name: 'Acme', role: 'owner' }
	] as typeof authState.organizations;
	(page as { url: URL }).url = new URL('http://localhost/organization/projects?organizationId=1');
	render(CodingAgentsPanel);
	await openAdvanced();
	await fireEvent.click(screen.getByRole('switch', { name: 'Only in one code folder' }));
	await fireEvent.keyDown(screen.getByRole('button', { name: 'Project' }), { key: 'ArrowDown' });
	await fireEvent.pointerUp(await screen.findByRole('option', { name: /Shop API/ }), {
		pointerType: 'mouse'
	});
	await vi.advanceTimersByTimeAsync(0);
	expect(command()).toContain('?project=p-api');
});

it('hands over one prompt when the agent sets itself up', async () => {
	render(CodingAgentsPanel);
	await openAdvanced();
	await fireEvent.click(screen.getByRole('switch', { name: 'Let the agent set itself up' }));
	await fireEvent.click(screen.getByTitle('Copy prompt'));
	expect(writeText).toHaveBeenLastCalledWith(
		expect.stringMatching(/claude mcp add --transport http --scope user[\s\S]*list_projects/)
	);
});

it('selects the command when the clipboard refuses it', async () => {
	writeText.mockRejectedValue(new DOMException('Denied', 'NotAllowedError'));
	render(CodingAgentsPanel);
	await fireEvent.click(screen.getByTitle('Copy command'));
	await vi.advanceTimersByTimeAsync(0);
	const field = screen.getByRole<HTMLTextAreaElement>('textbox');
	expect(field.value).toContain('claude mcp add');
	expect(document.activeElement).toBe(field);
	expect(field.selectionEnd).toBe(field.value.length);
});

it('shows the agent as soon as it signs in, then offers a question to ask it', async () => {
	get.mockResolvedValueOnce([]).mockResolvedValue([claude]);
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(0);
	expect(screen.getByRole('status').textContent).toContain('Waiting for your agent');

	await vi.advanceTimersByTimeAsync(2000);
	const row = screen.getByRole('listitem');
	expect(row.textContent).toContain('Claude Code (traceway)');
	expect(row.textContent).toContain('Signed in');
	expect(row.textContent).toContain('Read only · Last sign-in or refresh just now');
	expect(screen.queryByRole('radio')).toBeNull();
	await fireEvent.click(screen.getByTitle('Copy question'));
	expect(writeText).toHaveBeenLastCalledWith('What broke in Shop in the last 24 hours?');
});

it('keeps the steps open while another agent is being added, until it connects', async () => {
	get.mockResolvedValue([claude]);
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(0);
	await fireEvent.click(screen.getByRole('button', { name: 'Connect another agent' }));
	await vi.advanceTimersByTimeAsync(2000);
	expect(screen.getByRole('radio', { name: 'Codex' })).toBeTruthy();

	get.mockResolvedValue([codex, claude]);
	await vi.advanceTimersByTimeAsync(2000);
	expect(screen.queryByRole('radio')).toBeNull();
	expect(screen.getAllByRole('listitem')[0].textContent).toContain('Read and write');
});

it('removes an agent after asking, and not again from an answer that was on its way', async () => {
	get.mockResolvedValue([codex, claude]);
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(0);
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Codex' }));
	expect(remove).not.toHaveBeenCalled();
	const row = screen.getAllByRole('listitem')[0];
	expect(row.textContent).toContain('keeps the server in your agent’s settings');
	expect(row.textContent).toContain('15 more minutes');

	const { promise, resolve: answer } = Promise.withResolvers<AgentConnection[]>();
	get.mockReturnValueOnce(promise);
	await vi.advanceTimersByTimeAsync(2000);
	await fireEvent.click(within(row).getByRole('button', { name: 'Remove Connection' }));
	await vi.advanceTimersByTimeAsync(0);
	expect(remove).toHaveBeenCalledWith('/me/agent-connections/fam-2');
	expect(toastSuccess).toHaveBeenCalledWith('Successfully removed the Connection', {
		position: 'top-center'
	});
	answer([codex, claude]);
	await vi.advanceTimersByTimeAsync(0);
	expect(screen.getAllByRole('listitem').map((li) => li.textContent)).toEqual([
		expect.stringContaining('Claude Code')
	]);
});

it('distinguishes two logins with the same name through removal', async () => {
	const second = { ...codex, id: 'bca7be72-c688-45e8-bfa6-0d45ae6e15ab' };
	get.mockResolvedValue([codex, second]);
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(0);
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Codex · bca7be72' }));
	expect(screen.getByText('Remove Codex · bca7be72?')).toBeTruthy();
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Connection' }));
	expect(remove).toHaveBeenCalledWith(`/me/agent-connections/${second.id}`);
	expect(codingAgents.connections).toEqual([codex]);
});

it('marks a failed refresh even when the last successful read had logins', async () => {
	get.mockResolvedValueOnce([claude]).mockRejectedValue(new Error('offline'));
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(2000);
	expect(screen.getByRole('status').textContent).toContain('Can’t check the connection');
	expect(screen.queryByText('Signed in')).toBeNull();
});

it('says so when removing fails, and keeps the agent', async () => {
	get.mockResolvedValue([claude]);
	remove.mockRejectedValue(new Error('offline'));
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(0);
	await fireEvent.click(screen.getByRole('button', { name: /^Remove Claude Code/ }));
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Connection' }));
	await vi.advanceTimersByTimeAsync(0);
	expect(screen.getByRole('alert').textContent).toContain('offline');
	expect(codingAgents.connections).toHaveLength(1);
});

it('keeps the steps available when the connection check fails, and recovers', async () => {
	get.mockRejectedValueOnce(new Error('offline')).mockResolvedValue([]);
	render(CodingAgentsPanel);
	await vi.advanceTimersByTimeAsync(0);
	expect(screen.getByRole('status').textContent).toContain('Can’t check the connection');
	expect(screen.getByTitle('Copy command')).toBeTruthy();
	await vi.advanceTimersByTimeAsync(2000);
	await waitFor(() =>
		expect(screen.getByRole('status').textContent).toContain('Waiting for your agent')
	);
});
