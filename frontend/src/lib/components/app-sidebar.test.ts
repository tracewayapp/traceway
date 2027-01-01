import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

vi.mock('$app/state', () => import('../../test/mocks/page-url.svelte'));
const { goto } = vi.hoisted(() => ({ goto: vi.fn() }));
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$lib/api', () => ({
	api: { get: vi.fn(async () => ({})), post: vi.fn(async () => ({})) }
}));

import { page } from '$app/state';
import { api } from '$lib/api';
import AppSidebar from '../../test/app-sidebar.svelte';

beforeEach(() => {
	goto.mockClear();
	vi.stubGlobal('__APP_VERSION__', '2.3.4');
	vi.stubGlobal('matchMedia', () => ({
		matches: false,
		addEventListener: () => {},
		removeEventListener: () => {}
	}));
	vi.stubGlobal(
		'ResizeObserver',
		class {
			observe() {}
			unobserve() {}
			disconnect() {}
		}
	);
	Element.prototype.scrollIntoView = vi.fn();
	(page as { url: URL }).url = new URL('http://localhost/notifications/rules');
});
afterEach(() => {
	cleanup();
	vi.unstubAllGlobals();
});

const icon = (id: string) =>
	within(screen.getByTestId(`sidebar-item-${id}`)).getAllByRole('button')[0];

it.each(['2.3.4', 'v2.3.4'])('shows build %s below the account as plain text', (build) => {
	vi.stubGlobal('__APP_VERSION__', build);
	render(AppSidebar, { open: true });
	const version = screen.getByTestId('sidebar-version');
	const account = screen.getByTestId('user-menu-trigger');
	expect(version.textContent?.trim()).toBe('v2.3.4');
	expect(version.previousElementSibling?.contains(account)).toBe(true);
	expect(version.closest('a,button')).toBeNull();
});

it('keeps the version on the logo tooltip when the sidebar is collapsed', () => {
	render(AppSidebar, { open: false });
	expect(screen.queryByTestId('sidebar-version')).toBeNull();
	expect(screen.getByTestId('sidebar-home').title).toBe('Traceway v2.3.4');
});

it('marks the icon of the current sub-page while collapsed', () => {
	render(AppSidebar, { open: false });
	expect(icon('alerts').dataset.active).toBe('true');
	expect(icon('on-call').dataset.active).toBe('false');
});

it('marks only the sub-page while expanded', () => {
	render(AppSidebar, { open: true });
	expect(icon('alerts').dataset.active).toBe('false');
	expect(screen.getByTestId('sidebar-sub-alerts-rules').dataset.active).toBe('true');
});

it('opens the sub-pages beside a collapsed icon, with the current one marked', async () => {
	render(AppSidebar, { open: false });
	await fireEvent.click(icon('alerts'), { detail: 1 });
	const links = within(await screen.findByTestId('sidebar-flyout-alerts')).getAllByRole('link');
	expect(links.map((link) => [link.textContent?.trim(), link.dataset.active])).toEqual([
		['Channels', 'false'],
		['Rules', 'true'],
		['History', 'false']
	]);
	expect(goto).not.toHaveBeenCalled();

	await fireEvent.click(links[2]);
	expect(goto).toHaveBeenCalledTimes(1);
	expect(goto.mock.calls[0][0]).toContain('/notifications/history');
	await waitFor(() => expect(screen.queryByTestId('sidebar-flyout-alerts')).toBeNull());
});

it('moves the focus to the current sub-page from the keyboard and back with Escape', async () => {
	render(AppSidebar, { open: false });
	icon('alerts').focus();
	await fireEvent.click(icon('alerts'), { detail: 0 });
	await waitFor(() => expect(document.activeElement?.textContent?.trim()).toBe('Rules'));
	await fireEvent.keyDown(document.activeElement!, { key: 'Escape' });
	expect(document.activeElement).toBe(icon('alerts'));
	await waitFor(() => expect(screen.queryByTestId('sidebar-flyout-alerts')).toBeNull());
});

const agentLogos = () =>
	within(screen.getByTestId('coding-agents-button'))
		.queryAllByTestId(/^coding-agents-logo-/)
		.map((logo) => logo.dataset.testid?.replace('coding-agents-logo-', ''));

it.each([true, false])(
	'keeps Coding Agents above the first menu item and opens it there (expanded: %s)',
	async (open) => {
		render(AppSidebar, { open });
		const button = screen.getByTestId('coding-agents-button');
		const group = button.closest('[data-sidebar="group"]');
		expect(group?.previousElementSibling).toBeNull();
		expect(group?.nextElementSibling?.contains(icon('dashboard'))).toBe(true);
		await waitFor(() => expect(button.ariaLabel).toBe('Coding Agents: not connected'));

		await fireEvent.click(button);
		expect(await screen.findByTestId('coding-agents-panel')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Close' }));
		await waitFor(() => expect(screen.queryByTestId('coding-agents-panel')).toBeNull());
	}
);

it('shows example logos until an agent is connected, then only the connected ones', async () => {
	const { unmount } = render(AppSidebar, { open: true });
	expect(agentLogos()).toEqual([]);
	await waitFor(() => expect(agentLogos()).toEqual(['claude-code', 'codex', 'cursor']));
	unmount();

	const connection = {
		clientId: 'c',
		scope: 'traceway:read',
		lastActiveAt: '2026-12-31T10:00:00Z'
	};
	vi.mocked(api.get).mockImplementation(async (path: string) =>
		path === '/me/agent-connections'
			? [
					{ ...connection, id: '1', clientName: 'Cursor' },
					{ ...connection, id: '2', clientName: 'Cursor' },
					{ ...connection, id: '3', clientName: 'Claude Code (traceway)' }
				]
			: {}
	);
	render(AppSidebar, { open: true });
	await waitFor(() => expect(agentLogos()).toEqual(['cursor', 'claude-code']));
	expect(screen.getByTestId('coding-agents-button').ariaLabel).toBe('Coding Agents: connected');
	vi.mocked(api.get).mockImplementation(async () => ({}));
});

it('names the page with the token and install steps SDK Setup', () => {
	render(AppSidebar, { open: true });
	expect(screen.getByTestId('sidebar-item-connection').textContent?.trim()).toBe('SDK Setup');
});
