import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';

const apiGetMock = vi.fn();

vi.mock('$lib/api', () => ({
	api: {
		get: apiGetMock
	}
}));

describe('projectsState localStorage cache resilience', () => {
	beforeEach(() => {
		localStorage.clear();
		vi.resetModules();
		apiGetMock.mockReset();
	});

	afterEach(() => {
		localStorage.clear();
		vi.restoreAllMocks();
	});

	it('recovers with empty projects when PROJECTS_CACHE_V2 has corrupted JSON at module load', async () => {
		localStorage.setItem('PROJECTS_CACHE_V2', '{not valid json');

		const { projectsState } = await import('./projects.svelte');

		expect(projectsState.projects).toEqual([]);
		expect(projectsState.currentProject).toBeNull();
	}, 15_000);

	it('recovers with empty projects when PROJECTS_CACHE_V2 is non-array JSON at module load', async () => {
		localStorage.setItem('PROJECTS_CACHE_V2', '{"id":"1"}');

		const { projectsState } = await import('./projects.svelte');

		expect(projectsState.projects).toEqual([]);
		expect(projectsState.currentProject).toBeNull();
	});

	it('keeps the last good selection if a refresh and the cache both fail', async () => {
		const project = { id: 'p1', name: 'API', framework: 'opentelemetry', organizationId: 1 };
		localStorage.setItem('PROJECTS_CACHE_V2', JSON.stringify([project]));
		const { projectsState } = await import('./projects.svelte');
		projectsState.selectProject(project.id);
		apiGetMock.mockRejectedValue(new Error('network down'));

		for (const bad of ['{bad', '123', '[]', '[null]', JSON.stringify([project, {}])]) {
			localStorage.setItem('PROJECTS_CACHE_V2', bad);
			await projectsState.loadProjects();
			expect(projectsState.currentProject).toEqual(project);
			expect(projectsState.error).toBe('network down');
		}
	});

	it('does not throw in initFromCache when PROJECTS_CACHE_V2 is corrupted or non-array', async () => {
		const { projectsState } = await import('./projects.svelte');

		localStorage.setItem('PROJECTS_CACHE_V2', '{bad');
		expect(() => projectsState.initFromCache()).not.toThrow();
		expect(projectsState.projects).toEqual([]);

		localStorage.setItem('PROJECTS_CACHE_V2', '"not-an-array"');
		expect(() => projectsState.initFromCache()).not.toThrow();
		expect(projectsState.projects).toEqual([]);
	});

	it('does not throw in loadProjects fallback when PROJECTS_CACHE_V2 is corrupted or non-array', async () => {
		const { projectsState } = await import('./projects.svelte');
		apiGetMock.mockRejectedValue(new Error('network down'));

		localStorage.setItem('PROJECTS_CACHE_V2', '{bad');
		await expect(projectsState.loadProjects()).resolves.toBeUndefined();
		expect(projectsState.projects).toEqual([]);
		expect(projectsState.loaded).toBe(true);

		localStorage.setItem('PROJECTS_CACHE_V2', '123');
		await expect(projectsState.loadProjects()).resolves.toBeUndefined();
		expect(projectsState.projects).toEqual([]);
	});
});
