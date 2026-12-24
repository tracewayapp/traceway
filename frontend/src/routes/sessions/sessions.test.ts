import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';

const { post, get, goto } = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn(), goto: vi.fn() }));
const suggestions = vi.hoisted(() => vi.fn());
vi.mock('$app/state', () => import('../../test/mocks/page-url.svelte'));
vi.mock('$lib/api', () => ({
	api: {
		post: (path: string, body: { suggest?: unknown }, options: unknown) =>
			body.suggest ? suggestions(path, body, options) : post(path, body, options),
		get
	}
}));
vi.mock('$lib/state/projects.svelte', () => ({ projectsState: { currentProjectId: 'project-1' } }));
vi.mock('$lib/state/timezone.svelte', () => ({ getTimezone: () => 'UTC' }));
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$app/environment', () => ({ browser: true }));

import SessionsPage from '../../test/sessions-page.svelte';

const scrollIntoViewDescriptor = Object.getOwnPropertyDescriptor(
	HTMLElement.prototype,
	'scrollIntoView'
);

beforeEach(() => {
	Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {
		configurable: true,
		value: vi.fn()
	});
	window.history.replaceState({}, '', '/sessions?preset=24h&attr=userId%3Du_42');
	goto.mockImplementation(async (url: string) => {
		window.history.replaceState({}, '', url);
	});
	get.mockResolvedValue({
		reasons: [
			{ triggerId: 'journey', name: 'User journey', sequence: 'click(#open)', revision: 'v1' }
		]
	});
	suggestions.mockReset().mockResolvedValue({ suggestions: ['email', 'userId'] });
	post.mockResolvedValue({
		data: [
			{
				id: 'a5100000-0000-4000-8000-000000000000',
				startedAt: new Date().toISOString(),
				duration: 0,
				attributes: { userId: 'u_42', email: 'alice@example.com' }
			}
		],
		pagination: { total: 1, totalPages: 1 }
	});
});
afterEach(async () => {
	cleanup();
	// bits-ui resets the body scroll lock 24ms after a dialog unmounts; if jsdom is torn
	// down first, that timer throws "document is not defined".
	await new Promise((resolve) => setTimeout(resolve, 50));
	vi.clearAllMocks();
	if (scrollIntoViewDescriptor) {
		Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', scrollIntoViewDescriptor);
	} else {
		Reflect.deleteProperty(HTMLElement.prototype, 'scrollIntoView');
	}
});

it('loads old attribute links, edits a pill inline, and combines text search', async () => {
	render(SessionsPage);
	const pill = await screen.findByTitle('userId is u_42');
	await waitFor(() =>
		expect(post).toHaveBeenCalledWith(
			'/sessions',
			expect.objectContaining({
				attributeFilters: [
					{ key: 'userId', value: 'u_42', exclude: false, contains: false, exists: false }
				]
			}),
			{ projectId: 'project-1' }
		)
	);
	await waitFor(() => expect(screen.queryByText('Loading...')).toBeNull());
	await fireEvent.click(within(pill).getByRole('button', { name: /^Change comparison/ }));
	await fireEvent.click(screen.getByRole('option', { name: /^contains/ }));
	await fireEvent.click(
		within(await screen.findByTitle('userId contains u_42')).getByRole('button', {
			name: /^Change value/
		})
	);
	const value = screen.getByRole('combobox', { name: 'userId' });
	await fireEvent.input(value, { target: { value: 'u_43' } });
	expect(post.mock.lastCall?.[1].attributeFilters[0]).toMatchObject({ value: 'u_42' });
	await fireEvent.keyDown(value, { key: 'Enter' });
	await waitFor(() =>
		expect(post.mock.lastCall?.[1].attributeFilters[0]).toMatchObject({
			value: 'u_43',
			contains: true,
			exclude: false
		})
	);
	expect(new URLSearchParams(window.location.search).get('attr')).toBe('userId~=u_43');
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'alice' } });
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	await waitFor(() =>
		expect(post.mock.lastCall?.[1]).toMatchObject({
			search: 'alice',
			attributeFilters: [{ key: 'userId', value: 'u_43' }]
		})
	);
	await fireEvent.click(screen.getByRole('button', { name: 'Remove filter userId' }));
	await waitFor(() =>
		expect(post.mock.lastCall?.[1]).toMatchObject({ search: 'alice', attributeFilters: [] })
	);
});

it('opens an inline chip filled from a row, without navigating', async () => {
	render(SessionsPage);
	const attribute = await screen.findByRole('button', {
		name: 'Filter by email=alice@example.com'
	});
	goto.mockClear();
	const calls = post.mock.calls.length;
	await fireEvent.click(attribute);
	expect(goto).not.toHaveBeenCalled();
	const input = await screen.findByRole('combobox', { name: 'email' });
	expect(screen.getByDisplayValue('alice@example.com')).toBe(input);
	expect(screen.queryByRole('dialog')).toBeNull();
	expect(post.mock.calls.length).toBe(calls);
	await waitFor(() =>
		expect(suggestions).toHaveBeenCalledWith(
			'/sessions',
			expect.objectContaining({
				attributeFilters: [expect.objectContaining({ key: 'userId', value: 'u_42' })],
				suggest: expect.objectContaining({ key: 'email', search: 'alice@example.com' })
			}),
			expect.objectContaining({ projectId: 'project-1' })
		)
	);
	await fireEvent.keyDown(input, { key: 'Enter' });
	await waitFor(() =>
		expect(post.mock.lastCall?.[1].attributeFilters).toEqual([
			{ key: 'userId', value: 'u_42', exclude: false, contains: false, exists: false },
			{ key: 'email', value: 'alice@example.com', exclude: false, contains: false, exists: false }
		])
	);
});

it('round-trips the recording trigger through the URL, a pill and the suggestion list', async () => {
	window.history.replaceState({}, '', '/sessions?preset=24h&triggerId=journey');
	render(SessionsPage);
	await waitFor(() => expect(post.mock.lastCall?.[1].triggerId).toBe('journey'));
	await screen.findByTitle('Recording trigger is User journey');
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Recording trigger filter' }));
	await waitFor(() => expect(post.mock.lastCall?.[1].triggerId).toBe(''));
	expect(new URLSearchParams(window.location.search).has('triggerId')).toBe(false);

	await fireEvent.click(screen.getByRole('combobox'));
	await fireEvent.click(screen.getByRole('option', { name: /^Recording trigger/ }));
	await fireEvent.click(screen.getByRole('option', { name: /User journey/ }));
	await waitFor(() => expect(post.mock.lastCall?.[1].triggerId).toBe('journey'));
	expect(new URLSearchParams(window.location.search).get('triggerId')).toBe('journey');
});
