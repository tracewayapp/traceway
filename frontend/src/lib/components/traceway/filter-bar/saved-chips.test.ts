import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import FilterBar from './filter-bar.svelte';
import { savedChipQuery } from './saved-chips';

vi.mock('$app/state', () => import('../../../../test/mocks/page-url.svelte'));

const { api, project } = vi.hoisted(() => ({
	api: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
	project: { currentProjectId: 'test', canWriteCurrentProject: false }
}));
vi.mock('$lib/api', () => ({ api }));
vi.mock('$lib/state/projects.svelte', () => ({ projectsState: project }));

const query = savedChipQuery([{ kind: 'text', key: 'text', value: 'timeout' }]);
const item = {
	id: 1,
	page: 'issues',
	query,
	name: 'Team errors',
	ownerId: null,
	createdBy: 1,
	createdByName: 'Ada'
};
const button = (name: string) => screen.getByRole('button', { name });
const open = async () => {
	await fireEvent.click(button('Saved filters'));
	return screen.findByText('Save current filters');
};

beforeEach(() => {
	project.canWriteCurrentProject = false;
	api.get.mockResolvedValue({ data: [item, { ...item, id: 2, name: 'Mine', ownerId: 1 }] });
	api.post.mockResolvedValue({ id: 3 });
});
afterEach(async () => {
	cleanup();
	vi.clearAllMocks();
	await new Promise((resolve) => setTimeout(resolve, 50));
});

it('shows each saved query under its name with the full description on hover', async () => {
	api.get.mockResolvedValue({
		data: [
			item,
			{
				...item,
				id: 2,
				name: 'Mine',
				ownerId: 1,
				query: savedChipQuery([{ kind: 'text', key: 'text', value: 'payment' }])
			}
		]
	});
	render(FilterBar, { props: { saved: 'issues', search: 'current', onApply: vi.fn() } });
	await open();
	for (const text of ['Text contains timeout', 'Text contains payment']) {
		const line = screen.getByText(text);
		expect(line.getAttribute('title')).toBe(text);
		expect(line.classList.contains('truncate')).toBe(true);
	}
});

it('offers a read-only member personal writes and applies shared queries without editing them', async () => {
	const onApply = vi.fn();
	render(FilterBar, { props: { saved: 'issues', search: 'open', onApply } });
	await open();
	expect(api.get).toHaveBeenCalledWith('/saved-filters?page=issues', { projectId: 'test' });
	expect(button('Edit Mine')).toBeTruthy();
	expect(screen.queryByRole('button', { name: 'Delete Team errors' })).toBeNull();
	expect(screen.queryByRole('button', { name: 'Edit Team errors' })).toBeNull();
	await fireEvent.click(screen.getByText('Team errors'));
	expect(onApply).toHaveBeenCalledExactlyOnceWith({
		search: 'timeout',
		values: {},
		attributes: []
	});
});

it.each([false, true])(
	'sends an explicit audience and snapshots applied values (project writer %s)',
	async (canWrite) => {
		project.canWriteCurrentProject = canWrite;
		const onApply = vi.fn();
		const view = render(FilterBar, { props: { saved: 'issues', search: 'timeout', onApply } });
		await fireEvent.click(await open());
		const form = within(await screen.findByRole('alertdialog'));
		if (canWrite) {
			expect((form.getByRole('radio', { name: 'Personal' }) as HTMLInputElement).checked).toBe(
				true
			);
			await fireEvent.click(form.getByRole('radio', { name: 'Shared' }));
		} else expect(form.queryByRole('radio')).toBeNull();
		await view.rerender({ search: 'later' });
		await fireEvent.input(form.getByRole('textbox'), { target: { value: 'My query' } });
		await fireEvent.click(form.getByRole('button', { name: 'New Saved Filter' }));
		expect(api.post).toHaveBeenCalledExactlyOnceWith(
			'/saved-filters',
			{
				page: 'issues',
				name: 'My query',
				visibility: canWrite ? 'shared' : 'personal',
				query
			},
			{ projectId: 'test' }
		);
		expect(onApply).not.toHaveBeenCalled();
	}
);

it('does not apply part of an incompatible set', async () => {
	api.get.mockResolvedValue({ data: [{ ...item, query: query + '&chip=%7B' }] });
	const onApply = vi.fn();
	render(FilterBar, { props: { saved: 'issues', search: 'current', onApply } });
	await open();
	await fireEvent.click(screen.getByText('Team errors'));
	expect((await screen.findByRole('alert')).textContent).toContain('no longer matches');
	expect(onApply).not.toHaveBeenCalled();
});

it('marks a newly created copy as active when the same query was shared before', async () => {
	project.canWriteCurrentProject = true;
	render(FilterBar, { props: { saved: 'issues', search: 'timeout', onApply: vi.fn() } });
	await fireEvent.click(await open());
	api.get.mockResolvedValue({ data: [item, { ...item, id: 3, name: 'My copy', ownerId: 1 }] });
	const form = within(await screen.findByRole('alertdialog'));
	await fireEvent.input(form.getByRole('textbox'), { target: { value: 'My copy' } });
	await fireEvent.click(form.getByRole('button', { name: 'New Saved Filter' }));
	expect(await within(button('Saved filters')).findByText('My copy')).toBeTruthy();
});
