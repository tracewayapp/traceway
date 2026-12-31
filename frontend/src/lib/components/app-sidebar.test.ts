import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

vi.mock('$app/state', () => import('../../test/mocks/page-url.svelte'));
const { goto } = vi.hoisted(() => ({ goto: vi.fn() }));
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$lib/api', () => ({
	api: { get: vi.fn(async () => ({})), post: vi.fn(async () => ({})) }
}));

import { page } from '$app/state';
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
