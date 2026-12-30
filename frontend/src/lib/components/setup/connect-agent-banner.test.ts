import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { AgentConnection } from '$lib/utils/agent-connect';

const get = vi.fn<(path: string) => Promise<AgentConnection[]>>();
vi.mock('$lib/api', () => ({ api: { get: (path: string) => get(path) } }));

import ConnectAgentBanner from './connect-agent-banner.svelte';

const cursor: AgentConnection = {
	id: 'fam-1',
	clientId: 'dcr-1',
	clientName: 'Cursor',
	scope: 'traceway:read',
	lastActiveAt: '2026-12-18T10:00:00Z'
};

beforeEach(() => {
	localStorage.clear();
	get.mockReset();
});

afterEach(cleanup);

it('invites a user without agents and opens the setup steps on request', async () => {
	get.mockResolvedValue([]);
	render(ConnectAgentBanner);
	expect(await screen.findByText("Haven't connected your coding agent yet?")).toBeTruthy();
	expect(screen.queryByRole('button', { name: 'Coding tool' })).toBeNull();

	await fireEvent.click(screen.getByRole('button', { name: 'Connect agent' }));
	expect(await screen.findByRole('button', { name: 'Coding tool' })).toBeTruthy();
	expect(screen.getByRole('alertdialog', { name: 'Connect your coding agent' })).toBeTruthy();

	await fireEvent.click(screen.getByRole('button', { name: 'Close' }));
	// Bits UI restores scrolling on a timer that needs the test document.
	await waitFor(() => expect(document.body.style.overflow).toBe(''));
});

it('turns into a quiet confirmation once an agent is connected', async () => {
	get.mockResolvedValue([cursor]);
	render(ConnectAgentBanner);
	expect(await screen.findByText('Connected: Cursor.')).toBeTruthy();
	expect(screen.getByRole('button', { name: 'Connect another tool' })).toBeTruthy();
	expect(screen.queryByText("Haven't connected your coding agent yet?")).toBeNull();
});

it('shows the invitation when the connection list cannot be read', async () => {
	get.mockRejectedValue(new Error('offline'));
	render(ConnectAgentBanner);
	expect(await screen.findByRole('button', { name: 'Connect agent' })).toBeTruthy();
});
