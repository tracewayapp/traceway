import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, expect, it, vi } from 'vitest';
import MonitorPage from './[checkId]/+page.svelte';
import PostMortemPage from './post-mortems/[id]/+page.svelte';

const { get, post, put } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn() }));
vi.mock('$lib/api', () => ({ api: { get, post, put } }));
vi.mock('$lib/state/projects.svelte', async (original) => ({
	...(await original<typeof import('$lib/state/projects.svelte')>()),
	projectsState: {
		currentProjectId: 'project',
		currentProject: { id: 'project', organizationId: 1 },
		findProject(id: string) {
			return this.currentProject.id === id ? this.currentProject : undefined;
		},
		canWriteCurrentProject: true
	}
}));
vi.mock('@milkdown/crepe', () => {
	throw Error('Use the Markdown fallback in jsdom');
});

afterEach(() => {
	cleanup();
	vi.resetAllMocks();
});

it('runs the monitor at the new route even if the old detail arrives last', async () => {
	const old = Promise.withResolvers<unknown>();
	const detail = (name: string) => ({
		check: {
			id: 2,
			name,
			checkType: 'http',
			enabled: true,
			currentStatus: 'up',
			config: {},
			intervalSeconds: 60
		},
		incidents: []
	});
	get.mockImplementation((path) =>
		path.endsWith('/1') ? old.promise : Promise.resolve(detail('New monitor'))
	);
	post.mockResolvedValue({ series: [], data: [], pagination: { total: 0, totalPages: 0 } });
	const data = { checkId: '1', preset: null, from: null, to: null };
	const { rerender } = render(MonitorPage, { data });
	await waitFor(() =>
		expect(get).toHaveBeenCalledWith('/synthetics/checks/1', { projectId: 'project' })
	);
	await rerender({ data: { ...data, checkId: '2' } });
	await screen.findByText('New monitor');
	old.resolve(detail('Old monitor'));
	await fireEvent.click(screen.getByRole('button', { name: 'Run now' }));
	expect(post).toHaveBeenCalledWith('/synthetics/checks/2/run', {}, { projectId: 'project' });
	expect(screen.queryByText('Old monitor')).toBeNull();
});

it('keeps the draft on conflict and sends the revision from the last successful save', async () => {
	const revision = '2026-11-30T10:00:00.123456789Z';
	const next = '2026-11-30T10:00:03.987654321Z';
	const doc = {
		title: 'Original',
		tags: [],
		incidentId: null,
		contentMd: 'Draft body',
		updatedAt: revision
	};
	get.mockImplementation(async (path) => (path.endsWith('/incidents') ? { incidents: [] } : doc));
	put
		.mockResolvedValueOnce({ ...doc, title: 'First edit', updatedAt: next })
		.mockRejectedValueOnce(Object.assign(Error('Conflict'), { status: 409 }));
	render(PostMortemPage, { data: { id: '1' } });
	const title = (await screen.findByLabelText('Title')) as HTMLInputElement;
	await fireEvent.input(title, { target: { value: 'First edit' } });
	await fireEvent.click(screen.getByRole('button', { name: 'Update Post-Mortem' }));
	await waitFor(() => expect(put.mock.calls[0]?.[1].expectedUpdatedAt).toBe(revision));
	await fireEvent.input(title, { target: { value: 'Keep my draft' } });
	await fireEvent.click(screen.getByRole('button', { name: 'Update Post-Mortem' }));
	await screen.findByText(/Someone else updated this post-mortem/);
	expect(put.mock.calls[1][1].expectedUpdatedAt).toBe(next);
	expect(title.value).toBe('Keep my draft');
});
