import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { AgentConnection } from '$lib/utils/agent-connect';

const get = vi.fn<(path: string) => Promise<AgentConnection[]>>();
vi.mock('$lib/api', () => ({ api: { get: (path: string) => get(path) } }));

import { codingAgents } from '$lib/state/coding-agents.svelte';
import ConnectAgentBanner from './connect-agent-banner.svelte';

const cursor: AgentConnection = {
	id: 'fam-1',
	clientId: 'dcr-1',
	clientName: 'Cursor',
	scope: 'traceway:read',
	lastActiveAt: '2026-12-18T10:00:00Z'
};

beforeEach(() => {
	get.mockReset();
	codingAgents.reset();
});

afterEach(cleanup);

it('loads immediately after reset and ignores a late answer from the previous session', async () => {
	const old = Promise.withResolvers<AgentConnection[]>();
	const current = Promise.withResolvers<AgentConnection[]>();
	get.mockReturnValueOnce(old.promise).mockReturnValueOnce(current.promise);
	const staleRefresh = codingAgents.refresh();
	codingAgents.reset();
	render(ConnectAgentBanner);
	expect(get).toHaveBeenCalledTimes(2);
	old.resolve([cursor]);
	await staleRefresh;
	expect(codingAgents.connections).toEqual([]);
	await codingAgents.refresh();
	expect(get).toHaveBeenCalledTimes(2);
	current.reject(new Error('offline'));
	expect(await screen.findByRole('button', { name: 'Connect agent' })).toBeTruthy();
	expect(screen.queryByText(/Cursor/)).toBeNull();
});

it('invites a user without agents and opens the Coding Agents popup', async () => {
	get.mockResolvedValue([]);
	render(ConnectAgentBanner);
	expect(await screen.findByText("Haven't connected your coding agent yet?")).toBeTruthy();
	expect(codingAgents.open).toBe(false);
	await fireEvent.click(screen.getByRole('button', { name: 'Connect agent' }));
	await waitFor(() => expect(codingAgents.open).toBe(true));
});

it('turns into a quiet confirmation once an agent is connected', async () => {
	get.mockResolvedValue([cursor]);
	render(ConnectAgentBanner);
	expect(await screen.findByText('Signed in with Cursor.')).toBeTruthy();
	expect(screen.getByRole('button', { name: 'Manage connections' })).toBeTruthy();
	expect(screen.queryByText("Haven't connected your coding agent yet?")).toBeNull();
});

it('keeps setup reachable when the connection list cannot be read', async () => {
	get.mockRejectedValue(new Error('offline'));
	render(ConnectAgentBanner);
	expect(await screen.findByRole('button', { name: 'Connect agent' })).toBeTruthy();
	expect(screen.getByRole('status').textContent).toContain('Can’t check the connection');
});
